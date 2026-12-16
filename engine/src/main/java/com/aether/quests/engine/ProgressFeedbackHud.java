package com.aether.quests.engine;

import com.aether.packet.hud.HudArbitrator;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Throttled per-player progress feedback HUD (ActionBar and/or BossBar).
 *
 * <p>Respects {@code player:hud_muted} and prioritizes {@code pinned_ref}
 * ({@code adv:<id>}, {@code chl:<id>}, {@code qst:<id>}) before falling back to the most recently
 * progressed entry. Always dispatches Bukkit/Adventure calls onto the player's Folia entity scheduler.</p>
 */
public final class ProgressFeedbackHud implements AutoCloseable {
    public static final String HUD_CHANNEL_ID = "aetherquests:progress";
    private static final long DEFAULT_ACTIONBAR_TTL_MILLIS = 3_000L;

    public enum Mode {
        ACTIONBAR,
        BOSSBAR,
        BOTH,
        NONE;

        public static Mode parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return ACTIONBAR;
            try {
                return Mode.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException invalid) {
                return ACTIONBAR;
            }
        }
    }

    public record HudEntry(
            String ref,
            String type,
            String id,
            String title,
            double current,
            double target,
            boolean completed
    ) {
        public float progressRatio() {
            if (completed) return 1.0f;
            if (target <= 0.0) return 0.0f;
            return Math.clamp((float) (current / target), 0.0f, 1.0f);
        }

        public String percent() {
            return ProgressFormatting.percent(current, target);
        }

        public String bar() {
            return ProgressFormatting.bar(current, target);
        }
    }

    @FunctionalInterface
    public interface HudRenderer {
        Component render(Player player, HudEntry entry);

        HudRenderer DEFAULT = (player, entry) -> Component.text(
                entry.title() + " " + ProgressFormatting.number(entry.current()) + "/"
                        + ProgressFormatting.number(entry.target()) + " (" + entry.percent() + "%)");
    }

    private record DeliveredSnapshot(String entryId, double current, double target, boolean completed) {
        static DeliveredSnapshot of(HudEntry entry) {
            return new DeliveredSnapshot(entry.ref(), entry.current(), entry.target(), entry.completed());
        }
    }

    private static final class PlayerState {
        long lastSentMillis;
        @Nullable BossBar bossBar;
        @Nullable ScheduledTask hideTask;
        @Nullable HudEntry lastEntry;
        @Nullable DeliveredSnapshot lastDelivered;
    }

    private final Predicate<UUID> mutedCheck;
    private final Function<UUID, @Nullable HudEntry> pinnedResolver;
    private final java.util.function.BiConsumer<Player, Runnable> entityDispatch;
    private final @Nullable java.util.function.BiFunction<Player, Runnable, @Nullable ScheduledTask> hideScheduler;
    private final Clock clock;
    private final @Nullable HudArbitrator arbitrator;
    private final ConcurrentHashMap<UUID, PlayerState> states = new ConcurrentHashMap<>();

    private volatile Mode mode;
    private volatile long throttleMillis;
    private volatile HudRenderer renderer;
    private volatile boolean closed;

    public ProgressFeedbackHud(
            Mode mode,
            long throttleMillis,
            Predicate<UUID> mutedCheck,
            Function<UUID, @Nullable HudEntry> pinnedResolver,
            java.util.function.BiConsumer<Player, Runnable> entityDispatch,
            @Nullable java.util.function.BiFunction<Player, Runnable, @Nullable ScheduledTask> hideScheduler,
            Clock clock
    ) {
        this(mode, throttleMillis, mutedCheck, pinnedResolver, entityDispatch, hideScheduler, clock, null);
    }

    public ProgressFeedbackHud(
            @Nullable Plugin host,
            Mode mode,
            long throttleMillis,
            Predicate<UUID> mutedCheck,
            Function<UUID, @Nullable HudEntry> pinnedResolver,
            java.util.function.BiConsumer<Player, Runnable> entityDispatch,
            @Nullable java.util.function.BiFunction<Player, Runnable, @Nullable ScheduledTask> hideScheduler,
            Clock clock
    ) {
        this(mode, throttleMillis, mutedCheck, pinnedResolver, entityDispatch, hideScheduler, clock,
                host == null ? null : HudArbitrator.sharedOrLocal(host));
    }

    public ProgressFeedbackHud(
            Mode mode,
            long throttleMillis,
            Predicate<UUID> mutedCheck,
            Function<UUID, @Nullable HudEntry> pinnedResolver,
            java.util.function.BiConsumer<Player, Runnable> entityDispatch,
            @Nullable java.util.function.BiFunction<Player, Runnable, @Nullable ScheduledTask> hideScheduler,
            Clock clock,
            @Nullable HudArbitrator arbitrator
    ) {
        this.mode = Objects.requireNonNull(mode, "mode");
        this.throttleMillis = Math.max(0L, throttleMillis);
        this.mutedCheck = Objects.requireNonNull(mutedCheck, "mutedCheck");
        this.pinnedResolver = Objects.requireNonNull(pinnedResolver, "pinnedResolver");
        this.entityDispatch = Objects.requireNonNull(entityDispatch, "entityDispatch");
        this.hideScheduler = hideScheduler;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.arbitrator = arbitrator;
        this.renderer = HudRenderer.DEFAULT;
    }

    public Mode mode() { return mode; }
    public void setMode(Mode mode) {
        Mode next = Objects.requireNonNull(mode, "mode");
        if (this.mode != next) {
            this.mode = next;
            invalidateDeliveredSnapshots();
        }
    }

    public long throttleMillis() { return throttleMillis; }
    public void setThrottleMillis(long throttleMillis) { this.throttleMillis = Math.max(0L, throttleMillis); }

    public void setRenderer(HudRenderer renderer) {
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        invalidateDeliveredSnapshots();
    }

    private void invalidateDeliveredSnapshots() {
        for (PlayerState state : states.values()) {
            synchronized (state) {
                state.lastDelivered = null;
            }
        }
    }

    /**
     * Pushes a progress HUD update for {@code player} if not muted, not throttled, and changed.
     *
     * @return {@code true} if an update was dispatched, {@code false} if suppressed
     *         (muted, mode=NONE, throttled, or unchanged snapshot).
     */
    public boolean notifyProgress(@Nullable Player player, HudEntry recentEntry) {
        if (closed || player == null || !player.isOnline()) return false;
        Mode currentMode = this.mode;
        if (currentMode == Mode.NONE) return false;
        UUID playerId = player.getUniqueId();
        if (mutedCheck.test(playerId)) {
            clearPlayer(player);
            return false;
        }
        PlayerState state = states.computeIfAbsent(playerId, _ -> new PlayerState());
        long now = clock.millis();
        long minInterval = this.throttleMillis;
        synchronized (state) {
            if (minInterval > 0L && state.lastSentMillis > 0L && (now - state.lastSentMillis) < minInterval) {
                return false;
            }
        }
        HudEntry pinned = pinnedResolver.apply(playerId);
        HudEntry effective = pinned != null ? pinned : recentEntry;
        if (effective == null) return false;

        DeliveredSnapshot snapshot = DeliveredSnapshot.of(effective);
        synchronized (state) {
            if (minInterval > 0L && state.lastSentMillis > 0L && (now - state.lastSentMillis) < minInterval) {
                return false;
            }
            state.lastEntry = effective;
            if (snapshot.equals(state.lastDelivered)) {
                return false;
            }
            state.lastDelivered = snapshot;
            state.lastSentMillis = now;
        }
        entityDispatch.accept(player, () -> deliver(player, state, currentMode, effective, snapshot));
        return true;
    }

    private void deliver(Player player, PlayerState state, Mode currentMode, HudEntry entry,
                         DeliveredSnapshot snapshot) {
        if (closed || !player.isOnline() || mutedCheck.test(player.getUniqueId())) {
            synchronized (state) {
                if (snapshot.equals(state.lastDelivered)) {
                    state.lastDelivered = null;
                }
            }
            return;
        }
        Component text = renderer.render(player, entry);
        if (currentMode == Mode.ACTIONBAR || currentMode == Mode.BOTH) {
            long ttl = Math.max(DEFAULT_ACTIONBAR_TTL_MILLIS, this.throttleMillis + 2_000L);
            publishActionBar(player, text, entry.completed(), ttl);
        }
        if (currentMode == Mode.BOSSBAR || currentMode == Mode.BOTH) {
            synchronized (state) {
                if (state.bossBar == null) {
                    state.bossBar = BossBar.bossBar(text, entry.progressRatio(), BossBar.Color.GREEN, BossBar.Overlay.PROGRESS);
                    player.showBossBar(state.bossBar);
                } else {
                    state.bossBar.name(text);
                    state.bossBar.progress(entry.progressRatio());
                }
                if (state.hideTask != null) {
                    state.hideTask.cancel();
                    state.hideTask = null;
                }
                if (hideScheduler != null) {
                    BossBar barRef = state.bossBar;
                    state.hideTask = hideScheduler.apply(player, () -> {
                        synchronized (state) {
                            if (state.bossBar == barRef) {
                                if (player.isOnline()) player.hideBossBar(barRef);
                                state.bossBar = null;
                                state.hideTask = null;
                                // Allow the same frame to be delivered again after the auto-hide.
                                state.lastDelivered = null;
                            }
                        }
                    });
                }
            }
        }
    }

    private void publishActionBar(Player player, Component text, boolean completed, long ttlMillis) {
        if (arbitrator != null) {
            var priority = completed
                    ? HudArbitrator.ChannelPriority.STATUS
                    : HudArbitrator.ChannelPriority.PROGRESS;
            arbitrator.publish(player, HUD_CHANNEL_ID, priority, text, ttlMillis);
        } else {
            player.sendActionBar(text);
        }
    }

    private void clearActionBar(UUID playerId) {
        if (arbitrator != null) {
            arbitrator.clear(playerId, HUD_CHANNEL_ID);
        }
    }

    public @Nullable HudEntry lastEntry(UUID playerId) {
        PlayerState state = states.get(playerId);
        return state == null ? null : state.lastEntry;
    }

    public void clearPlayer(Player player) {
        if (player == null) return;
        UUID playerId = player.getUniqueId();
        clearActionBar(playerId);
        PlayerState state = states.remove(playerId);
        if (state == null) return;
        synchronized (state) {
            if (state.hideTask != null) {
                state.hideTask.cancel();
                state.hideTask = null;
            }
            if (state.bossBar != null) {
                if (player.isOnline()) player.hideBossBar(state.bossBar);
                state.bossBar = null;
            }
        }
    }

    public void forget(UUID playerId) {
        clearActionBar(playerId);
        PlayerState state = states.remove(playerId);
        if (state == null) return;
        synchronized (state) {
            if (state.hideTask != null) {
                state.hideTask.cancel();
                state.hideTask = null;
            }
            if (state.bossBar != null && Bukkit.getServer() != null) {
                Player online = Bukkit.getPlayer(playerId);
                if (online != null && online.isOnline()) online.hideBossBar(state.bossBar);
            }
            state.bossBar = null;
        }
    }

    @Override
    public void close() {
        closed = true;
        for (UUID playerId : java.util.List.copyOf(states.keySet())) {
            forget(playerId);
        }
    }
}
