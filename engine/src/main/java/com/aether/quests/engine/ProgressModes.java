package com.aether.quests.engine;

import com.aether.action.Action;
import com.aether.action.ActionResult;
import com.aether.action.EvalContext;
import com.aether.action.ReactionCancellation;
import com.aether.action.ReactionPlan;
import com.aether.runtime.TypedKey;
import com.aether.advancement.AdvancementService;
import com.aether.advancement.delivery.DeliveryRequest;
import com.aether.advancement.delivery.DeliveryResult;
import com.aether.advancement.delivery.DisplayableReward;
import com.aether.advancement.delivery.ItemReward;
import com.aether.advancement.delivery.PreparedReward;
import com.aether.advancement.delivery.RewardDeliveryChannel;
import com.aether.advancement.delivery.RewardDisplay;
import com.aether.advancement.event.AdvancementCompleteEvent;
import com.aether.advancement.event.AdvancementProgressEvent;
import com.aether.advancement.objective.ObjectiveMatcher;
import com.aether.advancement.objective.ObjectiveMode;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.advancement.objective.PapiObjective;
import com.aether.advancement.scope.TeamAdvancementPolicy;
import com.aether.database.AetherDatabase;
import com.aether.item.InventoryOps;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.QuestService;
import com.aether.quests.engine.ProgressStorage.ClaimBoxEntry;
import com.aether.quests.engine.ProgressStorage.ClaimBoxResult;
import com.aether.quests.engine.ProgressStorage.Owner;
import com.aether.quests.engine.ProgressStorage.Period;
import com.aether.quests.engine.ProgressStorage.Ranking;
import com.aether.runtime.hub.AetherServiceHub;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.text.placeholder.registry.CachePolicy;
import com.aether.text.placeholder.registry.CompiledExpansion;
import com.aether.trigger.TriggerService;
import com.aether.trigger.action.TriggerActionLibrary;
import com.aether.trigger.bus.TriggerBus;
import com.aether.trigger.bus.TriggerSignal;
import com.aether.trigger.scope.ScopeRegistry;
import com.aether.trigger.scope.ScopeType;
import com.aether.trigger.state.ScopedStateStore;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Central runtime coordinator wiring {@link ProgressStorage}, {@link ChallengeEngine},
 * {@link QuestEngine}, {@link RotationScheduler}, {@link ProgressFeedbackHud}, and
 * optional {@link AdvancementService} hooks ({@code claim_box} delivery channel, {@code nearby_scan},
 * period points, and HUD feedback).
 */
public final class ProgressModes implements Listener, AutoCloseable {
    public static final String HUD_MUTED_KEY = "hud_muted";
    public static final TypedKey<Object> SCOPE_KEY_ATTACHMENT = TypedKey.of("quests.scope_key", Object.class);

    public record Config(
            int defaultQuestLimit,
            int challengeMaxBatch,
            ZoneId zoneId,
            long hudThrottleMillis,
            ProgressFeedbackHud.Mode hudMode,
            int defaultPointsIfZero
    ) {
        public static final Config DEFAULT = new Config(
                5, 64, ZoneId.systemDefault(), 400L, ProgressFeedbackHud.Mode.ACTIONBAR, 0);

        public Config {
            if (defaultQuestLimit < 1) throw new IllegalArgumentException("defaultQuestLimit must be >= 1");
            if (challengeMaxBatch < 1) throw new IllegalArgumentException("challengeMaxBatch must be >= 1");
            zoneId = zoneId == null ? ZoneId.systemDefault() : zoneId;
            hudThrottleMillis = Math.max(0L, hudThrottleMillis);
            hudMode = hudMode == null ? ProgressFeedbackHud.Mode.ACTIONBAR : hudMode;
            defaultPointsIfZero = Math.max(0, defaultPointsIfZero);
        }
    }

    record PreparedRewards(
            ReactionPlan remaining,
            ScopedContext baseContext,
            List<ItemStack> items,
            List<RewardDisplay> displays
    ) {
        static final PreparedRewards EMPTY = new PreparedRewards(
                ReactionPlan.EMPTY, null, List.of(), List.of());

        boolean isEmpty() {
            return remaining.isEmpty() && items.isEmpty();
        }
    }

    final Plugin host;
    final @Nullable TriggerService triggers;
    final TriggerBus bus;
    final ScopeRegistry scopes;
    final TriggerActionLibrary actions;
    final Supplier<@Nullable ScopedStateStore> stateSupplier;
    final AetherServiceHub hub;
    final AetherScheduler scheduler;
    final Clock clock;
    final Config config;
    final ProgressStorage storage;
    final ReactionCancellation.Registry cancellations = new ReactionCancellation.Registry();
    final RotationScheduler rotations;
    final ChallengeEngine challenges;
    final QuestEngine quests;
    final ProgressFeedbackHud hud;
    final RewardDeliveryChannel claimBoxChannel;

    private final ConcurrentHashMap<UUID, Boolean> hudMutedCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> fallbackPinnedRefs = new ConcurrentHashMap<>();
    private final List<AutoCloseable> handles = new ArrayList<>();
    private final @Nullable ScheduledTask flushTask;
    private final @Nullable ScheduledTask expirySweepTask;
    private volatile @Nullable AdvancementService advancements;
    volatile boolean closed;

    public ProgressModes(Plugin host, TriggerService triggers, AetherDatabase database, int questLimit) throws SQLException {
        this(host, triggers, database, null,
                new Config(questLimit, 64, ZoneId.systemDefault(), 400L, ProgressFeedbackHud.Mode.ACTIONBAR, 0));
    }

    public ProgressModes(Plugin host, TriggerService triggers, AetherDatabase database,
                         @Nullable AdvancementService advancements, Config config) throws SQLException {
        this(host, triggers, triggers.bus(), triggers.scopes(), triggers.actions(), triggers::state,
                database, advancements, config, Clock.systemUTC(), ProgressStorage.ItemCodec.paper(), true);
    }

    /** Package-private constructor for deterministic unit tests without a running Paper server. */
    ProgressModes(Plugin host, @Nullable TriggerService triggers, TriggerBus bus, ScopeRegistry scopes,
                  TriggerActionLibrary actions, Supplier<@Nullable ScopedStateStore> stateSupplier,
                  AetherDatabase database, @Nullable AdvancementService advancements, Config config,
                  Clock clock, ProgressStorage.ItemCodec itemCodec, boolean attachServerHooks) throws SQLException {
        this.host = Objects.requireNonNull(host, "host");
        this.triggers = triggers;
        this.bus = Objects.requireNonNull(bus, "bus");
        this.scopes = Objects.requireNonNull(scopes, "scopes");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.stateSupplier = Objects.requireNonNull(stateSupplier, "stateSupplier");
        this.hub = AetherServiceHub.forPlugin(host);
        this.scheduler = new AetherScheduler(host);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.config = Objects.requireNonNull(config, "config");
        this.storage = new ProgressStorage(database, config.zoneId(), itemCodec);
        this.claimBoxChannel = this::deliverToClaimBox;
        this.hud = new ProgressFeedbackHud(
                host,
                config.hudMode(),
                config.hudThrottleMillis(),
                this::isHudMuted,
                this::resolvePinnedEntry,
                this::runForPlayer,
                attachServerHooks && Bukkit.getServer() != null
                        ? (player, task) -> scheduler.runForEntityLater(player, task, null, 60L)
                        : null,
                clock
        );
        this.rotations = new RotationScheduler(storage, config.zoneId());
        this.challenges = new ChallengeEngine(this, storage);
        this.quests = new QuestEngine(this, storage, rotations, config.defaultQuestLimit());

        if (advancements != null) {
            attachAdvancements(advancements);
        }

        if (attachServerHooks && host.getServer() != null) {
            host.getServer().getPluginManager().registerEvents(this, host);
            this.flushTask = scheduler.runAsyncTimer(_ -> storage.flushAsync(), 2, 2, TimeUnit.SECONDS);
            this.expirySweepTask = scheduler.runGlobalTimer(_ -> quests.tickMaintenance(), 20L, 20L);
        } else {
            this.flushTask = null;
            this.expirySweepTask = null;
        }
    }

    public synchronized void attachAdvancements(AdvancementService service) {
        Objects.requireNonNull(service, "service");
        this.advancements = service;
        handles.add(service.delivery().replace(host, "claim_box", claimBoxChannel));
        service.setNearbyScanHook(NearbyBlockScanner::scanParams);
        handles.add(() -> service.setNearbyScanHook(null));
    }

    public @Nullable AdvancementService advancements() { return advancements; }
    public ProgressStorage storage() { return storage; }
    public ChallengeEngine challenges() { return challenges; }
    public QuestEngine quests() { return quests; }
    public RotationScheduler rotations() { return rotations; }
    public ProgressFeedbackHud hud() { return hud; }
    public RewardDeliveryChannel claimBoxChannel() { return claimBoxChannel; }
    public Config config() { return config; }

    // ---------- Claim Box & Leaderboards ----------

    public List<ClaimBoxEntry> pendingClaims(UUID playerId) {
        return storage.pendingClaimsSnapshot(playerId);
    }

    public List<ClaimBoxEntry> pendingClaimsPage(UUID playerId, int page, int pageSize) {
        return storage.pendingClaimsPage(playerId, page, pageSize);
    }

    public int pendingClaimCount(UUID playerId) {
        return storage.pendingClaimCount(playerId);
    }

    public ClaimBoxResult claimEntry(Player player, String entryId) {
        return storage.claimEntry(player, entryId);
    }

    public ClaimBoxResult claimAll(Player player) {
        return storage.claimAll(player);
    }

    public List<Ranking> top(Period period, ScopeType scope, int limit) {
        return storage.top(period, scope, limit, clock.millis());
    }

    public int rank(Period period, ScopeType scope, Object ownerKey) {
        return storage.rank(period, scope, ownerKey, clock.millis());
    }

    // ---------- HUD Muted & Pinned Resolution ----------

    public boolean isHudMuted(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Boolean cached = hudMutedCache.get(playerId);
        if (cached != null) return cached;
        ScopedStateStore store = stateSupplier.get();
        if (store == null) return false;
        if (!store.isScopeLoaded(ScopeType.PLAYER, playerId)) return false;
        Boolean flag = store.getFlag(new ScopedStateStore.Address(ScopeType.PLAYER, playerId, HUD_MUTED_KEY));
        boolean muted = Boolean.TRUE.equals(flag);
        hudMutedCache.put(playerId, muted);
        return muted;
    }

    public boolean setHudMuted(Player player, boolean muted) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        hudMutedCache.put(playerId, muted);
        if (muted) {
            hud.clearPlayer(player);
        }
        ScopedStateStore store = stateSupplier.get();
        if (store != null) {
            try {
                store.set(new ScopedStateStore.Address(ScopeType.PLAYER, playerId, HUD_MUTED_KEY),
                        ScopedStateStore.Kind.FLAG, muted ? "true" : "false", 0L);
            } catch (RuntimeException error) {
                host.getSLF4JLogger().warn("Failed to persist hud_muted for {}", playerId, error);
            }
        }
        return true;
    }

    public @Nullable String pinnedRef(UUID playerId) {
        AdvancementService adv = this.advancements;
        if (adv != null) return adv.pinnedRef(playerId);
        return fallbackPinnedRefs.get(playerId);
    }

    /** Fallback pinned setter when {@link AdvancementService} is not attached (e.g. unit tests). */
    public void setFallbackPinnedRef(UUID playerId, @Nullable String ref) {
        if (ref == null || ref.isBlank()) fallbackPinnedRefs.remove(playerId);
        else fallbackPinnedRefs.put(playerId, ref.trim());
    }

    public @Nullable ProgressFeedbackHud.HudEntry resolvePinnedEntry(UUID playerId) {
        String ref = pinnedRef(playerId);
        if (ref == null || ref.isBlank()) return null;
        if (ref.startsWith("adv:")) {
            return resolveAdvEntry(playerId, ref.substring(4));
        }
        if (ref.startsWith("chl:")) {
            return resolveChallengeEntry(playerId, ref.substring(4));
        }
        if (ref.startsWith("qst:")) {
            return resolveQuestEntry(playerId, ref.substring(4));
        }
        var adv = resolveAdvEntry(playerId, ref);
        if (adv != null) return adv;
        var chl = resolveChallengeEntry(playerId, ref);
        if (chl != null) return chl;
        return resolveQuestEntry(playerId, ref);
    }

    private @Nullable ProgressFeedbackHud.HudEntry resolveAdvEntry(UUID playerId, String id) {
        AdvancementService adv = this.advancements;
        if (adv == null) return null;
        var view = adv.view(playerId, id);
        if (view == null) return null;
        return new ProgressFeedbackHud.HudEntry(
                "adv:" + id, "adv", id, view.node().title(), view.current(), view.target(), view.done());
    }

    private @Nullable ProgressFeedbackHud.HudEntry resolveChallengeEntry(UUID playerId, String id) {
        var view = challenges.view(playerId, id);
        if (view == null) return null;
        String title = view.definition().title() != null && !view.definition().title().isBlank()
                ? view.definition().title() : view.definition().id();
        return new ProgressFeedbackHud.HudEntry(
                "chl:" + id, "chl", id, title, view.current(), view.target(), view.completions() > 0);
    }

    private @Nullable ProgressFeedbackHud.HudEntry resolveQuestEntry(UUID playerId, String id) {
        var view = quests.view(playerId, id);
        if (view == null) return null;
        String title = view.definition().title() != null && !view.definition().title().isBlank()
                ? view.definition().title() : view.definition().id();
        return new ProgressFeedbackHud.HudEntry(
                "qst:" + id, "qst", id, title, view.current(), view.target(),
                view.status() == QuestService.Status.COMPLETED);
    }

    // ---------- Scope / Team Policy Helpers ----------

    @Nullable Owner owner(UUID playerId, ScopeType scope) {
        Object key = scopes.resolveScopeKey(scope, playerId);
        return key == null ? null : new Owner(scope, key);
    }

    @Nullable Owner owner(Player player, ScopeType scope) {
        return owner(player.getUniqueId(), scope);
    }

    Object lock(Object key) {
        return storage.lock(key);
    }

    @Nullable TeamAdvancementPolicy teamPolicy(ScopeType scope) {
        AdvancementService adv = this.advancements;
        return adv == null ? null : adv.teamPolicies().find(scope).orElse(null);
    }

    String displayName(Owner owner, @Nullable Player actor) {
        if (owner.type() == ScopeType.PLAYER) {
            if (actor != null) return actor.getName();
            if (Bukkit.getServer() != null && owner.scopeKey() instanceof UUID uuid) {
                Player online = Bukkit.getPlayer(uuid);
                if (online != null) return online.getName();
            }
            return owner.serializedId();
        }
        if (owner.type() == ScopeType.SERVER) return ScopeRegistry.SERVER_SCOPE_KEY;
        String resolved = scopes.displayName(owner.type(), owner.scopeKey());
        return resolved == null || resolved.isBlank() ? owner.serializedId() : resolved;
    }

    void awardPoints(Owner owner, @Nullable Player actor, int rawPoints) {
        int effective = rawPoints > 0 ? rawPoints : config.defaultPointsIfZero();
        if (effective <= 0) return;
        storage.addPeriodPoints(owner, displayName(owner, actor), effective, clock.millis());
    }

    // ---------- Reward Preparation & Delivery ----------

    EvalContext context(@Nullable Player actor, String sourceId, Owner owner) {
        return actions.enrich(new ScopedContext(host, actor, sourceId, owner,
                Map.of(SCOPE_KEY_ATTACHMENT, owner.scopeKey())));
    }

    EvalContext context(@Nullable Player actor) {
        return actions.enrich(EvalContext.of(host, actor));
    }

    PreparedRewards prepareRewards(Player player, String txSeed, Owner owner, ReactionPlan plan) {
        if (plan == null || plan.isEmpty()) return PreparedRewards.EMPTY;
        var base = new ScopedContext(host, player, txSeed, owner, Map.of(SCOPE_KEY_ATTACHMENT, owner.scopeKey()));
        EvalContext enriched = actions.enrich(base);
        var items = new ArrayList<ItemStack>();
        var displays = new ArrayList<RewardDisplay>();
        int[] step = {0};

        ReactionPlan remaining = plan.prepare(enriched, action -> {
            if (action == null || action == Action.NOOP) return Action.NOOP;
            if (action == Action.STOP) return Action.STOP;
            if (action instanceof DisplayableReward displayable) {
                try {
                    RewardDisplay display = displayable.display(enriched);
                    if (display != null) displays.add(display);
                } catch (RuntimeException ignored) {
                }
            }
            if (action instanceof ItemReward itemReward) {
                try {
                    ItemStack stack = itemReward.resolve(enriched);
                    if (stack != null && !stack.isEmpty()) {
                        items.add(stack.clone());
                        if (!(action instanceof DisplayableReward)) {
                            displays.add(RewardDisplay.forItem(stack));
                        }
                    }
                } catch (IllegalArgumentException invalid) {
                    host.getSLF4JLogger().warn("Invalid item reward in {}: {}", txSeed, invalid.getMessage());
                }
                return Action.NOOP;
            }
            if (action instanceof TriggerActionLibrary.GiveItem giveItem) {
                try {
                    ItemStack stack = giveItem.resolve(enriched);
                    if (stack != null && !stack.isEmpty()) {
                        items.add(stack.clone());
                        displays.add(RewardDisplay.forItem(stack));
                    }
                } catch (IllegalArgumentException invalid) {
                    host.getSLF4JLogger().warn("Invalid give_item reward in {}: {}", txSeed, invalid.getMessage());
                }
                return Action.NOOP;
            }
            String txKey = txSeed + "/" + (step[0]++);
            UUID tx = UUID.nameUUIDFromBytes(txKey.getBytes(StandardCharsets.UTF_8));
            ScopedContext txBase = base.withAttachment(TriggerActionLibrary.TRANSACTION, tx);
            EvalContext bound = actions.enrich(txBase);
            if (action instanceof PreparedReward preparedReward) {
                Action resolved = preparedReward.prepare(bound);
                if (resolved == null) return Action.NOOP;
                if (resolved instanceof DisplayableReward displayable && !(action instanceof DisplayableReward)) {
                    RewardDisplay display = displayable.display(bound);
                    if (display != null) displays.add(display);
                }
                return ctx -> {
                    ReactionCancellation token = ctx.attachment(ReactionCancellation.KEY);
                    EvalContext execCtx = token != null
                            ? actions.enrich(txBase.withAttachment(ReactionCancellation.KEY, token))
                            : bound;
                    return resolved.execute(execCtx);
                };
            }
            return ctx -> {
                ReactionCancellation token = ctx.attachment(ReactionCancellation.KEY);
                EvalContext execCtx = token != null
                        ? actions.enrich(txBase.withAttachment(ReactionCancellation.KEY, token))
                        : bound;
                return action.execute(execCtx);
            };
        });
        return new PreparedRewards(remaining, base, List.copyOf(items), List.copyOf(displays));
    }

    /**
     * Executes non-item actions and delivers items directly into {@code player}'s inventory if space permits,
     * spilling overflow stacks into {@code prg_claim_box}.
     *
     * @return number of overflow entries queued into {@code prg_claim_box}.
     */
    int deliverPrepared(
            Player player,
            Owner owner,
            String sourceType,
            String sourceId,
            @Nullable String title,
            PreparedRewards prepared,
            @Nullable ReactionCancellation cancelToken
    ) {
        if (prepared == null || prepared.isEmpty()) return 0;
        if (!prepared.remaining().isEmpty()) {
            ScopedContext base = prepared.baseContext();
            EvalContext execCtx = cancelToken != null
                    ? actions.enrich(base.withAttachment(ReactionCancellation.KEY, cancelToken))
                    : actions.enrich(base);
            prepared.remaining().execute(execCtx);
        }
        return deliverItemsOrQueue(player, owner, sourceType, sourceId, title, prepared.displays(), prepared.items());
    }

    int deliverItemsOrQueue(
            @Nullable Player player,
            Owner owner,
            String sourceType,
            String sourceId,
            @Nullable String title,
            List<RewardDisplay> displays,
            List<ItemStack> items
    ) {
        if (items == null || items.isEmpty()) return 0;
        if (player != null && player.isOnline()) {
            var inventory = player.getInventory();
            ItemStack[] before = inventory.getStorageContents();
            if (InventoryOps.fits(before, inventory.getMaxStackSize(), items)) {
                ItemStack[] backup = new ItemStack[before.length];
                for (int i = 0; i < before.length; i++) {
                    backup[i] = before[i] == null ? null : before[i].clone();
                }
                boolean addedAll = true;
                for (ItemStack item : items) {
                    if (item == null || item.isEmpty()) continue;
                    var leftover = inventory.addItem(item.clone());
                    if (leftover != null && !leftover.isEmpty()) {
                        addedAll = false;
                        break;
                    }
                }
                if (addedAll) return 0;
                inventory.setStorageContents(backup);
            }
        }
        UUID recipientId = player != null ? player.getUniqueId()
                : (owner.scopeKey() instanceof UUID uuid ? uuid : null);
        if (recipientId == null) return 0;
        var queued = storage.enqueueSplitItems(owner.type(), owner.scopeKey(), recipientId,
                sourceType, sourceId, title, displays, items);
        return queued.size();
    }

    private DeliveryResult deliverToClaimBox(DeliveryRequest request, Supplier<Boolean> reserve) {
        if (request == null) {
            return reserve.get() ? DeliveryResult.QUEUED_CLAIM_BOX : DeliveryResult.FAILED;
        }
        if (request.itemPreview().isEmpty()) {
            if (!reserve.get()) return DeliveryResult.FAILED;
            return request.reactionPlan().execute(request.context()) instanceof ActionResult.Fail
                    ? DeliveryResult.FAILED : DeliveryResult.DELIVERED;
        }
        if (!reserve.get()) return DeliveryResult.FAILED;
        String sourceType = request.sourceType() == null || request.sourceType().isBlank() ? "reward" : request.sourceType();
        String sourceId = request.sourceId() == null ? "" : request.sourceId();
        storage.enqueueSplitItems(
                request.ownerType(), request.ownerKey(), request.playerId(),
                sourceType, sourceId, request.title(), request.displays(), request.itemPreview()
        );
        return DeliveryResult.QUEUED_CLAIM_BOX;
    }

    // ---------- Global Placeholder Binding (pinned / rank / top) ----------

    public CompiledExpansion.Module bindGlobalPlaceholders(CompiledExpansion expansion, String ownerPlugin) {
        var builder = expansion.module("", ownerPlugin.toLowerCase(Locale.ROOT));
        for (String metric : List.of("type", "title", "cur", "target", "pct", "bar")) {
            builder.player("pinned_" + metric, CachePolicy.none(), ctx -> {
                if (ctx.player() == null) return "";
                var entry = resolvePinnedEntry(ctx.player().getUniqueId());
                if (entry == null) return "";
                return switch (metric) {
                    case "type" -> entry.type();
                    case "title" -> entry.title();
                    case "cur" -> ProgressFormatting.number(entry.current());
                    case "target" -> ProgressFormatting.number(entry.target());
                    case "pct" -> entry.percent();
                    case "bar" -> entry.bar();
                    default -> "";
                };
            });
        }
        builder.pattern("rank_{period}_{scope}", CachePolicy.none(), (ctx, args) -> {
            if (ctx.player() == null) return "0";
            Period period = parsePeriod(args.stringAt(0));
            ScopeType scope = parseLeaderboardScope(args.stringAt(1));
            if (period == null || scope == null) return "0";
            Object ownerKey = scopes.resolveScopeKey(scope, ctx.player().getUniqueId());
            if (ownerKey == null) return "0";
            return Integer.toString(rank(period, scope, ownerKey));
        });
        builder.pattern("top_{period}_{scope}_{rank:int}_{metric}", CachePolicy.none(), (_, args) -> {
            Period period = parsePeriod(args.stringAt(0));
            ScopeType scope = parseLeaderboardScope(args.stringAt(1));
            int position = args.intAt(2);
            String metric = args.stringAt(3).toLowerCase(Locale.ROOT);
            if (period == null || scope == null || position <= 0) {
                return "points".equals(metric) ? "0" : "";
            }
            var list = top(period, scope, position);
            if (position > list.size()) {
                return "points".equals(metric) ? "0" : "";
            }
            Ranking ranking = list.get(position - 1);
            return switch (metric) {
                case "name" -> ranking.displayName();
                case "points" -> Long.toString(ranking.points());
                default -> "";
            };
        });
        return builder.register();
    }

    private static @Nullable Period parsePeriod(@Nullable String raw) {
        if (raw == null) return null;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "all" -> Period.ALL;
            case "week", "weekly" -> Period.WEEK;
            case "month", "monthly" -> Period.MONTH;
            default -> null;
        };
    }

    private static @Nullable ScopeType parseLeaderboardScope(@Nullable String raw) {
        if (raw == null) return null;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "player" -> ScopeType.PLAYER;
            case "island" -> ScopeType.ISLAND;
            case "team" -> ScopeType.TEAM;
            default -> null;
        };
    }

    // ---------- Shared Objective Advancement ----------

    static @Nullable List<Double> advance(List<ObjectiveSpec> objectives, List<Double> progress,
                                          TriggerSignal signal, EvalContext context, @Nullable Player player) {
        ArrayList<Double> changed = null;
        for (int index = 0; index < objectives.size(); index++) {
            ObjectiveSpec objective = objectives.get(index);
            if (!objective.triggerId().equals(signal.triggerId())) continue;
            double before = index < progress.size() ? progress.get(index) : 0.0;
            boolean replace = objective.mode() == ObjectiveMode.STATEFUL_VALUE;
            if (!replace && before >= objective.target()) continue;
            if (!ObjectiveMatcher.matches(objective, signal, context)) continue;
            double after = switch (objective.mode()) {
                case INCREMENTAL -> before + signal.amount();
                case STATEFUL_BOOL -> objective.triggerId().equals(PapiObjective.ID)
                        ? objective.target()
                        : (signal.amount() > 0.0 ? objective.target() : Double.NaN);
                case STATEFUL_VALUE -> sampleValue(objective, signal, player);
            };
            if (!Double.isFinite(after)) continue;
            after = Math.min(objective.target(), Math.max(0.0, after));
            if (after == before) continue;
            if (changed == null) {
                changed = new ArrayList<>(objectives.size());
                for (int i = 0; i < objectives.size(); i++) {
                    changed.add(i < progress.size() ? progress.get(i) : 0.0);
                }
            }
            changed.set(index, after);
        }
        return changed;
    }

    private static double sampleValue(ObjectiveSpec objective, TriggerSignal signal, @Nullable Player player) {
        if (objective.triggerId().equals(PapiObjective.ID) && player != null) {
            if (objective.params().get("placeholder") instanceof String placeholder) {
                return PapiObjective.sampleNumeric(player, placeholder);
            }
            return Double.NaN;
        }
        if (objective.params().get("value-var") instanceof String key) {
            double num = signal.numericVariable(key);
            if (Double.isFinite(num)) return num;
            String value = signal.variable(key);
            if (value == null) return Double.NaN;
            try {
                return Double.parseDouble(value.trim());
            } catch (NumberFormatException invalid) {
                return Double.NaN;
            }
        }
        return signal.amount();
    }

    static int satisfied(List<ObjectiveSpec> objectives, List<Double> progress) {
        int count = 0;
        int limit = Math.min(objectives.size(), progress.size());
        for (int index = 0; index < limit; index++) {
            if (progress.get(index) >= objectives.get(index).target()) count++;
        }
        return count;
    }

    // ---------- Scheduling Helpers ----------

    void runForPlayer(Player player, Runnable task) {
        if (closed) return;
        if (Bukkit.getServer() == null) {
            task.run();
            return;
        }
        scheduler.runHereOrForEntity(player, task, null);
    }

    // ---------- Bukkit Lifecycle Listeners ----------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        var futures = new ArrayList<CompletableFuture<Void>>(4);
        futures.add(storage.loadOwnerAsync(new Owner(ScopeType.PLAYER, playerId)));
        for (ScopeType teamScope : List.of(ScopeType.ISLAND, ScopeType.TEAM)) {
            Object scopeKey = scopes.resolveScopeKey(teamScope, playerId);
            if (scopeKey != null) {
                futures.add(storage.loadOwnerAsync(new Owner(teamScope, scopeKey)));
            }
        }
        futures.add(storage.loadPlayerClaimsAsync(playerId));

        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).whenComplete((_, error) -> {
            if (closed) return;
            if (error != null) {
                host.getSLF4JLogger().warn("Async progress preload failed for {}", playerId, error);
            }
            // Also preload hud_muted flag off-thread when ScopedStateStore is available
            ScopedStateStore store = stateSupplier.get();
            if (store != null) {
                try {
                    Boolean flag = store.getFlag(new ScopedStateStore.Address(ScopeType.PLAYER, playerId, HUD_MUTED_KEY));
                    hudMutedCache.put(playerId, Boolean.TRUE.equals(flag));
                } catch (RuntimeException ignored) {
                }
            }
            if (Bukkit.getServer() != null && player.isOnline()) {
                scheduler.runForEntity(player, () -> {
                    if (closed || !player.isOnline()) return;
                    challenges.onPlayerLoaded(player);
                    quests.onPlayerLoaded(player);
                }, null);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        hud.clearPlayer(event.getPlayer());
        hudMutedCache.remove(playerId);
        fallbackPinnedRefs.remove(playerId);
        cancellations.cancelAll(playerId);
        challenges.onPlayerQuit(playerId);
        quests.onPlayerQuit(playerId);
        storage.evictPlayer(playerId);
        for (ScopeType teamScope : List.of(ScopeType.ISLAND, ScopeType.TEAM)) {
            var provider = scopes.provider(teamScope);
            Object scopeKey = provider == null ? null : provider.resolveScopeKey(playerId);
            if (scopeKey != null && provider.onlineMembers(scopeKey).stream().allMatch(playerId::equals)) {
                storage.evictOwner(new Owner(teamScope, scopeKey));
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAdvancementProgress(AdvancementProgressEvent event) {
        Player player = event.player();
        if (player == null) return;
        var node = event.node();
        AdvancementService adv = this.advancements;
        double current = event.newValue();
        double target = event.target();
        if (adv != null) {
            var view = adv.view(player.getUniqueId(), node.id());
            if (view != null) {
                current = view.current();
                target = view.target();
            }
        }
        hud.notifyProgress(player, new ProgressFeedbackHud.HudEntry(
                "adv:" + node.id(), "adv", node.id(), node.title(), current, target, false));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onAdvancementComplete(AdvancementCompleteEvent event) {
        Owner owner = new Owner(event.ownerType(), event.ownerKey());
        awardPoints(owner, event.player(), event.node().points());
        Player player = event.player();
        if (player != null) {
            var node = event.node();
            hud.notifyProgress(player, new ProgressFeedbackHud.HudEntry(
                    "adv:" + node.id(), "adv", node.id(), node.title(),
                    node.totalTarget(), node.totalTarget(), true));
        }
    }

    @Override
    public void close() throws SQLException {
        if (closed) return;
        closed = true;
        if (flushTask != null) flushTask.cancel();
        if (expirySweepTask != null) expirySweepTask.cancel();
        HandlerList.unregisterAll(this);
        quests.close();
        challenges.close();
        hud.close();
        for (AutoCloseable handle : handles) {
            try {
                handle.close();
            } catch (Exception error) {
                host.getSLF4JLogger().warn("Failed to close ProgressModes handle", error);
            }
        }
        handles.clear();
        storage.close();
    }

    /** Lightweight EvalContext exposing typed {@code scope_key} and lazily formatted {@code scope_id}. */
    static final class ScopedContext implements EvalContext {
        private final Plugin plugin;
        private final @Nullable Player player;
        private final String sourceId;
        private final Owner owner;
        private final Map<TypedKey<?>, Object> attachments;
        private @Nullable String cachedScopeId;
        private @Nullable Map<String, String> cachedVariables;

        ScopedContext(Plugin plugin, @Nullable Player player, String sourceId, Owner owner,
                      Map<TypedKey<?>, Object> attachments) {
            this.plugin = plugin;
            this.player = player;
            this.sourceId = sourceId;
            this.owner = owner;
            this.attachments = Map.copyOf(attachments);
        }

        <T> ScopedContext withAttachment(TypedKey<T> key, T value) {
            var copy = new HashMap<TypedKey<?>, Object>(attachments);
            copy.put(key, key.type().cast(value));
            return new ScopedContext(plugin, player, sourceId, owner, copy);
        }

        private String formattedScopeId() {
            String value = cachedScopeId;
            if (value == null) {
                value = owner.serializedId();
                cachedScopeId = value;
            }
            return value;
        }

        @Override public @Nullable Player player() { return player; }
        @Override public @Nullable Plugin plugin() { return plugin; }

        @Override
        public @Nullable Object rawVariable(String key) {
            return switch (key) {
                case "node", "source" -> sourceId;
                case "scope_key" -> owner.scopeKey();
                case "scope_type" -> owner.type().name();
                case "scope_id" -> formattedScopeId();
                default -> null;
            };
        }

        @Override
        public @Nullable String variable(String key) {
            return switch (key) {
                case "node", "source" -> sourceId;
                case "scope_type" -> owner.type().name();
                case "scope_id", "scope_key" -> formattedScopeId();
                default -> null;
            };
        }

        @Override
        public Map<String, String> variables() {
            Map<String, String> map = cachedVariables;
            if (map == null) {
                map = Map.of("node", sourceId, "scope_type", owner.type().name(), "scope_id", formattedScopeId());
                cachedVariables = map;
            }
            return map;
        }

        @Override
        public <T> @Nullable T attachment(TypedKey<T> key) {
            Object raw = attachments.get(key);
            return raw != null && key.type().isInstance(raw) ? key.type().cast(raw) : null;
        }

        @Override
        public Map<TypedKey<?>, Object> attachments() {
            return attachments;
        }
    }
}
