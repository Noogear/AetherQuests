package com.aether.quests.engine;

import com.aether.action.ActionKeys;
import com.aether.action.ActionResult;
import com.aether.action.ActionType;
import com.aether.action.ConditionType;
import com.aether.action.EvalContext;
import com.aether.action.ReactionCancellation;
import com.aether.action.meta.ParamSpec;
import com.aether.objective.InteractiveSettlement;
import com.aether.objective.InteractiveTriggerChannel;
import com.aether.objective.ObjectiveDispatchIndex;
import com.aether.objective.ObjectiveEvaluator;
import com.aether.objective.ObjectiveRuntimeBinding;
import com.aether.objective.ObjectiveSpec;
import com.aether.objective.ObjectiveValidator;
import com.aether.objective.PapiObjective;
import com.aether.objective.SubmitOutcome;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.ValidationReport;
import com.aether.quests.api.event.QuestCancelEvent;
import com.aether.quests.api.event.QuestCompleteEvent;
import com.aether.quests.api.event.QuestExpireEvent;
import com.aether.quests.api.event.QuestStageCompleteEvent;
import com.aether.quests.api.event.QuestStartEvent;
import com.aether.quests.engine.ProgressStorage.ActiveQuestState;
import com.aether.quests.engine.ProgressStorage.Owner;
import com.aether.quests.engine.ProgressStorage.QuestHistoryState;
import com.aether.quests.engine.QuestCatalogCompiler.Catalog;
import com.aether.quests.engine.QuestCatalogCompiler.ObjRef;
import com.aether.runtime.PaperRuntime;
import com.aether.text.placeholder.registry.CompiledExpansion;
import com.aether.text.placeholder.registry.PlaceholderModuleBuilder;
import com.aether.trigger.bus.PlayerInterestIndex;
import com.aether.trigger.bus.TriggerSignal;
import com.aether.trigger.scope.ScopeRegistry;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class QuestEngine implements QuestService, AutoCloseable {
    private record Source(Plugin owner, String id) {}
    private record ActiveKey(Owner owner, String questId) {}

    /** Immutable per-player snapshot for lock-free, SQL-free PlaceholderAPI queries from any thread. */
    static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(0, 0, 0, Map.of(), Map.of(), Map.of());

        record OwnerCounts(int active, int completed) {}
        record NodeMetrics(String owner, Status status, int stageIndex, double current, double target, long expiresAt) {}

        final int activeCount;
        final int limit;
        final int completedCount;
        final Map<String, OwnerCounts> byOwner;
        final Map<String, NodeMetrics> nodes;
        final Map<String, Map<String, NodeMetrics>> nodesByOwner;

        Snapshot(int activeCount, int limit, int completedCount,
                 Map<String, OwnerCounts> byOwner,
                 Map<String, NodeMetrics> nodes,
                 Map<String, Map<String, NodeMetrics>> nodesByOwner) {
            this.activeCount = activeCount;
            this.limit = limit;
            this.completedCount = completedCount;
            this.byOwner = byOwner;
            this.nodes = nodes;
            this.nodesByOwner = nodesByOwner;
        }
    }

    private final ProgressModes modes;
    private final ProgressStorage storage;
    private final RotationScheduler rotations;
    private final QuestCatalogCompiler compiler;
    private final QuestStatusEvaluator evaluator;
    private final ObjectiveRuntimeBinding runtimeBinding;
    private final int defaultLimit;
    private final Object acceptLock = new Object();

    private final Map<Source, Pack> packs = new LinkedHashMap<>();
    private final Map<Source, AutoCloseable> packHandles = new HashMap<>();
    private final List<AutoCloseable> engineHandles = new ArrayList<>();
    private final ConcurrentHashMap<String, Boolean> enabledOverrides = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ActiveKey, Long> timedQuests = new ConcurrentHashMap<>();
    private final AtomicLong nextExpiryMillis = new AtomicLong(Long.MAX_VALUE);
    private final ConcurrentHashMap<ActiveKey, ReactionCancellation> activeCancellations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, WeakReference<Player>> knownActors = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, BitSet> playerInterest = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final PlayerInterestIndex interestIndex = (playerId, slot) -> {
        BitSet bits = playerInterest.get(playerId);
        return bits == null || bits.get(slot);
    };

    private volatile Catalog catalog = Catalog.EMPTY;

    QuestEngine(ProgressModes modes, ProgressStorage storage, RotationScheduler rotations, int defaultLimit) {
        this.modes = Objects.requireNonNull(modes, "modes");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.rotations = Objects.requireNonNull(rotations, "rotations");
        if (defaultLimit < 1) throw new IllegalArgumentException("quest-limit must be positive");
        this.defaultLimit = defaultLimit;
        this.compiler = new QuestCatalogCompiler(modes);
        this.evaluator = new QuestStatusEvaluator(
                modes, storage, rotations, defaultLimit,
                this::isCategoryEnabled, this::isPoolEnabled, this::isEnabledIn, this::isQuestIdEnabled
        );
        this.runtimeBinding = new ObjectiveRuntimeBinding(
                modes.host, modes.bus, modes.spatial, interestIndex, this::onSignal, this::evaluatePapi);
        registerActionWords();
        engineHandles.add(modes.scopes.listen(modes.host, this::onScopeEvent));
    }

    private void registerActionWords() {
        var registry = modes.actions.registry();
        engineHandles.add(registry.register(ConditionType.of(ActionKeys.of(modes.host, "quest_active"), "progress",
                (ctx, raw) -> ctx.player() != null && isActive(ctx.player().getUniqueId(), raw.trim()),
                ParamSpec.ref("quest", true, "quest"))));
        engineHandles.add(registry.register(ConditionType.of(ActionKeys.of(modes.host, "quest_done"), "progress",
                (ctx, raw) -> ctx.player() != null && isCompleted(ctx.player().getUniqueId(), raw.trim()),
                ParamSpec.ref("quest", true, "quest"))));
        engineHandles.add(registry.register(ActionType.progress(ActionKeys.of(modes.host, "start_quest"), raw -> ctx -> {
            if (ctx.player() == null) return ActionResult.fail("PLAYER_REQUIRED", null);
            String id = ctx.expand(raw).trim();
            return start(ctx.player(), id)
                    ? ActionResult.CONTINUE
                    : ActionResult.fail("QUEST_CANNOT_START", null);
        }, ParamSpec.ref("quest", true, "quest"))));
        engineHandles.add(registry.register(ActionType.progress(ActionKeys.of(modes.host, "cancel_quest"), raw -> ctx -> {
            if (ctx.player() == null) return ActionResult.fail("PLAYER_REQUIRED", null);
            String id = ctx.expand(raw).trim();
            return cancel(ctx.player(), id)
                    ? ActionResult.CONTINUE
                    : ActionResult.fail("QUEST_CANNOT_CANCEL", null);
        }, ParamSpec.ref("quest", true, "quest"))));
        engineHandles.add(registry.register(ActionType.progress(ActionKeys.of(modes.host, "submit_quest"), raw -> ctx -> {
            if (ctx.player() == null) return ActionResult.fail("PLAYER_REQUIRED", null);
            String id = ctx.expand(raw).trim();
            SubmitOutcome outcome = submit(ctx.player(), id);
            return outcome.success()
                    ? ActionResult.CONTINUE
                    : ActionResult.fail(outcome.reason(), null);
        }, ParamSpec.ref("quest", true, "quest"))));
    }

    @Override
    public ValidationReport validatePack(Pack pack, Set<String> knownCategories, Set<String> knownQuests) {
        return compiler.validatePack(pack, knownCategories, knownQuests);
    }

    @Override
    public synchronized AutoCloseable registerPack(Plugin owner, String sourceId, Pack pack) {
        if (modes.closed) throw new IllegalStateException("Progress modes are closed");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(pack, "pack");
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("Quest pack sourceId must not be blank");
        }
        var key = new Source(owner, sourceId);
        var candidate = new LinkedHashMap<>(packs);
        candidate.put(key, pack);
        Catalog compiled = compiler.compileAll(candidate.values());
        installCatalog(compiled);
        packs.clear();
        packs.putAll(candidate);

        AutoCloseable existing = packHandles.get(key);
        if (existing == null) {
            AutoCloseable handle = new AutoCloseable() {
                @Override
                public void close() {
                    unregisterPack(key);
                    if (owner != modes.host) modes.hub.forget(owner, this);
                }
            };
            if (owner != modes.host) modes.hub.track(owner, handle);
            packHandles.put(key, handle);
            return handle;
        }
        return existing;
    }

    private synchronized void unregisterPack(Source key) {
        packHandles.remove(key);
        if (modes.closed || !packs.containsKey(key)) return;
        var candidate = new LinkedHashMap<>(packs);
        candidate.remove(key);
        Catalog compiled = compiler.compileAll(candidate.values());
        installCatalog(compiled);
        packs.clear();
        packs.putAll(candidate);
        packHandles.keySet().retainAll(packs.keySet());
    }

    private void installCatalog(Catalog next) {
        rotations.configure(next.poolsById().values());
        runtimeBinding.reconfigure(next.dispatchByTrigger().keySet(), next.spatialRegistrations(), hasActivePapi(next));
        this.catalog = next;
        playerInterest.clear();
        if (Bukkit.getServer() != null) {
            for (Player online : Bukkit.getOnlinePlayers()) {
                modes.runForPlayer(online, () -> {
                    tryAutoStart(online);
                    scanStateful(online);
                    rebuildPlayerState(online);
                });
            }
        }
    }

    private boolean hasActivePapi(Catalog snap) {
        ObjectiveDispatchIndex<ObjRef> idx = snap.dispatchByTrigger().get(PapiObjective.ID);
        if (idx == null || idx.isEmpty()) return false;
        for (ObjRef ref : idx.all()) {
            if (isEnabledIn(snap, ref.definition())) return true;
        }
        return false;
    }

    // ---------- Read Queries ----------

    @Override
    public List<Category> categories() {
        return catalog.categoriesById().values().stream()
                .sorted(Comparator.comparing(Category::id))
                .toList();
    }

    @Override
    public List<Definition> definitions() {
        return catalog.defsById().values().stream()
                .sorted(Comparator.comparing(Definition::id))
                .toList();
    }

    @Override
    public List<Pool> pools() {
        return catalog.poolsById().values().stream()
                .sorted(Comparator.comparing(Pool::id))
                .toList();
    }

    @Override public @Nullable Definition definition(String id) { return id == null ? null : catalog.defsById().get(id); }
    @Override public @Nullable Category category(String id) { return id == null ? null : catalog.categoriesById().get(id); }
    @Override public @Nullable Pool pool(String id) { return id == null ? null : catalog.poolsById().get(id); }

    @Override
    public void setEnabledOverride(String id, @Nullable Boolean enabled) {
        Objects.requireNonNull(id, "id");
        if (enabled == null) enabledOverrides.remove(id);
        else enabledOverrides.put(id, enabled);
        runtimeBinding.syncPapi(hasActivePapi(catalog));
        playerInterest.clear();
        if (Bukkit.getServer() != null) {
            for (Player online : Bukkit.getOnlinePlayers()) {
                modes.runForPlayer(online, () -> rebuildPlayerState(online));
            }
        }
    }

    public boolean isCategoryEnabled(Category category) {
        Boolean override = enabledOverrides.get(category.id());
        return override != null ? override : category.enabled();
    }

    public boolean isPoolEnabled(Pool pool) {
        Boolean override = enabledOverrides.get(pool.id());
        return override != null ? override : pool.enabled();
    }

    @Override
    public boolean isEnabled(Definition definition) {
        return isEnabledIn(catalog, definition);
    }

    private boolean isEnabledIn(Catalog snap, Definition def) {
        if (!def.category().isEmpty()) {
            Category cat = snap.categoriesById().get(def.category());
            if (cat == null || !isCategoryEnabled(cat)) return false;
        }
        Boolean override = enabledOverrides.get(def.id());
        return override != null ? override : def.enabled();
    }

    private boolean isQuestIdEnabled(String questId) {
        Definition def = catalog.defsById().get(questId);
        return def != null && isEnabledIn(catalog, def);
    }

    public boolean isActive(UUID playerId, String questId) {
        View view = view(playerId, questId);
        return view != null && view.status() == Status.ACTIVE;
    }

    public boolean isCompleted(UUID playerId, String questId) {
        Definition def = definition(questId);
        if (def == null) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;
        return storage.getQuestHistory(owner, def.id()).completionCount() > 0;
    }

    @Override
    public @Nullable View view(UUID playerId, String questId) {
        Objects.requireNonNull(playerId, "playerId");
        Catalog snap = this.catalog;
        Definition def = snap.defsById().get(questId);
        if (def == null) return null;
        Player online = resolveOnlinePlayer(playerId);
        return evaluator.buildView(snap, def, playerId, online, modes.clock.millis());
    }

    @Override
    public List<View> views(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Catalog snap = this.catalog;
        Player online = resolveOnlinePlayer(playerId);
        long now = modes.clock.millis();
        var list = new ArrayList<View>(snap.defsById().size());
        for (Definition def : definitions()) {
            list.add(evaluator.buildView(snap, def, playerId, online, now));
        }
        return List.copyOf(list);
    }

    @Override
    public int activeCount(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        return evaluator.countActiveLimited(catalog, playerId, null, modes.clock.millis());
    }

    @Override
    public int questLimit(UUID playerId, @Nullable String categoryId) {
        Objects.requireNonNull(playerId, "playerId");
        Player online = resolveOnlinePlayer(playerId);
        return evaluator.resolveQuestLimit(catalog, online, categoryId);
    }

    @Override
    public int completedCount(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Catalog snap = this.catalog;
        int count = 0;
        for (Definition def : snap.defsById().values()) {
            Owner owner = modes.owner(playerId, def.scope());
            if (owner != null && storage.getQuestHistory(owner, def.id()).completionCount() > 0) {
                count++;
            }
        }
        return count;
    }

    // ---------- Quest Lifecycle (start / cancel / fail / complete / revoke / setProgress) ----------

    @Override
    public boolean start(Player player, String questId) {
        Objects.requireNonNull(player, "player");
        Catalog snap = this.catalog;
        Definition def = snap.defsById().get(questId);
        if (modes.closed || def == null) return false;
        Owner owner = modes.owner(player, def.scope());
        if (owner == null) return false;

        long now = modes.clock.millis();
        String poolInstanceId = "";
        long poolEndsAt = Long.MAX_VALUE;
        Pool pool = rotations.poolForQuest(def.id());
        if (pool != null) {
            var sel = rotations.selectionForQuest(owner, def.id(), now, this::isQuestIdEnabled, isPoolEnabled(pool));
            if (sel == null || !sel.quests().contains(def.id())) {
                runHook(player, def, owner, def.onDeny(), null);
                return false;
            }
            poolInstanceId = sel.poolInstanceId();
            poolEndsAt = sel.expiresAt();
        }

        ReactionCancellation cancelToken;
        synchronized (acceptLock) {
            synchronized (modes.lock(owner)) {
                ActiveQuestState active = storage.getActiveQuest(owner, def.id());
                QuestHistoryState history = storage.getQuestHistory(owner, def.id());
                Status status = evaluator.evaluateStatus(snap, def, owner, active, history, player, now, poolInstanceId);
                if (status != Status.AVAILABLE) {
                    if (status == Status.LOCKED) {
                        runHook(player, def, owner, def.onDeny(), null);
                    }
                    return false;
                }
                if (def.countsTowardsLimit() && !evaluator.hasLimitCapacity(snap, player, def, now)) {
                    runHook(player, def, owner, def.onDeny(), null);
                    return false;
                }

                long deadline = Long.MAX_VALUE;
                if (def.timeLimitMillis() > 0L) {
                    deadline = Math.min(deadline, now + def.timeLimitMillis());
                }
                if (def.timeWindow() != null) {
                    deadline = Math.min(deadline, def.timeWindow().closesAtMillis());
                }
                if (poolEndsAt < Long.MAX_VALUE) {
                    deadline = Math.min(deadline, poolEndsAt);
                }
                long effectiveExpires = deadline == Long.MAX_VALUE ? 0L : deadline;

                ActiveQuestState started = new ActiveQuestState(
                        poolInstanceId, 0, List.of(), now, effectiveExpires, 1L);
                storage.putActiveQuest(owner, def.id(), started);
                knownActors.put(player.getUniqueId(), new WeakReference<>(player));
                var activeKey = new ActiveKey(owner, def.id());
                trackTimedQuest(activeKey, effectiveExpires);
                cancelToken = new ReactionCancellation();
                ReactionCancellation oldToken = activeCancellations.put(activeKey, cancelToken);
                if (oldToken != null) oldToken.cancel();
                modes.cancellations.register(cancelKey(owner), "qst:" + def.id(), cancelToken);
            }
        }

        runHook(player, def, owner, def.startActions(), cancelToken);
        PaperRuntime.callEvent(new QuestStartEvent(
                player, def, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));
        refreshMembers(owner, player.getUniqueId());
        scanStatefulForQuest(player, def);
        return true;
    }

    @Override
    public SubmitOutcome submit(Player player, String questId) {
        return submit(player, questId, null);
    }

    @Override
    public SubmitOutcome submit(Player player, String questId, @Nullable Integer objectiveIndex) {
        Objects.requireNonNull(player, "player");
        Catalog snap = this.catalog;
        Definition def = snap.defsById().get(questId);
        if (modes.closed || def == null) {
            return SubmitOutcome.fail(SubmitOutcome.REASON_INVALID);
        }
        if (!isEnabledIn(snap, def)) {
            return SubmitOutcome.fail(SubmitOutcome.REASON_DISABLED);
        }
        Owner owner = modes.owner(player, def.scope());
        if (owner == null) {
            return SubmitOutcome.fail(SubmitOutcome.REASON_LOCKED);
        }
        if (owner.type() == ScopeType.ISLAND || owner.type() == ScopeType.TEAM) {
            var policy = modes.teamPolicy(owner.type());
            if (policy != null && !policy.canContribute(player.getUniqueId(), owner.scopeKey())) {
                runHook(player, def, owner, def.onDeny(), null);
                return SubmitOutcome.fail(SubmitOutcome.REASON_CONTRIBUTE_DENIED);
            }
        }

        if (storage.getActiveQuest(owner, def.id()) == null && def.autoStart()) {
            start(player, def.id());
        }

        long now = modes.clock.millis();
        boolean expiredNow = false;
        boolean denied = false;
        boolean stageCompleted = false;
        boolean questCompleted = false;
        int completedStageIdx = -1;
        int newCompletionCount = 0;
        double hudCurrent = 0.0;
        double hudTarget = 0.0;

        synchronized (modes.lock(owner)) {
            ActiveQuestState active = storage.getActiveQuest(owner, def.id());
            if (active == null) {
                return SubmitOutcome.fail(SubmitOutcome.REASON_NOT_ACTIVE);
            }

            Pool pool = rotations.poolForQuest(def.id());
            if (pool != null) {
                var sel = rotations.selectionForQuest(owner, def.id(), now, this::isQuestIdEnabled, isPoolEnabled(pool));
                if (sel == null || !sel.poolInstanceId().equals(active.poolInstanceId()) || !sel.quests().contains(def.id())) {
                    expireActiveLocked(owner, def, active);
                    expiredNow = true;
                }
            }
            if (!expiredNow && active.expiresAt() > 0L && active.expiresAt() <= now) {
                expireActiveLocked(owner, def, active);
                expiredNow = true;
            }

            if (!expiredNow) {
                int stageIdx = active.stageIndex();
                if (stageIdx < 0 || stageIdx >= def.stages().size()) {
                    return SubmitOutcome.fail(SubmitOutcome.REASON_INVALID);
                }
                Stage stage = def.stages().get(stageIdx);
                if (objectiveIndex != null && (objectiveIndex < 0 || objectiveIndex >= stage.objectives().size())) {
                    return SubmitOutcome.fail(SubmitOutcome.REASON_INVALID);
                }

                boolean hasInteractive;
                if (objectiveIndex != null) {
                    ObjectiveSpec spec = stage.objectives().get(objectiveIndex);
                    double cur = objectiveIndex < active.criteria().size() ? active.criteria().get(objectiveIndex) : 0.0;
                    hasInteractive = InteractiveTriggerChannel.isInteractive(spec.triggerId()) && cur < spec.target();
                } else {
                    hasInteractive = ObjectiveValidator.hasUnfinishedInteractive(stage.objectives(), active.criteria());
                }
                if (!hasInteractive) {
                    return SubmitOutcome.fail(SubmitOutcome.REASON_NO_INTERACTIVE);
                }

                var req = new InteractiveSettlement.Request(
                        modes.host, player, modes.actions, stage.objectives(), active.criteria(),
                        idx -> ObjRef.objectiveId(def.id(), stageIdx, idx), snap.scanners(),
                        "aether-quests",
                        "qst-pay/" + owner.type() + "/" + owner.serializedId() + "/" + def.id() + "/" + stageIdx + "/" + active.version(),
                        "quest:" + def.id()
                );

                List<Double> nextCriteria;
                if (objectiveIndex == null && stage.atomicSubmit()) {
                    var res = InteractiveSettlement.settleAtomicBatch(req, 1, true, null);
                    if (!res.succeeded()) {
                        denied = true;
                        nextCriteria = null;
                    } else {
                        nextCriteria = res.afterCriteria();
                    }
                } else {
                    var res = InteractiveSettlement.settleIncremental(req, objectiveIndex);
                    if (!res.progressed()) {
                        denied = true;
                        nextCriteria = null;
                    } else {
                        nextCriteria = res.afterCriteria();
                    }
                }

                if (!denied && nextCriteria != null) {
                    hudTarget = stage.totalTarget();
                    if (QuestStatusEvaluator.stageSatisfied(stage, nextCriteria)) {
                        stageCompleted = true;
                        completedStageIdx = stageIdx;
                        int nextStage = stageIdx + 1;
                        if (nextStage >= def.stages().size()) {
                            questCompleted = true;
                            QuestHistoryState prev = storage.getQuestHistory(owner, def.id());
                            newCompletionCount = prev.completionCount() + 1;
                            storage.removeActiveQuest(owner, def.id());
                            timedQuests.remove(new ActiveKey(owner, def.id()));
                            storage.putQuestHistory(owner, def.id(), new QuestHistoryState(
                                    newCompletionCount, now, now + def.cooldownMillis(), Status.COMPLETED));
                        } else {
                            storage.putActiveQuest(owner, def.id(), new ActiveQuestState(
                                    active.poolInstanceId(), nextStage, List.of(),
                                    active.startedAt(), active.expiresAt(), active.version() + 1));
                        }
                        hudCurrent = hudTarget;
                    } else {
                        storage.putActiveQuest(owner, def.id(), active.withCriteria(nextCriteria));
                        hudCurrent = QuestStatusEvaluator.sumCriteria(stage.objectives(), nextCriteria);
                    }
                }
            }
        }

        if (expiredNow) {
            runHook(player, def, owner, def.expiryActions(), null);
            PaperRuntime.callEvent(new QuestExpireEvent(
                    player.getUniqueId(), def, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));
            refreshMembers(owner, player.getUniqueId());
            return SubmitOutcome.fail(SubmitOutcome.REASON_EXPIRED);
        }
        if (denied) {
            runHook(player, def, owner, def.onDeny(), null);
            return SubmitOutcome.fail(SubmitOutcome.REASON_INSUFFICIENT);
        }

        int overflow = 0;
        if (stageCompleted) {
            Stage stage = def.stages().get(completedStageIdx);
            overflow += deliverStageRewards(player, def, completedStageIdx, stage, owner, now);
            PaperRuntime.callEvent(new QuestStageCompleteEvent(
                    player, def, completedStageIdx, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));
        }
        if (questCompleted) {
            overflow += deliverQuestRewards(player, def, owner, newCompletionCount, now);
            modes.awardPoints(owner, player, def.points());
            PaperRuntime.callEvent(new QuestCompleteEvent(
                    player, def, owner.type(), owner.scopeKey(), newCompletionCount, def.points(),
                    PaperRuntime.isCurrentThreadAsync()));
            notifyHud(player, def, hudTarget, hudTarget, true);
            refreshMembers(owner, player.getUniqueId());
            tryAutoStart(player);
            return SubmitOutcome.ok(1, overflow);
        }
        notifyHud(player, def, hudCurrent, hudTarget, false);
        refreshMembers(owner, player.getUniqueId());
        if (stageCompleted) {
            scanStatefulForQuest(player, def);
            return SubmitOutcome.ok(1, overflow);
        }
        return SubmitOutcome.partialProgress();
    }

    @Override
    public boolean cancel(Player player, String questId) {
        Objects.requireNonNull(player, "player");
        Definition def = definition(questId);
        if (modes.closed || def == null || !def.cancellable()) return false;
        Owner owner = modes.owner(player, def.scope());
        if (owner == null) return false;

        long now = modes.clock.millis();
        synchronized (modes.lock(owner)) {
            ActiveQuestState active = storage.getActiveQuest(owner, def.id());
            if (active == null || (active.expiresAt() > 0L && active.expiresAt() <= now)) {
                return false;
            }
            storage.removeActiveQuest(owner, def.id());
            cancelQuestReactions(owner, def.id());
        }

        runHook(player, def, owner, def.cancelActions(), null);
        PaperRuntime.callEvent(new QuestCancelEvent(
                player, def, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));
        refreshMembers(owner, player.getUniqueId());
        return true;
    }

    @Override
    public boolean fail(UUID playerId, String questId) {
        Objects.requireNonNull(playerId, "playerId");
        Definition def = definition(questId);
        if (modes.closed || def == null) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;

        synchronized (modes.lock(owner)) {
            ActiveQuestState active = storage.getActiveQuest(owner, def.id());
            if (active == null) return false;
            storage.removeActiveQuest(owner, def.id());
            cancelQuestReactions(owner, def.id());
            QuestHistoryState prev = storage.getQuestHistory(owner, def.id());
            storage.putQuestHistory(owner, def.id(), new QuestHistoryState(
                    prev.completionCount(), prev.lastCompletedAt(), prev.cooldownUntil(), Status.FAILED));
        }

        refreshMembers(owner, playerId);
        return true;
    }

    @Override
    public boolean complete(UUID playerId, String questId) {
        Objects.requireNonNull(playerId, "playerId");
        Definition def = definition(questId);
        if (modes.closed || def == null) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;

        Player online = resolveOnlinePlayer(playerId);
        long now = modes.clock.millis();
        int newCount;
        synchronized (modes.lock(owner)) {
            QuestHistoryState prev = storage.getQuestHistory(owner, def.id());
            storage.removeActiveQuest(owner, def.id());
            cancelQuestReactions(owner, def.id());
            newCount = prev.completionCount() + 1;
            storage.putQuestHistory(owner, def.id(), new QuestHistoryState(
                    newCount, now, now + def.cooldownMillis(), Status.COMPLETED));
        }

        if (online != null && online.isOnline()) {
            deliverQuestRewards(online, def, owner, newCount, now);
            notifyHud(online, def, def.stages().getLast().totalTarget(), def.stages().getLast().totalTarget(), true);
        }
        modes.awardPoints(owner, online, def.points());
        PaperRuntime.callEvent(new QuestCompleteEvent(
                online, def, owner.type(), owner.scopeKey(), newCount, def.points(),
                PaperRuntime.isCurrentThreadAsync()));
        refreshMembers(owner, playerId);
        if (online != null && online.isOnline()) {
            tryAutoStart(online);
        }
        return true;
    }

    @Override
    public boolean revoke(UUID playerId, String questId) {
        Objects.requireNonNull(playerId, "playerId");
        Definition def = definition(questId);
        if (modes.closed || def == null) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;

        synchronized (modes.lock(owner)) {
            storage.removeActiveQuest(owner, def.id());
            storage.removeQuestHistory(owner, def.id());
            cancelQuestReactions(owner, def.id());
        }
        refreshMembers(owner, playerId);
        return true;
    }

    @Override
    public boolean setProgress(UUID playerId, String questId, @Nullable Integer objectiveIndex,
                               double amount, boolean relative) {
        Objects.requireNonNull(playerId, "playerId");
        Definition def = definition(questId);
        if (modes.closed || def == null || !Double.isFinite(amount)) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;

        Player online = resolveOnlinePlayer(playerId);
        long now = modes.clock.millis();
        boolean stageCompleted = false;
        boolean questCompleted = false;
        int completedStageIdx = -1;
        int newCompletionCount = 0;

        synchronized (modes.lock(owner)) {
            ActiveQuestState active = storage.getActiveQuest(owner, def.id());
            if (active == null || active.stageIndex() < 0 || active.stageIndex() >= def.stages().size()) {
                return false;
            }
            Stage stage = def.stages().get(active.stageIndex());
            if (objectiveIndex != null && (objectiveIndex < 0 || objectiveIndex >= stage.objectives().size())) {
                return false;
            }
            var criteria = new ArrayList<Double>(stage.objectives().size());
            for (int i = 0; i < stage.objectives().size(); i++) {
                double cur = i < active.criteria().size() ? active.criteria().get(i) : 0.0;
                if (objectiveIndex == null || objectiveIndex == i) {
                    double target = stage.objectives().get(i).target();
                    double next = relative ? cur + amount : amount;
                    criteria.add(Math.clamp(next, 0.0, target));
                } else {
                    criteria.add(cur);
                }
            }
            if (QuestStatusEvaluator.stageSatisfied(stage, criteria)) {
                stageCompleted = true;
                completedStageIdx = active.stageIndex();
                int nextStage = active.stageIndex() + 1;
                if (nextStage >= def.stages().size()) {
                    questCompleted = true;
                    QuestHistoryState prev = storage.getQuestHistory(owner, def.id());
                    newCompletionCount = prev.completionCount() + 1;
                    storage.removeActiveQuest(owner, def.id());
                    timedQuests.remove(new ActiveKey(owner, def.id()));
                    storage.putQuestHistory(owner, def.id(), new QuestHistoryState(
                            newCompletionCount, now, now + def.cooldownMillis(), Status.COMPLETED));
                } else {
                    storage.putActiveQuest(owner, def.id(), new ActiveQuestState(
                            active.poolInstanceId(), nextStage, List.of(),
                            active.startedAt(), active.expiresAt(), active.version() + 1));
                }
            } else {
                storage.putActiveQuest(owner, def.id(), active.withCriteria(criteria));
            }
        }

        if (stageCompleted) {
            Stage stage = def.stages().get(completedStageIdx);
            if (online != null && online.isOnline()) {
                deliverStageRewards(online, def, completedStageIdx, stage, owner, now);
            }
            PaperRuntime.callEvent(new QuestStageCompleteEvent(
                    online, def, completedStageIdx, owner.type(), owner.scopeKey(),
                    PaperRuntime.isCurrentThreadAsync()));
        }
        if (questCompleted) {
            if (online != null && online.isOnline()) {
                deliverQuestRewards(online, def, owner, newCompletionCount, now);
            }
            modes.awardPoints(owner, online, def.points());
            PaperRuntime.callEvent(new QuestCompleteEvent(
                    online, def, owner.type(), owner.scopeKey(), newCompletionCount, def.points(),
                    PaperRuntime.isCurrentThreadAsync()));
            if (online != null && online.isOnline()) {
                tryAutoStart(online);
            }
        }
        refreshMembers(owner, playerId);
        return true;
    }

    @Override
    public CompletableFuture<Void> resetScope(ScopeType scope, Object scopeKey, @Nullable String questId) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(scopeKey, "scopeKey");
        Owner owner = new Owner(scope, scopeKey);
        if (questId == null) {
            timedQuests.keySet().removeIf(k -> k.owner().equals(owner));
            activeCancellations.entrySet().removeIf(e -> {
                if (e.getKey().owner().equals(owner)) {
                    e.getValue().cancel();
                    return true;
                }
                return false;
            });
            modes.cancellations.cancelAll(cancelKey(owner));
        } else {
            cancelQuestReactions(owner, questId);
        }
        CompletableFuture<Void> future = storage.resetQuestScopeAsync(scope, scopeKey, questId);
        refreshMembers(owner, null);
        return future;
    }

    // ---------- Signal, Spatial, PAPI & Stateful Dispatch ----------

    public void scanStateful(Player player) {
        if (modes.closed || player == null) return;
        Catalog snap = this.catalog;
        Set<Definition> visited = snap.statefulRefs().size() > 1 ? new LinkedHashSet<>(snap.statefulRefs().size()) : null;
        for (ObjRef ref : snap.statefulRefs()) {
            Definition def = ref.definition();
            if (visited != null && !visited.add(def)) continue;
            if (!isEnabledIn(snap, def)) continue;
            scanStatefulForQuest(player, def);
        }
    }

    private void scanStatefulForQuest(Player player, Definition def) {
        if (modes.closed || player == null) return;
        Catalog snap = this.catalog;
        if (!isEnabledIn(snap, def)) return;
        Owner owner = modes.owner(player, def.scope());
        if (owner == null) return;
        var registry = modes.objectiveRegistry();
        int maxHops = def.stages().size();
        for (int hop = 0; hop < maxHops; hop++) {
            ActiveQuestState active = storage.getActiveQuest(owner, def.id());
            if (active == null || active.stageIndex() < 0 || active.stageIndex() >= def.stages().size()) return;
            int beforeStage = active.stageIndex();
            Stage stage = def.stages().get(beforeStage);
            boolean anySampled = false;
            for (ObjectiveSpec obj : stage.objectives()) {
                TriggerSignal sampleSignal = ObjectiveEvaluator.sampleStateful(obj, player, registry);
                if (sampleSignal != null) {
                    applySignal(snap, def, player, sampleSignal);
                    anySampled = true;
                }
            }
            if (!anySampled) return;
            ActiveQuestState after = storage.getActiveQuest(owner, def.id());
            if (after == null || after.stageIndex() == beforeStage) return;
        }
    }

    private void evaluatePapi(Player player) {
        if (modes.closed || player == null) return;
        Catalog snap = this.catalog;
        ObjectiveDispatchIndex<ObjRef> idx = snap.dispatchByTrigger().get(PapiObjective.ID);
        if (idx == null || idx.isEmpty()) return;
        var signal = TriggerSignal.of(PapiObjective.ID, player, Map.of(), 0.0);
        Set<Definition> visited = idx.all().length > 1 ? new LinkedHashSet<>(idx.all().length) : null;
        for (ObjRef ref : idx.all()) {
            Definition def = ref.definition();
            if (visited != null && !visited.add(def)) continue;
            if (!isEnabledIn(snap, def)) continue;
            applySignal(snap, def, player, signal);
        }
    }

    private void onSignal(TriggerSignal signal) {
        Player actor = signal.actor();
        if (modes.closed || actor == null) return;
        Catalog snap = this.catalog;
        ObjectiveDispatchIndex<ObjRef> index = snap.dispatchByTrigger().get(signal.triggerId());
        if (index == null || index.isEmpty()) return;

        String targetObj = signal.variable(TriggerSignal.OBJECTIVE);
        ObjRef[] candidates = index.candidates(signal);
        if (candidates.length == 0) return;

        Set<Definition> visited = candidates.length > 1 ? new LinkedHashSet<>(candidates.length) : null;
        for (int i = 0; i < candidates.length; i++) {
            ObjRef ref = candidates[i];
            if (targetObj != null && !targetObj.equals(ref.objectiveId())) continue;
            Definition def = ref.definition();
            if (visited != null && !visited.add(def)) continue;
            if (!isEnabledIn(snap, def)) continue;
            applySignal(snap, def, actor, signal);
        }
    }

    private void applySignal(Catalog snap, Definition def, Player actor, TriggerSignal signal) {
        Owner owner = modes.owner(actor, def.scope());
        if (owner == null) return;
        long now = modes.clock.millis();

        // Check active quest validity (and auto-start if configured & eligible)
        ActiveQuestState preCheck = storage.getActiveQuest(owner, def.id());
        if (preCheck == null && def.autoStart()) {
            start(actor, def.id());
        }

        boolean expiredNow = false;
        boolean progressed = false;
        boolean stageCompleted = false;
        boolean questCompleted = false;
        int completedStageIdx = -1;
        int newCompletionCount = 0;
        double hudCurrent = 0.0;
        double hudTarget = 0.0;

        synchronized (modes.lock(owner)) {
            ActiveQuestState active = storage.getActiveQuest(owner, def.id());
            if (active == null) return;

            // Validate pool instance isolation
            Pool pool = rotations.poolForQuest(def.id());
            if (pool != null) {
                var sel = rotations.selectionForQuest(owner, def.id(), now, this::isQuestIdEnabled, isPoolEnabled(pool));
                if (sel == null || !sel.poolInstanceId().equals(active.poolInstanceId()) || !sel.quests().contains(def.id())) {
                    expireActiveLocked(owner, def, active);
                    expiredNow = true;
                }
            }

            if (!expiredNow && active.expiresAt() > 0L && active.expiresAt() <= now) {
                expireActiveLocked(owner, def, active);
                expiredNow = true;
            }

            if (!expiredNow && active.stageIndex() >= 0 && active.stageIndex() < def.stages().size()) {
                int stageIdx = active.stageIndex();
                Stage stage = def.stages().get(stageIdx);
                List<Double> nextCriteria = ObjectiveEvaluator.advanceAll(
                        stage.objectives(), active.criteria(), signal, signal, actor,
                        idx -> ObjRef.objectiveId(def.id(), stageIdx, idx));
                if (nextCriteria == null) return;
                progressed = true;
                hudTarget = stage.totalTarget();

                if (QuestStatusEvaluator.stageSatisfied(stage, nextCriteria)) {
                    stageCompleted = true;
                    completedStageIdx = active.stageIndex();
                    int nextStage = active.stageIndex() + 1;
                    if (nextStage >= def.stages().size()) {
                        questCompleted = true;
                        QuestHistoryState prev = storage.getQuestHistory(owner, def.id());
                        newCompletionCount = prev.completionCount() + 1;
                        storage.removeActiveQuest(owner, def.id());
                        timedQuests.remove(new ActiveKey(owner, def.id()));
                        storage.putQuestHistory(owner, def.id(), new QuestHistoryState(
                                newCompletionCount, now, now + def.cooldownMillis(), Status.COMPLETED));
                        hudCurrent = hudTarget;
                    } else {
                        storage.putActiveQuest(owner, def.id(), new ActiveQuestState(
                                active.poolInstanceId(), nextStage, List.of(),
                                active.startedAt(), active.expiresAt(), active.version() + 1));
                        hudCurrent = hudTarget;
                    }
                } else {
                    storage.putActiveQuest(owner, def.id(), active.withCriteria(nextCriteria));
                    hudCurrent = QuestStatusEvaluator.sumCriteria(stage.objectives(), nextCriteria);
                }
            }
        }

        if (expiredNow) {
            runHook(actor, def, owner, def.expiryActions(), null);
            PaperRuntime.callEvent(new QuestExpireEvent(
                    actor.getUniqueId(), def, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));
            refreshMembers(owner, actor.getUniqueId());
            return;
        }
        if (!progressed) return;

        if (stageCompleted) {
            Stage stage = def.stages().get(completedStageIdx);
            deliverStageRewards(actor, def, completedStageIdx, stage, owner, now);
            PaperRuntime.callEvent(new QuestStageCompleteEvent(
                    actor, def, completedStageIdx, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));
        }
        if (questCompleted) {
            deliverQuestRewards(actor, def, owner, newCompletionCount, now);
            modes.awardPoints(owner, actor, def.points());
            PaperRuntime.callEvent(new QuestCompleteEvent(
                    actor, def, owner.type(), owner.scopeKey(), newCompletionCount, def.points(),
                    PaperRuntime.isCurrentThreadAsync()));
            notifyHud(actor, def, hudTarget, hudTarget, true);
            refreshMembers(owner, actor.getUniqueId());
            tryAutoStart(actor);
        } else {
            notifyHud(actor, def, hudCurrent, hudTarget, false);
            refreshMembers(owner, actor.getUniqueId());
            if (stageCompleted) {
                scanStatefulForQuest(actor, def);
            }
        }
    }

    // ---------- Proactive Expiry Sweep & Auto-Start ----------

    /** Periodic maintenance invoked on the global timer (and directly callable in tests). */
    public void tickMaintenance() {
        if (modes.closed) return;
        long now = modes.clock.millis();
        sweepExpired(now);
        List<String> rolledPools = rotations.detectRollovers(now);
        for (String poolId : rolledPools) {
            onPoolRollover(poolId, now);
        }
    }

    private void trackTimedQuest(ActiveKey key, long expiresAt) {
        if (expiresAt > 0L) {
            timedQuests.put(key, expiresAt);
            nextExpiryMillis.accumulateAndGet(expiresAt, Math::min);
        } else {
            timedQuests.remove(key);
        }
    }

    /** Proactively expires all active timed quests whose deadline has passed with zero-allocation fast path. */
    public int sweepExpired(long now) {
        if (timedQuests.isEmpty()) return 0;
        long knownNext = nextExpiryMillis.get();
        if (now < knownNext) return 0;
        nextExpiryMillis.compareAndSet(knownNext, Long.MAX_VALUE);

        int expiredCount = 0;
        long minRemaining = Long.MAX_VALUE;
        Catalog snap = this.catalog;
        for (var entry : timedQuests.entrySet()) {
            long deadline = entry.getValue();
            if (deadline > now) {
                if (deadline < minRemaining) minRemaining = deadline;
                continue;
            }
            ActiveKey key = entry.getKey();
            Owner owner = key.owner();
            Definition def = snap.defsById().get(key.questId());
            if (def == null) {
                timedQuests.remove(key, deadline);
                continue;
            }
            boolean didExpire = false;
            synchronized (modes.lock(owner)) {
                ActiveQuestState active = storage.getActiveQuest(owner, def.id());
                if (active == null) {
                    // A cold read schedules a preload. Keep the deadline until absence is confirmed.
                    if (storage.isOwnerLoaded(owner)) timedQuests.remove(key, deadline);
                    else if (deadline < minRemaining) minRemaining = deadline;
                } else if (active.expiresAt() > 0L && active.expiresAt() <= now) {
                    expireActiveLocked(owner, def, active);
                    didExpire = true;
                } else if (active.expiresAt() > now) {
                    timedQuests.put(key, active.expiresAt());
                    if (active.expiresAt() < minRemaining) minRemaining = active.expiresAt();
                }
            }
            if (didExpire) {
                expiredCount++;
                fireExpirySideEffects(owner, def);
            }
        }
        if (minRemaining < Long.MAX_VALUE) {
            nextExpiryMillis.accumulateAndGet(minRemaining, Math::min);
        }
        return expiredCount;
    }

    private void expireActiveLocked(Owner owner, Definition def, ActiveQuestState active) {
        storage.removeActiveQuest(owner, def.id());
        cancelQuestReactions(owner, def.id());
        QuestHistoryState prev = storage.getQuestHistory(owner, def.id());
        storage.putQuestHistory(owner, def.id(), new QuestHistoryState(
                prev.completionCount(), prev.lastCompletedAt(), prev.cooldownUntil(), Status.EXPIRED));
    }

    private void cancelQuestReactions(Owner owner, String questId) {
        var key = new ActiveKey(owner, questId);
        timedQuests.remove(key);
        ReactionCancellation token = activeCancellations.remove(key);
        if (token != null) token.cancel();
        modes.cancellations.cancel(cancelKey(owner), "qst:" + questId);
    }

    private @Nullable Player resolveOnlinePlayer(UUID playerId) {
        if (Bukkit.getServer() != null) {
            return Bukkit.getPlayer(playerId);
        }
        WeakReference<Player> ref = knownActors.get(playerId);
        Player actor = ref == null ? null : ref.get();
        return actor != null && actor.isOnline() ? actor : null;
    }

    private void fireExpirySideEffects(Owner owner, Definition def) {
        UUID primaryPlayerId = owner.type() == ScopeType.PLAYER && owner.scopeKey() instanceof UUID uuid ? uuid : null;
        PaperRuntime.callEvent(new QuestExpireEvent(
                primaryPlayerId, def, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));

        if (!def.expiryActions().isEmpty()) {
            for (UUID memberId : modes.scopes.onlineMembers(owner.type(), owner.scopeKey())) {
                Player member = resolveOnlinePlayer(memberId);
                if (member != null && member.isOnline()) {
                    modes.runForPlayer(member, () -> runHook(member, def, owner, def.expiryActions(), null));
                }
            }
        }
        refreshMembers(owner, primaryPlayerId);
    }

    /** Proactively starts all eligible {@code auto-start: true} quests for {@code player}. */
    public int tryAutoStart(Player player) {
        if (modes.closed || player == null) return 0;
        Catalog snap = this.catalog;
        int started = 0;
        for (Definition def : snap.autoStartDefs()) {
            if (!isEnabledIn(snap, def)) continue;
            if (start(player, def.id())) started++;
        }
        return started;
    }

    // ---------- Rotation Pools & Reroll ----------

    @Override
    public List<String> poolAssignment(String poolId, UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Pool pool = pool(poolId);
        if (pool == null) return List.of();
        Owner owner = modes.owner(playerId, pool.scope());
        if (owner == null) return List.of();
        return rotations.selectionForPool(owner, poolId, modes.clock.millis(), false,
                this::isQuestIdEnabled, isPoolEnabled(pool)).quests();
    }

    @Override
    public boolean rerollPool(String poolId, @Nullable Object scopeKey) {
        if (modes.closed) return false;
        Pool pool = pool(poolId);
        if (pool == null) return false;
        long now = modes.clock.millis();
        if (scopeKey == null) {
            rotations.bumpGlobalGeneration(poolId);
            var ownersToReroll = new LinkedHashSet<Owner>();
            for (Owner cached : storage.cachedOwners()) {
                if (cached.type() == pool.scope()) ownersToReroll.add(cached);
            }
            if (Bukkit.getServer() != null) {
                for (Player online : Bukkit.getOnlinePlayers()) {
                    Owner o = modes.owner(online, pool.scope());
                    if (o != null) ownersToReroll.add(o);
                }
            }
            for (Owner owner : ownersToReroll) {
                rerollPoolForOwner(pool, owner, now);
            }
            return true;
        }
        Owner owner = new Owner(pool.scope(), scopeKey);
        rerollPoolForOwner(pool, owner, now);
        return true;
    }

    private void rerollPoolForOwner(Pool pool, Owner owner, long now) {
        var nextSel = rotations.selectionForPool(owner, pool.id(), now, true,
                this::isQuestIdEnabled, isPoolEnabled(pool));
        Set<String> newSet = Set.copyOf(nextSel.quests());
        reconcilePooledActiveQuests(pool, owner, nextSel.poolInstanceId(), newSet);
        autoStartOnlineMembers(owner);
    }

    private void onPoolRollover(String poolId, long now) {
        Pool pool = pool(poolId);
        if (pool == null) return;
        for (Owner owner : storage.cachedOwners()) {
            if (owner.type() != pool.scope()) continue;
            var sel = rotations.selectionForPool(owner, poolId, now, false,
                    this::isQuestIdEnabled, isPoolEnabled(pool));
            reconcilePooledActiveQuests(pool, owner, sel.poolInstanceId(), Set.copyOf(sel.quests()));
            autoStartOnlineMembers(owner);
        }
    }

    private void reconcilePooledActiveQuests(Pool pool, Owner owner, String validInstanceId, Set<String> activePoolQuests) {
        Catalog snap = this.catalog;
        var cancelledDefs = new ArrayList<Definition>();
        synchronized (modes.lock(owner)) {
            var activeMap = storage.activeQuestsSnapshot(owner);
            for (var entry : activeMap.entrySet()) {
                String qid = entry.getKey();
                ActiveQuestState state = entry.getValue();
                Pool questPool = rotations.poolForQuest(qid);
                if (questPool == null || !questPool.id().equals(pool.id())) continue;
                if (!validInstanceId.equals(state.poolInstanceId()) || !activePoolQuests.contains(qid)) {
                    storage.removeActiveQuest(owner, qid);
                    cancelQuestReactions(owner, qid);
                    Definition def = snap.defsById().get(qid);
                    if (def != null) cancelledDefs.add(def);
                }
            }
        }
        UUID primaryPlayerId = owner.type() == ScopeType.PLAYER && owner.scopeKey() instanceof UUID uuid ? uuid : null;
        for (Definition def : cancelledDefs) {
            PaperRuntime.callEvent(new QuestExpireEvent(
                    primaryPlayerId, def, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));
        }
        refreshMembers(owner, primaryPlayerId);
    }

    private void autoStartOnlineMembers(Owner owner) {
        for (UUID memberId : modes.scopes.onlineMembers(owner.type(), owner.scopeKey())) {
            Player member = resolveOnlinePlayer(memberId);
            if (member != null && member.isOnline()) {
                modes.runForPlayer(member, () -> {
                    tryAutoStart(member);
                    rebuildPlayerState(member);
                });
            }
        }
    }

    @Override
    public long poolResetInMillis(String poolId, UUID playerId) {
        return rotations.resetInMillis(poolId, modes.clock.millis());
    }

    // ---------- Rewards & Hooks ----------

    private int deliverStageRewards(Player player, Definition def, int stageIndex, Stage stage, Owner owner, long now) {
        if (stage.onComplete().isEmpty()) return 0;
        try {
            String seed = "qst-stage/" + owner.type() + "/" + owner.serializedId()
                    + "/" + def.id() + "/" + stageIndex + "/" + now;
            var prepared = modes.prepareRewards(player, seed, owner, stage.onComplete());
            ReactionCancellation token = activeCancellations.computeIfAbsent(new ActiveKey(owner, def.id()), _ -> {
                var created = new ReactionCancellation();
                modes.cancellations.register(cancelKey(owner), "qst:" + def.id(), created);
                return created;
            });
            String title = stage.title() != null && !stage.title().isBlank()
                    ? stage.title()
                    : (def.title() != null ? def.title() : def.id());
            return modes.deliverPrepared(player, owner, "quest_stage", def.id() + ":" + stageIndex, title, prepared, token);
        } catch (RuntimeException invalid) {
            modes.host.getSLF4JLogger().warn("Invalid stage reward for {} stage {}", def.id(), stageIndex, invalid);
            return 0;
        }
    }

    private int deliverQuestRewards(Player player, Definition def, Owner owner, int completionCount, long now) {
        if (def.rewards().isEmpty()) return 0;
        try {
            String seed = "qst/" + owner.type() + "/" + owner.serializedId()
                    + "/" + def.id() + "/" + completionCount + "/" + now;
            var prepared = modes.prepareRewards(player, seed, owner, def.rewards());
            String title = def.title() != null && !def.title().isBlank() ? def.title() : def.id();
            return modes.deliverPrepared(player, owner, "quest", def.id(), title, prepared, null);
        } catch (RuntimeException invalid) {
            modes.host.getSLF4JLogger().warn("Invalid reward for quest {}", def.id(), invalid);
            return 0;
        }
    }

    private void runHook(Player player, Definition def, Owner owner,
                         com.aether.action.ReactionPlan plan, @Nullable ReactionCancellation token) {
        if (plan == null || plan.isEmpty()) return;
        var base = new ProgressModes.ScopedContext(modes.host, player, def.id(), owner,
                Map.of(ProgressModes.SCOPE_KEY_ATTACHMENT, owner.scopeKey()));
        EvalContext ctx = token != null
                ? modes.actions.enrich(base.withAttachment(ReactionCancellation.KEY, token))
                : modes.actions.enrich(base);
        plan.execute(ctx);
    }

    private void notifyHud(Player player, Definition def, double current, double target, boolean completed) {
        String title = def.title() != null && !def.title().isBlank() ? def.title() : def.id();
        modes.hud.notifyProgress(player, new ProgressFeedbackHud.HudEntry(
                "qst:" + def.id(), "qst", def.id(), title, current, target, completed));
    }

    // ---------- Scope Events ----------

    private void onScopeEvent(ScopeRegistry.ScopeEvent event) {
        if (modes.closed) return;
        if (event.change() == ScopeRegistry.Change.RESET || event.change() == ScopeRegistry.Change.DELETED) {
            resetScope(event.scope(), event.scopeKey(), null);
        } else {
            refreshMembers(new Owner(event.scope(), event.scopeKey()), event.playerId());
        }
    }

    // ---------- Snapshots, Interest Index & Placeholders ----------

    void onPlayerLoaded(Player player) {
        UUID playerId = player.getUniqueId();
        knownActors.put(playerId, new WeakReference<>(player));
        for (ScopeType scope : List.of(ScopeType.PLAYER, ScopeType.ISLAND, ScopeType.TEAM)) {
            Owner owner = modes.owner(playerId, scope);
            if (owner == null) continue;
            storage.activeQuestsSnapshot(owner).forEach((qid, state) -> {
                if (state.expiresAt() > 0L) {
                    trackTimedQuest(new ActiveKey(owner, qid), state.expiresAt());
                }
            });
        }
        sweepExpired(modes.clock.millis());
        tryAutoStart(player);
        scanStateful(player);
        rebuildPlayerState(player);
    }

    void onPlayerQuit(UUID playerId) {
        knownActors.remove(playerId);
        playerInterest.remove(playerId);
        snapshots.remove(playerId);
    }

    private void refreshMembers(Owner owner, @Nullable UUID extraPlayerId) {
        if (extraPlayerId != null) {
            refreshPlayerId(extraPlayerId);
        }
        for (UUID member : modes.scopes.onlineMembers(owner.type(), owner.scopeKey())) {
            refreshPlayerId(member);
        }
    }

    private void refreshPlayerId(UUID playerId) {
        playerInterest.remove(playerId);
        if (Bukkit.getServer() == null) {
            snapshots.put(playerId, buildSnapshot(playerId, null));
            return;
        }
        Player online = Bukkit.getPlayer(playerId);
        if (online != null && online.isOnline()) {
            modes.runForPlayer(online, () -> rebuildPlayerState(online));
        } else {
            snapshots.remove(playerId);
        }
    }

    void rebuildPlayerState(Player player) {
        UUID playerId = player.getUniqueId();
        snapshots.put(playerId, buildSnapshot(playerId, player));
        rebuildInterest(playerId);
    }

    private void rebuildInterest(UUID playerId) {
        Catalog snap = this.catalog;
        BitSet bits = new BitSet();
        long now = modes.clock.millis();
        for (var entry : snap.dispatchByTrigger().entrySet()) {
            for (ObjRef ref : entry.getValue().all()) {
                Definition def = ref.definition();
                if (!isEnabledIn(snap, def)) continue;
                Owner owner = modes.owner(playerId, def.scope());
                if (owner == null) continue;
                ActiveQuestState active = storage.getActiveQuest(owner, def.id());
                if (active != null && active.stageIndex() == ref.stageIndex()
                        && (active.expiresAt() == 0L || active.expiresAt() > now)) {
                    ObjectiveRuntimeBinding.markInterest(bits, modes.bus, entry.getKey());
                    break;
                }
                if (active == null && def.autoStart() && ref.stageIndex() == 0) {
                    ObjectiveRuntimeBinding.markInterest(bits, modes.bus, entry.getKey());
                    break;
                }
            }
        }
        playerInterest.put(playerId, bits);
    }

    private Snapshot buildSnapshot(UUID playerId, @Nullable Player online) {
        Catalog snap = this.catalog;
        long now = modes.clock.millis();
        int activeTotal = 0;
        int completedTotal = 0;
        var ownerCounts = new HashMap<String, int[]>();
        var nodes = new HashMap<String, Snapshot.NodeMetrics>();
        var nodesByOwner = new HashMap<String, Map<String, Snapshot.NodeMetrics>>();

        for (Definition def : snap.defsById().values()) {
            View v = evaluator.buildView(snap, def, playerId, online, now);
            int[] acc = ownerCounts.computeIfAbsent(def.owner(), _ -> new int[2]);
            if (v.status() == Status.ACTIVE && def.countsTowardsLimit()) {
                activeTotal++;
                acc[0]++;
            }
            if (v.completions() > 0) {
                completedTotal++;
                acc[1]++;
            }
            var metrics = new Snapshot.NodeMetrics(def.owner(), v.status(), v.stageIndex(),
                    v.current(), v.target(), v.expiresAt());
            nodes.put(def.id(), metrics);
            ChallengePlaceholderBinder.indexAliased(nodesByOwner, def.owner(), def.id(), metrics);
        }

        var frozenOwners = new HashMap<String, Snapshot.OwnerCounts>(ownerCounts.size());
        ownerCounts.forEach((k, v) -> frozenOwners.put(k, new Snapshot.OwnerCounts(v[0], v[1])));
        int limit = evaluator.resolveEffectiveGlobalLimit(snap, online);
        return new Snapshot(activeTotal, limit, completedTotal, Map.copyOf(frozenOwners),
                Map.copyOf(nodes), ChallengePlaceholderBinder.freezeNested(nodesByOwner));
    }

    private Snapshot snapshotFor(UUID playerId) {
        Snapshot snap = snapshots.get(playerId);
        return snap != null ? snap : buildSnapshot(playerId, null);
    }

    @Override
    public CompiledExpansion.Module bindPlaceholders(String ownerId, PlaceholderModuleBuilder builder) {
        Objects.requireNonNull(builder, "builder");
        String normalizedOwner = ownerId == null ? "" : ownerId.trim().toLowerCase(Locale.ROOT);
        boolean includeGlobal = normalizedOwner.isEmpty() || "*".equals(normalizedOwner);
        QuestPlaceholderBinder.populate(normalizedOwner, includeGlobal, builder, "",
                defaultLimit, this::snapshotFor, rotations, modes.clock);
        return builder.register();
    }

    public CompiledExpansion.Module bindPlaceholders(CompiledExpansion expansion, String ownerPlugin,
                                                     String prefix, boolean includeGlobal) {
        String normalizedOwner = ownerPlugin.toLowerCase(Locale.ROOT);
        var builder = expansion.module("", normalizedOwner);
        QuestPlaceholderBinder.populate(normalizedOwner, includeGlobal, builder, prefix,
                defaultLimit, this::snapshotFor, rotations, modes.clock);
        return builder.register();
    }

    // ---------- Static Utilities ----------

    private static UUID cancelKey(Owner owner) {
        if (owner.scopeKey() instanceof UUID uuid) return uuid;
        return UUID.nameUUIDFromBytes((owner.type().name() + ":" + owner.serializedId()).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public synchronized void close() {
        runtimeBinding.close();
        for (AutoCloseable handle : engineHandles) {
            try {
                handle.close();
            } catch (Exception error) {
                modes.host.getSLF4JLogger().warn("Failed to close QuestEngine handle", error);
            }
        }
        engineHandles.clear();
        packs.clear();
        packHandles.clear();
        timedQuests.clear();
        nextExpiryMillis.set(Long.MAX_VALUE);
        activeCancellations.values().forEach(ReactionCancellation::cancel);
        activeCancellations.clear();
        knownActors.clear();
        playerInterest.clear();
        snapshots.clear();
        enabledOverrides.clear();
        catalog = Catalog.EMPTY;
    }
}
