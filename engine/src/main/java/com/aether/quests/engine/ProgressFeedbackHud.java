package com.aether.quests.engine;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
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

    private static final class PlayerState {
        long lastSentMillis;
        @Nullable BossBar bossBar;
        @Nullable ScheduledTask hideTask;
        @Nullable HudEntry lastEntry;
    }

    private final Predicate<UUID> mutedCheck;
    private final Function<UUID, @Nullable HudEntry> pinnedResolver;
    private final java.util.function.BiConsumer<Player, Runnable> entityDispatch;
    private final @Nullable java.util.function.BiFunction<Player, Runnable, @Nullable ScheduledTask> hideScheduler;
    private final Clock clock;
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
        this.mode = Objects.requireNonNull(mode, "mode");
        this.throttleMillis = Math.max(0L, throttleMillis);
        this.mutedCheck = Objects.requireNonNull(mutedCheck, "mutedCheck");
        this.pinnedResolver = Objects.requireNonNull(pinnedResolver, "pinnedResolver");
        this.entityDispatch = Objects.requireNonNull(entityDispatch, "entityDispatch");
        this.hideScheduler = hideScheduler;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.renderer = HudRenderer.DEFAULT;
    }

    public Mode mode() { return mode; }
    public void setMode(Mode mode) { this.mode = Objects.requireNonNull(mode, "mode"); }

    public long throttleMillis() { return throttleMillis; }
    public void setThrottleMillis(long throttleMillis) { this.throttleMillis = Math.max(0L, throttleMillis); }

    public void setRenderer(HudRenderer renderer) { this.renderer = Objects.requireNonNull(renderer, "renderer"); }

    /**
     * Pushes a progress HUD update for {@code player} if not muted and not throttled.
     *
     * @return {@code true} if an update was dispatched, {@code false} if suppressed (muted, mode=NONE, or throttled).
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
        HudEntry pinned = pinnedResolver.apply(playerId);
        HudEntry effective = pinned != null ? pinned : recentEntry;
        if (effective == null) return false;

        PlayerState state = states.computeIfAbsent(playerId, _ -> new PlayerState());
        long now = clock.millis();
        long minInterval = this.throttleMillis;
        synchronized (state) {
            state.lastEntry = effective;
            if (minInterval > 0L && state.lastSentMillis > 0L && (now - state.lastSentMillis) < minInterval) {
                return false;
            }
            state.lastSentMillis = now;
        }
        entityDispatch.accept(player, () -> deliver(player, state, currentMode, effective));
        return true;
    }

    private void deliver(Player player, PlayerState state, Mode currentMode, HudEntry entry) {
        if (closed || !player.isOnline() || mutedCheck.test(player.getUniqueId())) return;
        Component text = renderer.render(player, entry);
        if (currentMode == Mode.ACTIONBAR || currentMode == Mode.BOTH) {
            player.sendActionBar(text);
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
                            }
                        }
                    });
                }
            }
        }
    }

    public @Nullable HudEntry lastEntry(UUID playerId) {
        PlayerState state = states.get(playerId);
        return state == null ? null : state.lastEntry;
    }

    public void clearPlayer(Player player) {
        if (player == null) return;
        PlayerState state = states.remove(player.getUniqueId());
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
