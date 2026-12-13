package com.aether.quests.engine;

import com.aether.action.ActionResult;
import com.aether.action.EvalContext;
import com.aether.action.ReactionCancellation;
import com.aether.advancement.config.ValidationDiagnostic;
import com.aether.advancement.objective.ObjectiveSpec;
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
import com.aether.runtime.PaperRuntime;
import com.aether.text.placeholder.registry.CachePolicy;
import com.aether.text.placeholder.registry.CompiledExpansion;
import com.aether.text.placeholder.registry.PlaceholderModuleBuilder;
import com.aether.trigger.bus.PlayerInterestIndex;
import com.aether.trigger.bus.TriggerBus;
import com.aether.trigger.bus.TriggerSignal;
import com.aether.trigger.scope.ScopeRegistry;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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

public final class QuestEngine implements QuestService, AutoCloseable {
    private record Source(Plugin owner, String id) {}
    private record ObjRef(Definition definition, int stageIndex, int objectiveIndex) {}
    private record ActiveKey(Owner owner, String questId) {}

    private record Catalog(
            Map<String, Category> categoriesById,
            Map<String, Definition> defsById,
            Map<String, Pool> poolsById,
            List<Definition> autoStartDefs,
            Map<String, ObjectiveDispatchIndex<ObjRef>> dispatchByTrigger
    ) {
        static final Catalog EMPTY = new Catalog(Map.of(), Map.of(), Map.of(), List.of(), Map.of());
    }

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
    private final int defaultLimit;
    private final Object acceptLock = new Object();

    private final Map<Source, Pack> packs = new LinkedHashMap<>();
    private final Map<Source, AutoCloseable> packHandles = new HashMap<>();
    private final Map<String, TriggerBus.Subscription> subscriptions = new HashMap<>();
    private final List<AutoCloseable> engineHandles = new ArrayList<>();
    private final ConcurrentHashMap<String, Boolean> enabledOverrides = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ActiveKey, Long> timedQuests = new ConcurrentHashMap<>();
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
        registerActionWords();
        engineHandles.add(modes.scopes.listen(modes.host, this::onScopeEvent));
    }

    private void registerActionWords() {
        var registry = modes.actions.registry();
        engineHandles.add(registry.registerCondition("quest_active", (ctx, raw) ->
                ctx.player() != null && isActive(ctx.player().getUniqueId(), raw.trim())));
        engineHandles.add(registry.registerCondition("quest_done", (ctx, raw) ->
                ctx.player() != null && isCompleted(ctx.player().getUniqueId(), raw.trim())));
        engineHandles.add(registry.registerPrefixCompiler("start_quest", raw -> ctx -> {
            if (ctx.player() == null) return ActionResult.fail("PLAYER_REQUIRED", null);
            String id = ctx.expand(raw).trim();
            return start(ctx.player(), id)
                    ? ActionResult.CONTINUE
                    : ActionResult.fail("QUEST_CANNOT_START", null);
        }));
        engineHandles.add(registry.registerPrefixCompiler("cancel_quest", raw -> ctx -> {
            if (ctx.player() == null) return ActionResult.fail("PLAYER_REQUIRED", null);
            String id = ctx.expand(raw).trim();
            return cancel(ctx.player(), id)
                    ? ActionResult.CONTINUE
                    : ActionResult.fail("QUEST_CANNOT_CANCEL", null);
        }));
    }

    @Override
    public ValidationReport validatePack(Pack pack, Set<String> knownCategories, Set<String> knownQuests) {
        Objects.requireNonNull(pack, "pack");
        Set<String> extCats = knownCategories == null ? Set.of() : knownCategories;
        Set<String> extQuests = knownQuests == null ? Set.of() : knownQuests;
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        var catIds = new HashSet<String>(extCats);
        var questIds = new HashSet<String>(extQuests);
        var seenCats = new HashSet<String>();
        var seenQuests = new HashSet<String>();
        var seenPools = new HashSet<String>();
        var poolQuestOwners = new HashMap<String, String>();

        for (Category cat : pack.categories()) {
            if (!seenCats.add(cat.id())) {
                errors.add(ValidationDiagnostic.error("quests", "category:" + cat.id(),
                        "Duplicate quest category ID: " + cat.id()));
            }
            catIds.add(cat.id());
        }
        for (Definition def : pack.quests()) {
            String path = "quest:" + def.id();
            if (!seenQuests.add(def.id())) {
                errors.add(ValidationDiagnostic.error("quests", path, "Duplicate quest ID: " + def.id()));
            }
            questIds.add(def.id());
            if (!def.category().isEmpty() && !catIds.contains(def.category())) {
                errors.add(ValidationDiagnostic.error("quests", path,
                        "Unknown quest category reference: " + def.category()));
            }
            validateStages(path, def, errors);
        }
        for (Pool pool : pack.pools()) {
            String path = "pool:" + pool.id();
            if (!seenPools.add(pool.id())) {
                errors.add(ValidationDiagnostic.error("quests", path, "Duplicate quest pool ID: " + pool.id()));
            }
            try {
                RotationWindow.parse(pool.schedule(), modes.config.zoneId())
                        .nextResetAfter(modes.clock.millis());
            } catch (RuntimeException invalid) {
                errors.add(ValidationDiagnostic.error("quests", path,
                        "Invalid pool schedule '" + pool.schedule() + "': " + invalid.getMessage()));
            }
            if (pool.drawCount() > pool.entries().size()) {
                warnings.add("Pool '" + pool.id() + "' drawCount (" + pool.drawCount()
                        + ") exceeds entry count (" + pool.entries().size() + "); draws will be capped.");
            }
            for (PoolEntry entry : pool.entries()) {
                if (!questIds.contains(entry.questId())) {
                    errors.add(ValidationDiagnostic.error("quests", path,
                            "Unknown quest referenced in pool: " + entry.questId()));
                }
                String prevPool = poolQuestOwners.putIfAbsent(entry.questId(), pool.id());
                if (prevPool != null && !prevPool.equals(pool.id())) {
                    errors.add(ValidationDiagnostic.error("quests", path,
                            "Quest '" + entry.questId() + "' belongs to multiple pools: " + prevPool + " and " + pool.id()));
                }
            }
        }
        return new ValidationReport(errors, warnings);
    }

    private void validateStages(String path, Definition def, List<ValidationDiagnostic> errors) {
        for (int s = 0; s < def.stages().size(); s++) {
            Stage stage = def.stages().get(s);
            for (int o = 0; o < stage.objectives().size(); o++) {
                ObjectiveSpec obj = stage.objectives().get(o);
                String trigger = obj.triggerId();
                String objPath = path + ".stages[" + s + "].objectives[" + o + "]";
                if (trigger.startsWith("interactive:")) {
                    errors.add(ValidationDiagnostic.error("quests", objPath,
                            "Unsupported interactive trigger on quest: " + trigger));
                } else if (!modes.bus.isRegistered(trigger)) {
                    errors.add(ValidationDiagnostic.error("quests", objPath,
                            "Unknown trigger channel: " + trigger));
                }
            }
        }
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
        Catalog compiled = compileAll(candidate.values());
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
        Catalog compiled = compileAll(candidate.values());
        installCatalog(compiled);
        packs.clear();
        packs.putAll(candidate);
        packHandles.keySet().retainAll(packs.keySet());
    }

    private Catalog compileAll(Collection<Pack> allPacks) {
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        var categories = new LinkedHashMap<String, Category>();
        var defs = new LinkedHashMap<String, Definition>();
        var pools = new LinkedHashMap<String, Pool>();
        var poolQuestOwners = new HashMap<String, String>();

        for (Pack pack : allPacks) {
            for (Category cat : pack.categories()) {
                if (categories.putIfAbsent(cat.id(), cat) != null) {
                    errors.add(ValidationDiagnostic.error("quests", "category:" + cat.id(),
                            "Duplicate quest category ID: " + cat.id()));
                }
            }
            for (Definition def : pack.quests()) {
                if (defs.putIfAbsent(def.id(), def) != null) {
                    errors.add(ValidationDiagnostic.error("quests", "quest:" + def.id(),
                            "Duplicate quest ID: " + def.id()));
                }
            }
            for (Pool pool : pack.pools()) {
                if (pools.putIfAbsent(pool.id(), pool) != null) {
                    errors.add(ValidationDiagnostic.error("quests", "pool:" + pool.id(),
                            "Duplicate quest pool ID: " + pool.id()));
                }
            }
        }

        var refsByTrigger = new HashMap<String, List<ObjRef>>();
        var autoStarts = new ArrayList<Definition>();
        for (Definition def : defs.values()) {
            String path = "quest:" + def.id();
            if (!def.category().isEmpty() && !categories.containsKey(def.category())) {
                errors.add(ValidationDiagnostic.error("quests", path,
                        "Unknown quest category reference: " + def.category()));
            }
            validateStages(path, def, errors);
            if (def.autoStart()) autoStarts.add(def);
            for (int s = 0; s < def.stages().size(); s++) {
                Stage stage = def.stages().get(s);
                for (int o = 0; o < stage.objectives().size(); o++) {
                    String trigger = stage.objectives().get(o).triggerId();
                    if (!trigger.startsWith("interactive:")) {
                        refsByTrigger.computeIfAbsent(trigger, _ -> new ArrayList<>())
                                .add(new ObjRef(def, s, o));
                    }
                }
            }
        }

        for (Pool pool : pools.values()) {
            String path = "pool:" + pool.id();
            try {
                RotationWindow.parse(pool.schedule(), modes.config.zoneId())
                        .nextResetAfter(modes.clock.millis());
            } catch (RuntimeException invalid) {
                errors.add(ValidationDiagnostic.error("quests", path,
                        "Invalid pool schedule '" + pool.schedule() + "': " + invalid.getMessage()));
            }
            if (pool.drawCount() > pool.entries().size()) {
                warnings.add("Pool '" + pool.id() + "' drawCount (" + pool.drawCount()
                        + ") exceeds entry count (" + pool.entries().size() + "); draws will be capped.");
            }
            for (PoolEntry entry : pool.entries()) {
                if (!defs.containsKey(entry.questId())) {
                    errors.add(ValidationDiagnostic.error("quests", path,
                            "Unknown quest referenced in pool: " + entry.questId()));
                }
                String prevPool = poolQuestOwners.putIfAbsent(entry.questId(), pool.id());
                if (prevPool != null && !prevPool.equals(pool.id())) {
                    errors.add(ValidationDiagnostic.error("quests", path,
                            "Quest '" + entry.questId() + "' belongs to multiple pools: " + prevPool + " and " + pool.id()));
                }
            }
        }

        var report = new ValidationReport(errors, warnings);
        if (!report.ok()) {
            throw new IllegalArgumentException("Quest pack validation failed:\n" + report.formatSummary());
        }
        report.warnings().forEach(w -> modes.host.getSLF4JLogger().warn("{}", w));

        var dispatch = new HashMap<String, ObjectiveDispatchIndex<ObjRef>>(refsByTrigger.size());
        refsByTrigger.forEach((trigger, refs) -> dispatch.put(trigger, ObjectiveDispatchIndex.build(
                ObjRef.class, refs,
                ref -> ref.definition().stages().get(ref.stageIndex()).objectives().get(ref.objectiveIndex()))));

        return new Catalog(
                Map.copyOf(categories),
                Map.copyOf(defs),
                Map.copyOf(pools),
                List.copyOf(autoStarts),
                Map.copyOf(dispatch)
        );
    }

    private void installCatalog(Catalog next) {
        rotations.configure(next.poolsById().values());
        var added = new HashMap<String, TriggerBus.Subscription>();
        try {
            for (String trigger : next.dispatchByTrigger().keySet()) {
                if (!subscriptions.containsKey(trigger)) {
                    added.put(trigger, modes.bus.subscribe(modes.host, trigger, EventPriority.MONITOR, true,
                            null, interestIndex, this::onSignal));
                }
            }
        } catch (RuntimeException error) {
            added.values().forEach(TriggerBus.Subscription::close);
            throw error;
        }
        this.catalog = next;
        subscriptions.putAll(added);
        subscriptions.entrySet().removeIf(entry -> {
            if (next.dispatchByTrigger().containsKey(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        playerInterest.clear();
        if (Bukkit.getServer() != null) {
            for (Player online : Bukkit.getOnlinePlayers()) {
                modes.runForPlayer(online, () -> {
                    tryAutoStart(online);
                    rebuildPlayerState(online);
                });
            }
        }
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
        return buildView(snap, def, playerId, online, modes.clock.millis());
    }

    @Override
    public List<View> views(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Catalog snap = this.catalog;
        Player online = resolveOnlinePlayer(playerId);
        long now = modes.clock.millis();
        var list = new ArrayList<View>(snap.defsById().size());
        for (Definition def : definitions()) {
            list.add(buildView(snap, def, playerId, online, now));
        }
        return List.copyOf(list);
    }

    @Override
    public int activeCount(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        return countActiveLimited(catalog, playerId, null, modes.clock.millis());
    }

    @Override
    public int questLimit(UUID playerId, @Nullable String categoryId) {
        Objects.requireNonNull(playerId, "playerId");
        Player online = resolveOnlinePlayer(playerId);
        return resolveQuestLimit(catalog, online, categoryId);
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
                Status status = evaluateStatus(snap, def, owner, active, history, player, now, poolInstanceId);
                if (status != Status.AVAILABLE) {
                    if (status == Status.LOCKED) {
                        runHook(player, def, owner, def.onDeny(), null);
                    }
                    return false;
                }
                if (def.countsTowardsLimit() && !hasLimitCapacity(snap, player, def, now)) {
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
                if (effectiveExpires > 0L) {
                    timedQuests.put(activeKey, effectiveExpires);
                } else {
                    timedQuests.remove(activeKey);
                }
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
        return true;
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
            if (stageSatisfied(stage, criteria)) {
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

    // ---------- Signal Dispatch ----------

    private void onSignal(TriggerSignal signal) {
        Player actor = signal.actor();
        if (modes.closed || actor == null) return;
        Catalog snap = this.catalog;
        ObjectiveDispatchIndex<ObjRef> index = snap.dispatchByTrigger().get(signal.triggerId());
        if (index == null || index.isEmpty()) return;

        ObjRef[] candidates = index.candidates(signal);
        if (candidates.length == 0) return;

        Set<Definition> visited = candidates.length > 1 ? new LinkedHashSet<>(candidates.length) : null;
        for (int i = 0; i < candidates.length; i++) {
            Definition def = candidates[i].definition();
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
                Stage stage = def.stages().get(active.stageIndex());
                List<Double> nextCriteria = ProgressModes.advance(stage.objectives(), active.criteria(), signal, signal, actor);
                if (nextCriteria == null) return;
                progressed = true;
                hudTarget = stage.totalTarget();

                if (stageSatisfied(stage, nextCriteria)) {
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
                    hudCurrent = sumCriteria(stage.objectives(), nextCriteria);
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

    /** Proactively expires all active timed quests whose deadline has passed. */
    public int sweepExpired(long now) {
        if (timedQuests.isEmpty()) return 0;
        int expiredCount = 0;
        Catalog snap = this.catalog;
        for (var entry : timedQuests.entrySet()) {
            if (entry.getValue() > now) continue;
            ActiveKey key = entry.getKey();
            Owner owner = key.owner();
            Definition def = snap.defsById().get(key.questId());
            if (def == null) {
                timedQuests.remove(key, entry.getValue());
                continue;
            }
            boolean didExpire = false;
            synchronized (modes.lock(owner)) {
                ActiveQuestState active = storage.getActiveQuest(owner, def.id());
                if (active == null) {
                    // A cold read schedules a preload. Keep the deadline until absence is confirmed.
                    if (storage.isOwnerLoaded(owner)) timedQuests.remove(key, entry.getValue());
                } else if (active.expiresAt() > 0L && active.expiresAt() <= now) {
                    expireActiveLocked(owner, def, active);
                    didExpire = true;
                }
            }
            if (didExpire) {
                expiredCount++;
                fireExpirySideEffects(owner, def);
            }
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

    private void deliverStageRewards(Player player, Definition def, int stageIndex, Stage stage, Owner owner, long now) {
        if (stage.onComplete().isEmpty()) return;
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
            modes.deliverPrepared(player, owner, "quest_stage", def.id() + ":" + stageIndex, title, prepared, token);
        } catch (RuntimeException invalid) {
            modes.host.getSLF4JLogger().warn("Invalid stage reward for {} stage {}", def.id(), stageIndex, invalid);
        }
    }

    private void deliverQuestRewards(Player player, Definition def, Owner owner, int completionCount, long now) {
        if (def.rewards().isEmpty()) return;
        try {
            String seed = "qst/" + owner.type() + "/" + owner.serializedId()
                    + "/" + def.id() + "/" + completionCount + "/" + now;
            var prepared = modes.prepareRewards(player, seed, owner, def.rewards());
            String title = def.title() != null && !def.title().isBlank() ? def.title() : def.id();
            modes.deliverPrepared(player, owner, "quest", def.id(), title, prepared, null);
        } catch (RuntimeException invalid) {
            modes.host.getSLF4JLogger().warn("Invalid reward for quest {}", def.id(), invalid);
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

    // ---------- Scope Events, Status & Limits ----------

    private void onScopeEvent(ScopeRegistry.ScopeEvent event) {
        if (modes.closed) return;
        if (event.change() == ScopeRegistry.Change.RESET || event.change() == ScopeRegistry.Change.DELETED) {
            resetScope(event.scope(), event.scopeKey(), null);
        } else {
            refreshMembers(new Owner(event.scope(), event.scopeKey()), event.playerId());
        }
    }

    private View buildView(Catalog snap, Definition def, UUID playerId, @Nullable Player online, long now) {
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) {
            return new View(def, Status.LOCKED, -1, 0, 0L, 0L, 0L, 0.0, def.stages().getFirst().totalTarget(), List.of());
        }
        String validInstanceId = "";
        boolean allowedByPool = true;
        Pool pool = rotations.poolForQuest(def.id());
        if (pool != null) {
            var sel = rotations.selectionForQuest(owner, def.id(), now, this::isQuestIdEnabled, isPoolEnabled(pool));
            if (sel == null || !sel.quests().contains(def.id())) {
                allowedByPool = false;
            } else {
                validInstanceId = sel.poolInstanceId();
            }
        }
        ActiveQuestState active = storage.getActiveQuest(owner, def.id());
        QuestHistoryState history = storage.getQuestHistory(owner, def.id());
        Status status = allowedByPool
                ? evaluateStatus(snap, def, owner, active, history, online, now, validInstanceId)
                : Status.LOCKED;

        if (status == Status.ACTIVE && active != null && active.stageIndex() >= 0 && active.stageIndex() < def.stages().size()) {
            Stage stage = def.stages().get(active.stageIndex());
            return new View(def, Status.ACTIVE, active.stageIndex(), history.completionCount(),
                    active.startedAt(), active.expiresAt(), history.cooldownUntil(),
                    sumCriteria(stage.objectives(), active.criteria()), stage.totalTarget(), active.criteria());
        }
        double target = def.stages().getFirst().totalTarget();
        double current = status == Status.COMPLETED ? target : 0.0;
        return new View(def, status, -1, history.completionCount(), 0L, 0L,
                history.cooldownUntil(), current, target, List.of());
    }

    private Status evaluateStatus(Catalog snap, Definition def, Owner owner,
                                  @Nullable ActiveQuestState active, QuestHistoryState history,
                                  @Nullable Player player, long now, String expectedPoolInstanceId) {
        if (active != null && (expectedPoolInstanceId.isEmpty() || expectedPoolInstanceId.equals(active.poolInstanceId()))) {
            if (active.expiresAt() > 0L && active.expiresAt() <= now) {
                return Status.EXPIRED;
            }
            return Status.ACTIVE;
        }
        if (!def.repeatable()) {
            if (history.completionCount() > 0 || history.lastStatus() == Status.COMPLETED) return Status.COMPLETED;
            if (history.lastStatus() == Status.EXPIRED) return Status.EXPIRED;
            if (history.lastStatus() == Status.FAILED) return Status.FAILED;
        }
        if (history.cooldownUntil() > now) {
            return Status.COOLDOWN;
        }
        if (!isEnabledIn(snap, def)) {
            return Status.LOCKED;
        }
        if (def.timeWindow() != null && !def.timeWindow().isOpen(Instant.ofEpochMilli(now))) {
            return Status.LOCKED;
        }
        if (!def.category().isEmpty()) {
            Category cat = snap.categoriesById().get(def.category());
            if (cat == null || !isCategoryEnabled(cat)) return Status.LOCKED;
            if (cat.permission() != null && (player == null || !player.hasPermission(cat.permission()))) return Status.LOCKED;
            if (cat.requirements() != com.aether.action.ConditionExpr.ALWAYS_TRUE
                    && (player == null || !cat.requirements().test(modes.context(player, cat.id(), owner)))) {
                return Status.LOCKED;
            }
        }
        if (def.requirements() != com.aether.action.ConditionExpr.ALWAYS_TRUE) {
            if (player == null || !def.requirements().test(modes.context(player, def.id(), owner))) return Status.LOCKED;
        }
        return Status.AVAILABLE;
    }

    private boolean hasLimitCapacity(Catalog snap, Player player, Definition def, long now) {
        UUID playerId = player.getUniqueId();
        int globalLimit = resolveEffectiveGlobalLimit(snap, player);
        int activeTotal = countActiveLimited(snap, playerId, null, now);
        if (activeTotal >= globalLimit) return false;
        if (!def.category().isEmpty()) {
            Category cat = snap.categoriesById().get(def.category());
            if (cat != null && (cat.questLimit() > 0 || !cat.permissionLimits().isEmpty())) {
                int catLimit = resolveCategoryLimit(cat, player);
                if (catLimit > 0 && countActiveLimited(snap, playerId, cat.id(), now) >= catLimit) {
                    return false;
                }
            }
        }
        return true;
    }

    private int resolveQuestLimit(Catalog snap, @Nullable Player player, @Nullable String categoryId) {
        if (categoryId != null && !categoryId.isBlank()) {
            Category cat = snap.categoriesById().get(categoryId);
            if (cat != null) {
                int catLimit = resolveCategoryLimit(cat, player);
                return catLimit > 0 ? catLimit : resolveEffectiveGlobalLimit(snap, player);
            }
        }
        return resolveEffectiveGlobalLimit(snap, player);
    }

    private int resolveEffectiveGlobalLimit(Catalog snap, @Nullable Player player) {
        int limit = defaultLimit;
        if (player != null) {
            for (Category cat : snap.categoriesById().values()) {
                int permLimit = highestPermissionLimit(cat, player);
                if (permLimit > limit) limit = permLimit;
            }
        }
        return limit;
    }

    private int resolveCategoryLimit(Category cat, @Nullable Player player) {
        int base = cat.questLimit();
        int permLimit = player == null ? 0 : highestPermissionLimit(cat, player);
        if (permLimit > 0) return Math.max(base, permLimit);
        return base;
    }

    private static int highestPermissionLimit(Category cat, Player player) {
        int best = 0;
        for (var entry : cat.permissionLimits().entrySet()) {
            if (player.hasPermission(entry.getKey()) && entry.getValue() > best) {
                best = entry.getValue();
            }
        }
        return best;
    }

    private int countActiveLimited(Catalog snap, UUID playerId, @Nullable String categoryFilter, long now) {
        int count = 0;
        for (Definition def : snap.defsById().values()) {
            if (!def.countsTowardsLimit()) continue;
            if (categoryFilter != null && !categoryFilter.equals(def.category())) continue;
            Owner owner = modes.owner(playerId, def.scope());
            if (owner == null) continue;
            ActiveQuestState active = storage.getActiveQuest(owner, def.id());
            if (active != null && (active.expiresAt() == 0L || active.expiresAt() > now)) {
                count++;
            }
        }
        return count;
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
                    timedQuests.put(new ActiveKey(owner, qid), state.expiresAt());
                }
            });
        }
        sweepExpired(modes.clock.millis());
        tryAutoStart(player);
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
            int slot = modes.bus.slotOf(entry.getKey());
            for (ObjRef ref : entry.getValue().all()) {
                Definition def = ref.definition();
                if (!isEnabledIn(snap, def)) continue;
                Owner owner = modes.owner(playerId, def.scope());
                if (owner == null) continue;
                ActiveQuestState active = storage.getActiveQuest(owner, def.id());
                if (active != null && active.stageIndex() == ref.stageIndex()
                        && (active.expiresAt() == 0L || active.expiresAt() > now)) {
                    bits.set(slot);
                    break;
                }
                if (active == null && def.autoStart() && ref.stageIndex() == 0) {
                    bits.set(slot);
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
            View v = buildView(snap, def, playerId, online, now);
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
            indexAliased(nodesByOwner, def.owner(), def.id(), metrics);
        }

        var frozenOwners = new HashMap<String, Snapshot.OwnerCounts>(ownerCounts.size());
        ownerCounts.forEach((k, v) -> frozenOwners.put(k, new Snapshot.OwnerCounts(v[0], v[1])));
        int limit = resolveEffectiveGlobalLimit(snap, online);
        return new Snapshot(activeTotal, limit, completedTotal, Map.copyOf(frozenOwners),
                Map.copyOf(nodes), freezeNested(nodesByOwner));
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
        populatePlaceholders(normalizedOwner, includeGlobal, builder, "");
        return builder.register();
    }

    public CompiledExpansion.Module bindPlaceholders(CompiledExpansion expansion, String ownerPlugin,
                                                     String prefix, boolean includeGlobal) {
        String normalizedOwner = ownerPlugin.toLowerCase(Locale.ROOT);
        var builder = expansion.module("", normalizedOwner);
        populatePlaceholders(normalizedOwner, includeGlobal, builder, prefix);
        return builder.register();
    }

    private void populatePlaceholders(String ownerId, boolean includeGlobal,
                                      PlaceholderModuleBuilder builder, String prefix) {
        builder.player(prefix + "active_count", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return "0";
            Snapshot snap = snapshotFor(ctx.player().getUniqueId());
            if (includeGlobal) return Integer.toString(snap.activeCount);
            var counts = snap.byOwner.get(ownerId);
            return counts == null ? "0" : Integer.toString(counts.active());
        });
        builder.player(prefix + "limit", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return Integer.toString(defaultLimit);
            return Integer.toString(snapshotFor(ctx.player().getUniqueId()).limit);
        });
        builder.player(prefix + "completed", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return "0";
            Snapshot snap = snapshotFor(ctx.player().getUniqueId());
            if (includeGlobal) return Integer.toString(snap.completedCount);
            var counts = snap.byOwner.get(ownerId);
            return counts == null ? "0" : Integer.toString(counts.completed());
        });
        for (String metric : List.of("status", "stage", "cur", "target", "pct", "bar", "remaining_time")) {
            builder.pattern(prefix + "node_{id}_" + metric, CachePolicy.none(), (ctx, args) -> {
                if (ctx.player() == null) return "status".equals(metric) ? Status.LOCKED.name() : "0";
                Snapshot snap = snapshotFor(ctx.player().getUniqueId());
                String qid = args.stringAt(0);
                Snapshot.NodeMetrics nm = includeGlobal
                        ? snap.nodes.get(qid)
                        : lookupNested(snap.nodesByOwner, ownerId, qid);
                if (nm == null) return "status".equals(metric) ? Status.LOCKED.name() : "0";
                return switch (metric) {
                    case "status" -> nm.status().name();
                    case "stage" -> Integer.toString(nm.stageIndex() >= 0 ? nm.stageIndex() + 1 : 0);
                    case "cur" -> ProgressFormatting.number(nm.current());
                    case "target" -> ProgressFormatting.number(nm.target());
                    case "pct" -> ProgressFormatting.percent(nm.current(), nm.target());
                    case "bar" -> ProgressFormatting.bar(nm.current(), nm.target());
                    case "remaining_time" -> nm.expiresAt() <= 0L
                            ? ""
                            : ProgressFormatting.durationShort(Math.max(0L, nm.expiresAt() - modes.clock.millis()));
                    default -> "0";
                };
            });
        }
        builder.pattern(prefix + "pool_{pool}_reset_in", CachePolicy.none(), (ctx, args) -> {
            long ms = rotations.resetInMillis(args.stringAt(0), modes.clock.millis());
            return ProgressFormatting.durationShort(ms);
        });
    }

    // ---------- Static Utilities ----------

    private static boolean stageSatisfied(Stage stage, List<Double> criteria) {
        int needed = switch (stage.mode()) {
            case ALL -> stage.objectives().size();
            case ANY -> 1;
            case MIN -> stage.minObjectives();
        };
        return ProgressModes.satisfied(stage.objectives(), criteria) >= needed;
    }

    private static double sumCriteria(List<ObjectiveSpec> objectives, List<Double> criteria) {
        double sum = 0.0;
        for (int i = 0; i < objectives.size(); i++) {
            double v = i < criteria.size() ? criteria.get(i) : 0.0;
            sum += Math.min(v, objectives.get(i).target());
        }
        return sum;
    }

    private static UUID cancelKey(Owner owner) {
        if (owner.scopeKey() instanceof UUID uuid) return uuid;
        return UUID.nameUUIDFromBytes((owner.type().name() + ":" + owner.serializedId()).getBytes(StandardCharsets.UTF_8));
    }

    private static <V> void indexAliased(Map<String, Map<String, V>> grouped, String owner, String fullId, V val) {
        var map = grouped.computeIfAbsent(owner, _ -> new HashMap<>());
        map.put(fullId, val);
        int colon = fullId.indexOf(':');
        if (colon > 0 && fullId.regionMatches(0, owner, 0, colon) && owner.length() == colon) {
            map.putIfAbsent(fullId.substring(colon + 1), val);
        }
    }

    private static <V> Map<String, Map<String, V>> freezeNested(Map<String, Map<String, V>> source) {
        var out = new HashMap<String, Map<String, V>>(source.size());
        source.forEach((k, v) -> out.put(k, Map.copyOf(v)));
        return Map.copyOf(out);
    }

    private static <V> @Nullable V lookupNested(Map<String, Map<String, V>> grouped, String owner, String key) {
        var map = grouped.get(owner);
        return map == null ? null : map.get(key);
    }

    @Override
    public synchronized void close() {
        subscriptions.values().forEach(TriggerBus.Subscription::close);
        subscriptions.clear();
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
        activeCancellations.values().forEach(ReactionCancellation::cancel);
        activeCancellations.clear();
        knownActors.clear();
        playerInterest.clear();
        snapshots.clear();
        enabledOverrides.clear();
        catalog = Catalog.EMPTY;
    }
}
