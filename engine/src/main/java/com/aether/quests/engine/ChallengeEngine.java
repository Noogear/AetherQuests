package com.aether.quests.engine;

import com.aether.action.ActionResult;
import com.aether.action.EvalContext;
import com.aether.advancement.config.ValidationDiagnostic;
import com.aether.advancement.delivery.RewardDisplay;
import com.aether.advancement.model.MemberLeavePolicy;
import com.aether.advancement.model.TeamDisbandPolicy;
import com.aether.advancement.objective.InteractiveTriggerChannel;
import com.aether.advancement.objective.ObjectiveMatcher;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.item.ItemMatcher;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.ValidationReport;
import com.aether.quests.api.event.ChallengeCompleteEvent;
import com.aether.quests.api.event.ChallengeTierUnlockEvent;
import com.aether.quests.engine.ProgressStorage.ChallengeState;
import com.aether.quests.engine.ProgressStorage.Owner;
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
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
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

public final class ChallengeEngine implements ChallengeService, AutoCloseable {
    private record Source(Plugin owner, String id) {}
    private record ObjRef(Definition definition, int index) {}

    private record Catalog(
            List<Tier> orderedTiers,
            Map<String, Tier> tiersById,
            Map<String, Definition> defsById,
            Map<String, List<Definition>> defsByTier,
            Map<String, ObjectiveDispatchIndex<ObjRef>> dispatchByTrigger,
            Map<ObjectiveSpec, NearbyBlockScanner> scanners
    ) {
        static final Catalog EMPTY = new Catalog(List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    }

    /** Immutable per-player snapshot for lock-free, SQL-free PlaceholderAPI queries from any thread. */
    static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(0, 0, Map.of(), Map.of(), Map.of(), Map.of(), Map.of());

        record OwnerCounts(int completed, int total) {}
        record TierMetrics(int completed, int total, boolean unlocked, int waiverLeft) {}
        record NodeMetrics(String owner, int completions, int maxTimes, long cooldownUntil, boolean canSubmit) {}

        final int completed;
        final int total;
        final Map<String, OwnerCounts> byOwner;
        final Map<String, TierMetrics> tiers;
        final Map<String, Map<String, TierMetrics>> tiersByOwner;
        final Map<String, NodeMetrics> nodes;
        final Map<String, Map<String, NodeMetrics>> nodesByOwner;

        Snapshot(int completed, int total, Map<String, OwnerCounts> byOwner,
                 Map<String, TierMetrics> tiers, Map<String, Map<String, TierMetrics>> tiersByOwner,
                 Map<String, NodeMetrics> nodes, Map<String, Map<String, NodeMetrics>> nodesByOwner) {
            this.completed = completed;
            this.total = total;
            this.byOwner = byOwner;
            this.tiers = tiers;
            this.tiersByOwner = tiersByOwner;
            this.nodes = nodes;
            this.nodesByOwner = nodesByOwner;
        }
    }

    private final ProgressModes modes;
    private final ProgressStorage storage;
    private final Map<Source, Pack> packs = new LinkedHashMap<>();
    private final Map<Source, AutoCloseable> packHandles = new HashMap<>();
    private final Map<String, TriggerBus.Subscription> subscriptions = new HashMap<>();
    private final List<AutoCloseable> engineHandles = new ArrayList<>();
    private final ConcurrentHashMap<String, Boolean> enabledOverrides = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, BitSet> playerInterest = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Snapshot> snapshots = new ConcurrentHashMap<>();
    private final PlayerInterestIndex interestIndex = (playerId, slot) -> {
        BitSet bits = playerInterest.get(playerId);
        return bits == null || bits.get(slot);
    };

    private volatile Catalog catalog = Catalog.EMPTY;

    ChallengeEngine(ProgressModes modes, ProgressStorage storage) {
        this.modes = Objects.requireNonNull(modes, "modes");
        this.storage = Objects.requireNonNull(storage, "storage");
        registerActionWords();
        engineHandles.add(modes.scopes.listen(modes.host, this::onScopeEvent));
    }

    private void registerActionWords() {
        var registry = modes.actions.registry();
        engineHandles.add(registry.registerCondition("challenge_done", (ctx, raw) ->
                ctx.player() != null && isCompleted(ctx.player().getUniqueId(), raw.trim())));
        engineHandles.add(registry.registerPrefixCompiler("complete_challenge", raw -> ctx -> {
            if (ctx.player() == null) return ActionResult.fail("PLAYER_REQUIRED", null);
            String id = ctx.expand(raw).trim();
            return complete(ctx.player().getUniqueId(), id)
                    ? ActionResult.CONTINUE
                    : ActionResult.fail("CHALLENGE_NOT_FOUND", null);
        }));
    }

    @Override
    public ValidationReport validatePack(Pack pack, Set<String> knownTiers) {
        Objects.requireNonNull(pack, "pack");
        Set<String> externalTiers = knownTiers == null ? Set.of() : knownTiers;
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        var seenTiers = new HashMap<String, Tier>();
        var seenDefs = new HashSet<String>();

        for (Tier tier : pack.tiers()) {
            if (seenTiers.putIfAbsent(tier.id(), tier) != null) {
                errors.add(ValidationDiagnostic.error("challenges", "tier:" + tier.id(),
                        "Duplicate challenge tier ID: " + tier.id()));
            }
        }
        for (Definition def : pack.challenges()) {
            String path = "challenge:" + def.id();
            if (!seenDefs.add(def.id())) {
                errors.add(ValidationDiagnostic.error("challenges", path,
                        "Duplicate challenge ID: " + def.id()));
            }
            if (!def.tierId().isEmpty()) {
                Tier tier = seenTiers.get(def.tierId());
                if (tier == null && !externalTiers.contains(def.tierId())) {
                    errors.add(ValidationDiagnostic.error("challenges", path,
                            "Unknown challenge tier reference: " + def.tierId()));
                } else if (tier != null && tier.scope() != def.scope()) {
                    errors.add(ValidationDiagnostic.error("challenges", path,
                            "Challenge scope " + def.scope() + " mismatches tier " + tier.id() + " scope " + tier.scope()));
                }
            }
            for (int i = 0; i < def.objectives().size(); i++) {
                validateObjective(path + ".objectives[" + i + "]", def.objectives().get(i), errors, warnings);
            }
            if (def.repeatable() && def.cooldownMillis() == 0 && !hasConsumingObjective(def)) {
                warnings.add("Challenge '" + def.id() + "' is repeatable without consuming objectives or cooldown; batch submissions will be capped to 1.");
            }
        }
        return new ValidationReport(errors, warnings);
    }

    private void validateObjective(String path, ObjectiveSpec objective,
                                   List<ValidationDiagnostic> errors, List<String> warnings) {
        String trigger = objective.triggerId();
        if (trigger.startsWith("interactive:")) {
            switch (trigger) {
                case InteractiveTriggerChannel.CHECKMARK -> {}
                case InteractiveTriggerChannel.SUBMIT_ITEM -> {
                    Object rawItem = objective.params().get("item");
                    if (rawItem == null || !ItemMatcher.parseObject(rawItem).isValid()) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "interactive:submit_item requires a valid 'item' matcher, got: " + rawItem));
                    }
                }
                case InteractiveTriggerChannel.SUBMIT_CURRENCY -> {
                    Object rawCurrency = objective.params().get("currency");
                    if (rawCurrency != null && rawCurrency.toString().isBlank()) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "interactive:submit_currency 'currency' must not be blank"));
                    }
                }
                case InteractiveTriggerChannel.SUBMIT_EXP -> {
                    if (objective.target() < 1.0) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "interactive:submit_exp target must be >= 1"));
                    }
                }
                case InteractiveTriggerChannel.NEARBY_SCAN -> {
                    try {
                        new NearbyBlockScanner(objective);
                    } catch (IllegalArgumentException invalid) {
                        errors.add(ValidationDiagnostic.error("challenges", path, invalid.getMessage()));
                    }
                }
                default -> errors.add(ValidationDiagnostic.error("challenges", path,
                        "Unsupported interactive challenge channel: " + trigger));
            }
        } else if (!modes.bus.isRegistered(trigger)) {
            errors.add(ValidationDiagnostic.error("challenges", path,
                    "Unknown trigger channel: " + trigger));
        }
    }

    @Override
    public synchronized AutoCloseable registerPack(Plugin owner, String sourceId, Pack pack) {
        if (modes.closed) throw new IllegalStateException("Progress modes are closed");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(pack, "pack");
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("Challenge pack sourceId must not be blank");
        }
        var key = new Source(owner, sourceId);
        var candidate = new LinkedHashMap<>(packs);
        candidate.put(key, pack);
        Catalog compiled = compileAll(candidate.values());
        installCatalog(compiled);
        packs.clear();
        packs.putAll(candidate);

        AutoCloseable existingHandle = packHandles.get(key);
        if (existingHandle == null) {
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
        return existingHandle;
    }

    private synchronized void unregisterPack(Source key) {
        packHandles.remove(key);
        if (modes.closed || !packs.containsKey(key)) return;
        var candidate = new LinkedHashMap<>(packs);
        candidate.remove(key);
        // Drop dependent packs whose referenced tiers disappeared if any
        boolean pruned;
        do {
            Set<String> tierIds = new HashSet<>();
            candidate.values().forEach(p -> p.tiers().forEach(t -> tierIds.add(t.id())));
            pruned = candidate.entrySet().removeIf(entry -> entry.getValue().challenges().stream()
                    .anyMatch(def -> !def.tierId().isEmpty() && !tierIds.contains(def.tierId())));
        } while (pruned);
        Catalog compiled = compileAll(candidate.values());
        installCatalog(compiled);
        packs.clear();
        packs.putAll(candidate);
        packHandles.keySet().retainAll(packs.keySet());
    }

    private Catalog compileAll(Collection<Pack> allPacks) {
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        var tiersById = new LinkedHashMap<String, Tier>();
        var defsById = new LinkedHashMap<String, Definition>();
        var defsByTier = new HashMap<String, List<Definition>>();
        var refsByTrigger = new HashMap<String, List<ObjRef>>();
        var scanners = new HashMap<ObjectiveSpec, NearbyBlockScanner>();

        for (Pack pack : allPacks) {
            for (Tier tier : pack.tiers()) {
                if (tiersById.putIfAbsent(tier.id(), tier) != null) {
                    errors.add(ValidationDiagnostic.error("challenges", "tier:" + tier.id(),
                            "Duplicate challenge tier ID: " + tier.id()));
                }
            }
        }
        for (Pack pack : allPacks) {
            for (Definition def : pack.challenges()) {
                String path = "challenge:" + def.id();
                if (defsById.putIfAbsent(def.id(), def) != null) {
                    errors.add(ValidationDiagnostic.error("challenges", path,
                            "Duplicate challenge ID: " + def.id()));
                    continue;
                }
                if (!def.tierId().isEmpty()) {
                    Tier tier = tiersById.get(def.tierId());
                    if (tier == null) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "Unknown challenge tier reference: " + def.tierId()));
                    } else if (tier.scope() != def.scope()) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "Challenge scope " + def.scope() + " mismatches tier " + tier.id() + " scope " + tier.scope()));
                    }
                    defsByTier.computeIfAbsent(def.tierId(), _ -> new ArrayList<>()).add(def);
                }
                for (int i = 0; i < def.objectives().size(); i++) {
                    ObjectiveSpec obj = def.objectives().get(i);
                    validateObjective(path + ".objectives[" + i + "]", obj, errors, warnings);
                    if (InteractiveTriggerChannel.NEARBY_SCAN.equals(obj.triggerId())) {
                        try {
                            scanners.putIfAbsent(obj, new NearbyBlockScanner(obj));
                        } catch (IllegalArgumentException ignored) {
                            // Already recorded in errors
                        }
                    } else if (!obj.triggerId().startsWith("interactive:")) {
                        refsByTrigger.computeIfAbsent(obj.triggerId(), _ -> new ArrayList<>())
                                .add(new ObjRef(def, i));
                    }
                }
            }
        }
        var report = new ValidationReport(errors, warnings);
        if (!report.ok()) {
            throw new IllegalArgumentException("Challenge pack validation failed:\n" + report.formatSummary());
        }
        report.warnings().forEach(w -> modes.host.getSLF4JLogger().warn("{}", w));

        var orderedTiers = tiersById.values().stream()
                .sorted(Comparator.comparingInt(Tier::order).thenComparing(Tier::id))
                .toList();
        var frozenByTier = new HashMap<String, List<Definition>>(defsByTier.size());
        defsByTier.forEach((k, v) -> frozenByTier.put(k, List.copyOf(v)));
        var dispatch = new HashMap<String, ObjectiveDispatchIndex<ObjRef>>(refsByTrigger.size());
        refsByTrigger.forEach((trigger, refs) ->
                dispatch.put(trigger, ObjectiveDispatchIndex.build(ObjRef.class, refs,
                        ref -> ref.definition().objectives().get(ref.index()))));

        return new Catalog(
                orderedTiers,
                Map.copyOf(tiersById),
                Map.copyOf(defsById),
                Map.copyOf(frozenByTier),
                Map.copyOf(dispatch),
                Map.copyOf(scanners)
        );
    }

    private void installCatalog(Catalog next) {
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
        rebuildOnlineSnapshots();
    }

    // ---------- Read Queries ----------

    @Override public List<Tier> tiers() { return catalog.orderedTiers(); }

    @Override
    public List<Definition> definitions() {
        return catalog.defsById().values().stream()
                .sorted(Comparator.comparing(Definition::id))
                .toList();
    }

    @Override public @Nullable Definition definition(String id) { return id == null ? null : catalog.defsById().get(id); }
    @Override public @Nullable Tier tier(String id) { return id == null ? null : catalog.tiersById().get(id); }

    @Override
    public void setEnabledOverride(String id, @Nullable Boolean enabled) {
        Objects.requireNonNull(id, "id");
        if (enabled == null) enabledOverrides.remove(id);
        else enabledOverrides.put(id, enabled);
        playerInterest.clear();
        rebuildOnlineSnapshots();
    }

    @Override
    public boolean isTierEnabled(Tier tier) {
        Objects.requireNonNull(tier, "tier");
        Boolean override = enabledOverrides.get(tier.id());
        return override != null ? override : tier.enabled();
    }

    @Override
    public boolean isEnabled(Definition definition) {
        Objects.requireNonNull(definition, "definition");
        if (!definition.tierId().isEmpty()) {
            Tier tier = catalog.tiersById().get(definition.tierId());
            if (tier == null || !isTierEnabled(tier)) return false;
        }
        Boolean override = enabledOverrides.get(definition.id());
        return override != null ? override : definition.enabled();
    }

    @Override
    public @Nullable TierView tierView(UUID playerId, String tierId) {
        Objects.requireNonNull(playerId, "playerId");
        Tier tier = tier(tierId);
        if (tier == null) return null;
        Owner owner = modes.owner(playerId, tier.scope());
        Player online = Bukkit.getServer() == null ? null : Bukkit.getPlayer(playerId);
        return buildTierView(catalog, tier, owner, online);
    }

    @Override
    public @Nullable View view(UUID playerId, String challengeId) {
        Objects.requireNonNull(playerId, "playerId");
        Definition def = definition(challengeId);
        if (def == null) return null;
        Player online = Bukkit.getServer() == null ? null : Bukkit.getPlayer(playerId);
        return buildView(catalog, def, playerId, online, modes.clock.millis());
    }

    @Override
    public List<View> views(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        Catalog snap = this.catalog;
        Player online = Bukkit.getServer() == null ? null : Bukkit.getPlayer(playerId);
        long now = modes.clock.millis();
        var list = new ArrayList<View>(snap.defsById().size());
        for (Definition def : definitions()) {
            list.add(buildView(snap, def, playerId, online, now));
        }
        return List.copyOf(list);
    }

    public boolean isCompleted(UUID playerId, String challengeId) {
        Definition def = definition(challengeId);
        if (def == null) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;
        return storage.getChallenge(owner, def.id()).completionCount() > 0;
    }

    private TierView buildTierView(Catalog snap, Tier tier, @Nullable Owner owner, @Nullable Player online) {
        List<Definition> tierDefs = snap.defsByTier().getOrDefault(tier.id(), List.of());
        int total = 0;
        int completed = 0;
        for (Definition def : tierDefs) {
            if (!isEnabledIn(snap, def)) continue;
            total++;
            if (owner != null && storage.getChallenge(owner, def.id()).completionCount() > 0) {
                completed++;
            }
        }
        boolean unlocked = owner != null && isTierUnlocked(snap, tier, owner, online);
        int remaining = Math.max(0, total - completed);
        int waiverLeft = Math.max(0, remaining - tier.waiver());
        return new TierView(tier, completed, total, unlocked, waiverLeft);
    }

    private View buildView(Catalog snap, Definition def, UUID playerId, @Nullable Player online, long now) {
        Owner owner = modes.owner(playerId, def.scope());
        ChallengeState state = owner == null ? ChallengeState.EMPTY : storage.getChallenge(owner, def.id());
        boolean unlocked = owner != null && isEnabledIn(snap, def) && isChallengeUnlocked(snap, def, owner, online);
        boolean canSubmit = unlocked
                && state.cooldownUntil() <= now
                && (def.repeatable() || state.completionCount() == 0)
                && (def.maxTimes() == 0 || state.completionCount() < def.maxTimes());
        double target = def.totalTarget();
        double current = state.completionCount() > 0 && !def.repeatable()
                ? target
                : sumCriteria(def.objectives(), state.criteria());
        return new View(def, state.completionCount(), state.cooldownUntil(), unlocked, canSubmit,
                current, target, state.criteria());
    }

    // ---------- Interactive Submit ----------

    @Override
    public SubmitOutcome submit(Player player, String challengeId, int times) {
        Objects.requireNonNull(player, "player");
        Catalog snap = this.catalog;
        Definition def = snap.defsById().get(challengeId);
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
        UUID playerId = player.getUniqueId();
        String teamDenial = checkTeamContribution(def, owner, playerId);
        if (teamDenial != null) {
            runHook(player, def, owner, def.onDeny());
            return SubmitOutcome.fail(teamDenial);
        }
        if (!isChallengeUnlocked(snap, def, owner, player)) {
            runHook(player, def, owner, def.onDeny());
            return SubmitOutcome.fail(SubmitOutcome.REASON_LOCKED);
        }
        EvalContext checkCtx = modes.context(player, def.id(), owner);
        if (!def.requirements().test(checkCtx)) {
            runHook(player, def, owner, def.onDeny());
            return SubmitOutcome.fail(SubmitOutcome.REASON_DENIED);
        }

        boolean consuming = hasConsumingObjective(def);
        int maxBatchLimit = (!def.repeatable() || def.cooldownMillis() > 0 || !consuming)
                ? 1 : modes.config.challengeMaxBatch();

        long now = modes.clock.millis();
        int finished = 0;
        int prevCount;
        int newCount;
        List<ProgressModes.PreparedRewards> preparedBatch = new ArrayList<>();
        Set<String> previouslyUnlockedNextTiers = Set.of();

        synchronized (modes.lock(owner)) {
            ChallengeState state = storage.getChallenge(owner, def.id());
            prevCount = state.completionCount();
            if (state.cooldownUntil() > now) {
                runHook(player, def, owner, def.onCooldown());
                return SubmitOutcome.fail(SubmitOutcome.REASON_COOLDOWN);
            }
            if ((!def.repeatable() && prevCount > 0) || (def.maxTimes() > 0 && prevCount >= def.maxTimes())) {
                runHook(player, def, owner, def.onMaxTimes());
                return SubmitOutcome.fail(SubmitOutcome.REASON_MAX_TIMES);
            }
            int remainingLifetime = def.maxTimes() == 0 ? Integer.MAX_VALUE : Math.max(0, def.maxTimes() - prevCount);
            int possible = Math.min(maxBatchLimit, remainingLifetime);
            if (possible <= 0) {
                runHook(player, def, owner, def.onMaxTimes());
                return SubmitOutcome.fail(SubmitOutcome.REASON_MAX_TIMES);
            }

            // Cap non-consuming requests to 1 to prevent free repeatable x64 batch exploits
            int desired = times <= 0 ? possible : Math.min(times, maxBatchLimit);
            if (times > 0 && consuming && desired > remainingLifetime) {
                runHook(player, def, owner, def.onMaxTimes());
                return SubmitOutcome.fail(SubmitOutcome.REASON_MAX_TIMES);
            }
            boolean exactCountRequired = times > 0 && consuming;

            previouslyUnlockedNextTiers = snapshotUnlockedHigherTiers(snap, def, owner, player);

            if (!def.atomicSubmit()) {
                // Non-atomic incremental submission on iteration 0
                var partialResult = submitIncrementalLocked(snap, player, def, owner, state, now);
                if (partialResult.progressed && !partialResult.completed) {
                    rebuildPlayerState(player);
                    notifyHud(player, def, sumCriteria(def.objectives(), partialResult.newCriteria), def.totalTarget(), false);
                    return SubmitOutcome.fail(SubmitOutcome.REASON_INSUFFICIENT);
                }
                if (!partialResult.completed) {
                    return SubmitOutcome.fail(SubmitOutcome.REASON_INSUFFICIENT);
                }
                finished = 1;
                prevCount = state.completionCount();
                newCount = prevCount + 1;
                preparedBatch.add(prepareCompletionReward(player, def, owner, prevCount, now));
                state = new ChallengeState(newCount, now, now + def.cooldownMillis(), List.of(), state.version() + 1);
                storage.putChallenge(owner, def.id(), state);
                // If batch requested more than 1 and repeatable without cooldown, try remaining atomic iterations
                if (desired > 1) {
                    int extra = submitAtomicBatchLocked(snap, player, def, owner, state, desired - 1,
                            exactCountRequired, now, preparedBatch);
                    if (exactCountRequired && (1 + extra) < desired) {
                        // Already committed iteration 0 incrementally; report what was completed
                    }
                    finished += extra;
                    newCount = prevCount + finished;
                }
            } else {
                finished = submitAtomicBatchLocked(snap, player, def, owner, state, desired,
                        exactCountRequired, now, preparedBatch);
                if (finished == 0) {
                    return SubmitOutcome.fail(SubmitOutcome.REASON_INSUFFICIENT);
                }
                newCount = prevCount + finished;
            }
        }

        // Deliver batched rewards OUTSIDE per-owner lock
        int overflow = deliverChallengeBatch(player, def, owner, preparedBatch);
        runHook(player, def, owner, def.onComplete());

        int earnedPoints = Math.multiplyExact(def.points(), finished);
        modes.awardPoints(owner, player, earnedPoints);

        PaperRuntime.callEvent(new ChallengeCompleteEvent(
                player, def, owner.type(), owner.scopeKey(), newCount, prevCount == 0, earnedPoints,
                PaperRuntime.isCurrentThreadAsync()));

        checkTierCompletionAndUnlocks(snap, player, def, owner, previouslyUnlockedNextTiers);
        rebuildPlayerState(player);
        notifyHud(player, def, def.totalTarget(), def.totalTarget(), true);
        return SubmitOutcome.ok(finished, overflow);
    }

    private int submitAtomicBatchLocked(
            Catalog snap,
            Player player,
            Definition def,
            Owner owner,
            ChallengeState initialState,
            int desiredIterations,
            boolean exactRequired,
            long now,
            List<ProgressModes.PreparedRewards> preparedOut
    ) {
        var inventory = player.getInventory();
        ItemStack[] workingInv = cloneContents(inventory.getStorageContents());
        boolean invTouched = false;

        int startExpPts = player.calculateTotalExperiencePoints();
        int expPts = startExpPts;
        int startExpLvl = player.getLevel();
        int expLvl = startExpLvl;

        var totalCurrencyChecks = new ArrayList<EconomyHelper.CurrencyCheck>();
        var allBlocksToRemove = new ArrayList<Block>();
        var allEntitiesToRemove = new ArrayList<Entity>();
        var claimedBlocks = new HashSet<Block>();
        var claimedEntities = new HashSet<Entity>();
        var nonRemovingScanCache = new HashMap<ObjectiveSpec, Boolean>();

        int completed = 0;
        for (int iter = 0; iter < desiredIterations; iter++) {
            ItemStack[] iterInv = cloneContents(workingInv);
            int iterExpPts = expPts;
            int iterExpLvl = expLvl;
            var iterCurrency = new ArrayList<EconomyHelper.CurrencyCheck>();
            var iterBlocks = new ArrayList<Block>();
            var iterEntities = new ArrayList<Entity>();
            var iterClaimedBlocks = new HashSet<>(claimedBlocks);
            var iterClaimedEntities = new HashSet<>(claimedEntities);

            boolean iterOk = true;
            boolean anyInteractive = false;
            List<Double> progress = iter == 0 ? initialState.criteria() : List.of();

            for (int idx = 0; idx < def.objectives().size(); idx++) {
                ObjectiveSpec obj = def.objectives().get(idx);
                double current = idx < progress.size() ? progress.get(idx) : 0.0;
                double remainingNeeded = Math.max(0.0, obj.target() - current);
                String trigger = obj.triggerId();
                String objId = def.id() + "/" + idx;

                switch (trigger) {
                    case InteractiveTriggerChannel.CHECKMARK -> {
                        var sig = InteractiveTriggerChannel.checkmark(player, objId);
                        if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                            iterOk = false;
                        }
                        anyInteractive = true;
                    }
                    case InteractiveTriggerChannel.SUBMIT_ITEM -> {
                        int needed = (int) Math.ceil(remainingNeeded);
                        if (needed > 0) {
                            Object rawItem = obj.params().get("item");
                            var matcher = ItemMatcher.parseObject(rawItem);
                            if (!matcher.isValid()) {
                                iterOk = false;
                                break;
                            }
                            var sig = InteractiveTriggerChannel.submit(player, objId, String.valueOf(rawItem), needed);
                            if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                                iterOk = false;
                                break;
                            }
                            boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                            if (!takeFromArray(iterInv, matcher, needed, consume)) {
                                iterOk = false;
                                break;
                            }
                            if (consume) invTouched = true;
                        }
                        anyInteractive = true;
                    }
                    case InteractiveTriggerChannel.SUBMIT_CURRENCY -> {
                        if (remainingNeeded > 0.0) {
                            String currency = obj.params().get("currency") instanceof String s && !s.isBlank() ? s : null;
                            var sig = InteractiveTriggerChannel.submitCurrency(player, objId, currency, remainingNeeded);
                            if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                                iterOk = false;
                                break;
                            }
                            boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                            var check = new EconomyHelper.CurrencyCheck(currency, BigDecimal.valueOf(remainingNeeded));
                            var cumulative = new ArrayList<EconomyHelper.CurrencyCheck>(
                                    totalCurrencyChecks.size() + iterCurrency.size() + 1);
                            cumulative.addAll(totalCurrencyChecks);
                            cumulative.addAll(iterCurrency);
                            cumulative.add(check);
                            if (!EconomyHelper.hasAll(modes.host, player, cumulative)) {
                                iterOk = false;
                                break;
                            }
                            if (consume) iterCurrency.add(check);
                        }
                        anyInteractive = true;
                    }
                    case InteractiveTriggerChannel.SUBMIT_EXP -> {
                        int needed = (int) Math.ceil(remainingNeeded);
                        if (needed > 0) {
                            boolean levels = isLevelExpMode(obj.params());
                            boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                            var sig = InteractiveTriggerChannel.submitExp(player, objId, needed);
                            if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                                iterOk = false;
                                break;
                            }
                            if (levels) {
                                if (iterExpLvl < needed) {
                                    iterOk = false;
                                    break;
                                }
                                if (consume) iterExpLvl -= needed;
                            } else {
                                if (iterExpPts < needed) {
                                    iterOk = false;
                                    break;
                                }
                                if (consume) iterExpPts -= needed;
                            }
                        }
                        anyInteractive = true;
                    }
                    case InteractiveTriggerChannel.NEARBY_SCAN -> {
                        var sig = InteractiveTriggerChannel.nearbyScan(player, objId);
                        if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                            iterOk = false;
                            break;
                        }
                        NearbyBlockScanner scanner = snap.scanners().get(obj);
                        if (scanner == null) scanner = new NearbyBlockScanner(obj);
                        if (scanner.consumesWorld()) {
                            var match = scanner.scan(player, iterClaimedBlocks, iterClaimedEntities);
                            if (!match.matched()) {
                                iterOk = false;
                                break;
                            }
                            iterBlocks.addAll(match.blocksToRemove());
                            iterEntities.addAll(match.entitiesToRemove());
                            iterClaimedBlocks.addAll(match.blocksToRemove());
                            iterClaimedEntities.addAll(match.entitiesToRemove());
                        } else {
                            final NearbyBlockScanner s = scanner;
                            boolean ok = nonRemovingScanCache.computeIfAbsent(obj, _ -> s.matches(player));
                            if (!ok) {
                                iterOk = false;
                                break;
                            }
                        }
                        anyInteractive = true;
                    }
                    default -> {
                        if (current < obj.target()) iterOk = false;
                    }
                }
                if (!iterOk) break;
            }

            if (!iterOk || !anyInteractive) {
                if (exactRequired) return 0;
                break;
            }
            workingInv = iterInv;
            expPts = iterExpPts;
            expLvl = iterExpLvl;
            totalCurrencyChecks.addAll(iterCurrency);
            allBlocksToRemove.addAll(iterBlocks);
            allEntitiesToRemove.addAll(iterEntities);
            claimedBlocks = iterClaimedBlocks;
            claimedEntities = iterClaimedEntities;
            completed++;
        }

        if (completed == 0 || (exactRequired && completed != desiredIterations)) {
            return 0;
        }

        // Pre-prepare ALL rewards before deducting anything!
        var batchPrepared = new ArrayList<ProgressModes.PreparedRewards>(completed);
        try {
            for (int i = 0; i < completed; i++) {
                batchPrepared.add(prepareCompletionReward(player, def, owner, initialState.completionCount() + i, now));
            }
        } catch (RuntimeException invalid) {
            modes.host.getSLF4JLogger().warn("Invalid reward configuration for challenge {}", def.id(), invalid);
            return 0;
        }

        // Commit economy deduction FIRST so failures leave inventory/exp/world completely untouched
        if (!totalCurrencyChecks.isEmpty()) {
            UUID txId = UUID.nameUUIDFromBytes(
                    ("chl-pay/" + owner.type() + "/" + owner.serializedId() + "/" + def.id()
                            + "/" + initialState.version() + "/" + completed).getBytes(StandardCharsets.UTF_8));
            if (!EconomyHelper.deductAll(modes.host, player, totalCurrencyChecks, txId, "challenge:" + def.id())) {
                return 0;
            }
        }
        if (invTouched) {
            inventory.setStorageContents(workingInv);
        }
        if (expPts != startExpPts) {
            player.setExperienceLevelAndProgress(expPts);
        }
        if (expLvl != startExpLvl) {
            player.setLevel(expLvl);
        }
        for (Block block : allBlocksToRemove) {
            block.setType(org.bukkit.Material.AIR, false);
        }
        for (Entity entity : allEntitiesToRemove) {
            if (!(entity instanceof Player) && entity.isValid() && !entity.isDead()) {
                entity.remove();
            }
        }

        ChallengeState updated = new ChallengeState(
                initialState.completionCount() + completed,
                now,
                now + def.cooldownMillis(),
                List.of(),
                initialState.version() + 1
        );
        storage.putChallenge(owner, def.id(), updated);
        preparedOut.addAll(batchPrepared);
        return completed;
    }

    private record IncrementalOutcome(boolean progressed, boolean completed, List<Double> newCriteria) {}

    private IncrementalOutcome submitIncrementalLocked(
            Catalog snap, Player player, Definition def, Owner owner, ChallengeState state, long now
    ) {
        var criteria = new ArrayList<Double>(def.objectives().size());
        for (int i = 0; i < def.objectives().size(); i++) {
            criteria.add(i < state.criteria().size() ? state.criteria().get(i) : 0.0);
        }
        boolean progressed = false;
        var inventory = player.getInventory();

        for (int idx = 0; idx < def.objectives().size(); idx++) {
            ObjectiveSpec obj = def.objectives().get(idx);
            double current = criteria.get(idx);
            double remaining = obj.target() - current;
            if (remaining <= 0.0) continue;
            String objId = def.id() + "/" + idx;
            switch (obj.triggerId()) {
                case InteractiveTriggerChannel.CHECKMARK -> {
                    var sig = InteractiveTriggerChannel.checkmark(player, objId);
                    if (ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                        criteria.set(idx, obj.target());
                        progressed = true;
                    }
                }
                case InteractiveTriggerChannel.SUBMIT_ITEM -> {
                    Object rawItem = obj.params().get("item");
                    var matcher = ItemMatcher.parseObject(rawItem);
                    if (!matcher.isValid()) continue;
                    boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                    int needed = (int) Math.ceil(remaining);
                    int avail = com.aether.item.InventoryOps.count(inventory, matcher, needed);
                    if (avail <= 0 || (!consume && avail < needed)) continue;
                    var sig = InteractiveTriggerChannel.submit(player, objId, String.valueOf(rawItem), avail);
                    if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) continue;
                    if (!consume || com.aether.item.InventoryOps.take(inventory, matcher, avail)) {
                        criteria.set(idx, Math.min(obj.target(), current + avail));
                        progressed = true;
                    }
                }
                case InteractiveTriggerChannel.SUBMIT_EXP -> {
                    boolean levels = isLevelExpMode(obj.params());
                    boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                    int needed = (int) Math.ceil(remaining);
                    int avail = levels ? player.getLevel() : player.calculateTotalExperiencePoints();
                    int take = Math.min(avail, needed);
                    if (take <= 0 || (!consume && avail < needed)) continue;
                    var sig = InteractiveTriggerChannel.submitExp(player, objId, take);
                    if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) continue;
                    if (consume) {
                        if (levels) player.setLevel(avail - take);
                        else player.setExperienceLevelAndProgress(avail - take);
                    }
                    criteria.set(idx, Math.min(obj.target(), current + take));
                    progressed = true;
                }
                case InteractiveTriggerChannel.SUBMIT_CURRENCY -> {
                    String currency = obj.params().get("currency") instanceof String s && !s.isBlank() ? s : null;
                    boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                    var check = new EconomyHelper.CurrencyCheck(currency, BigDecimal.valueOf(remaining));
                    if (!EconomyHelper.hasAll(modes.host, player, List.of(check))) continue;
                    var sig = InteractiveTriggerChannel.submitCurrency(player, objId, currency, remaining);
                    if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) continue;
                    UUID txId = UUID.nameUUIDFromBytes(
                            ("chl-inc/" + owner.type() + "/" + owner.serializedId() + "/" + objId + "/" + now)
                                    .getBytes(StandardCharsets.UTF_8));
                    if (!consume || EconomyHelper.deductAll(modes.host, player, List.of(check), txId, "challenge:" + def.id())) {
                        criteria.set(idx, obj.target());
                        progressed = true;
                    }
                }
                case InteractiveTriggerChannel.NEARBY_SCAN -> {
                    var sig = InteractiveTriggerChannel.nearbyScan(player, objId);
                    if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) continue;
                    NearbyBlockScanner scanner = snap.scanners().get(obj);
                    if (scanner == null) scanner = new NearbyBlockScanner(obj);
                    if (scanner.matchesAndApply(player)) {
                        criteria.set(idx, obj.target());
                        progressed = true;
                    }
                }
                default -> {}
            }
        }

        if (!progressed) return new IncrementalOutcome(false, false, state.criteria());
        boolean done = ProgressModes.satisfied(def.objectives(), criteria) == def.objectives().size();
        if (!done) {
            storage.putChallenge(owner, def.id(), state.withCriteria(criteria));
        }
        return new IncrementalOutcome(true, done, criteria);
    }

    // ---------- Passive Signal Dispatch ----------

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
            applyPassiveSignal(snap, def, actor, signal);
        }
    }

    private void applyPassiveSignal(Catalog snap, Definition def, Player actor, TriggerSignal signal) {
        Owner owner = modes.owner(actor, def.scope());
        if (owner == null) return;
        UUID playerId = actor.getUniqueId();
        if (checkTeamContribution(def, owner, playerId) != null) return;

        ProgressModes.PreparedRewards prepared = null;
        int newCount = 0;
        boolean firstTime = false;
        double hudCurrent = 0.0;
        boolean progressed = false;
        Set<String> prevUnlocked = Set.of();

        synchronized (modes.lock(owner)) {
            long now = modes.clock.millis();
            ChallengeState current = storage.getChallenge(owner, def.id());
            if (current.cooldownUntil() > now) return;
            if ((!def.repeatable() && current.completionCount() > 0)
                    || (def.maxTimes() > 0 && current.completionCount() >= def.maxTimes())) {
                return;
            }
            if (!isChallengeUnlocked(snap, def, owner, actor)) return;
            if (!def.requirements().test(signal)) return;

            List<Double> nextCriteria = ProgressModes.advance(def.objectives(), current.criteria(), signal, signal, actor);
            if (nextCriteria == null) return;
            progressed = true;

            if (ProgressModes.satisfied(def.objectives(), nextCriteria) == def.objectives().size()) {
                prevUnlocked = snapshotUnlockedHigherTiers(snap, def, owner, actor);
                try {
                    prepared = prepareCompletionReward(actor, def, owner, current.completionCount(), now);
                } catch (RuntimeException invalid) {
                    modes.host.getSLF4JLogger().warn("Invalid reward for passive challenge {}", def.id(), invalid);
                    return;
                }
                firstTime = current.completionCount() == 0;
                newCount = current.completionCount() + 1;
                storage.putChallenge(owner, def.id(), new ChallengeState(
                        newCount, now, now + def.cooldownMillis(), List.of(), current.version() + 1));
                hudCurrent = def.totalTarget();
            } else {
                storage.putChallenge(owner, def.id(), current.withCriteria(nextCriteria));
                hudCurrent = sumCriteria(def.objectives(), nextCriteria);
            }
        }

        if (!progressed) return;
        if (prepared != null) {
            deliverChallengeBatch(actor, def, owner, List.of(prepared));
            runHook(actor, def, owner, def.onComplete());
            modes.awardPoints(owner, actor, def.points());
            PaperRuntime.callEvent(new ChallengeCompleteEvent(
                    actor, def, owner.type(), owner.scopeKey(), newCount, firstTime, def.points(),
                    PaperRuntime.isCurrentThreadAsync()));
            checkTierCompletionAndUnlocks(snap, actor, def, owner, prevUnlocked);
            rebuildPlayerState(actor);
            notifyHud(actor, def, def.totalTarget(), def.totalTarget(), true);
        } else {
            rebuildPlayerState(actor);
            notifyHud(actor, def, hudCurrent, def.totalTarget(), false);
        }
    }

    // ---------- Admin & Offline Mutations ----------

    @Override
    public boolean complete(UUID playerId, String challengeId) {
        Objects.requireNonNull(playerId, "playerId");
        Catalog snap = this.catalog;
        Definition def = snap.defsById().get(challengeId);
        if (modes.closed || def == null) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;

        Player online = Bukkit.getServer() == null ? null : Bukkit.getPlayer(playerId);
        long now = modes.clock.millis();
        int newCount;
        boolean firstTime;
        Set<String> prevUnlocked = Set.of();

        synchronized (modes.lock(owner)) {
            ChallengeState current = storage.getChallenge(owner, def.id());
            if (!def.repeatable() && current.completionCount() > 0) return false;
            if (def.maxTimes() > 0 && current.completionCount() >= def.maxTimes()) return false;
            prevUnlocked = snapshotUnlockedHigherTiers(snap, def, owner, online);
            firstTime = current.completionCount() == 0;
            newCount = current.completionCount() + 1;
            storage.putChallenge(owner, def.id(), new ChallengeState(
                    newCount, now, now + def.cooldownMillis(), List.of(), current.version() + 1));
        }

        if (online != null && online.isOnline()) {
            try {
                var prepared = prepareCompletionReward(online, def, owner, newCount - 1, now);
                deliverChallengeBatch(online, def, owner, List.of(prepared));
            } catch (RuntimeException invalid) {
                modes.host.getSLF4JLogger().warn("Invalid reward during admin complete for {}", def.id(), invalid);
            }
            runHook(online, def, owner, def.onComplete());
            checkTierCompletionAndUnlocks(snap, online, def, owner, prevUnlocked);
        }
        modes.awardPoints(owner, online, def.points());
        PaperRuntime.callEvent(new ChallengeCompleteEvent(
                online, def, owner.type(), owner.scopeKey(), newCount, firstTime, def.points(),
                PaperRuntime.isCurrentThreadAsync()));
        refreshMembers(owner, playerId);
        return true;
    }

    @Override
    public boolean revoke(UUID playerId, String challengeId) {
        Objects.requireNonNull(playerId, "playerId");
        Definition def = definition(challengeId);
        if (modes.closed || def == null) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;
        synchronized (modes.lock(owner)) {
            storage.removeChallenge(owner, def.id());
        }
        refreshMembers(owner, playerId);
        return true;
    }

    @Override
    public boolean setProgress(UUID playerId, String challengeId, @Nullable Integer objectiveIndex,
                               double amount, boolean relative) {
        Objects.requireNonNull(playerId, "playerId");
        Catalog snap = this.catalog;
        Definition def = snap.defsById().get(challengeId);
        if (modes.closed || def == null || !Double.isFinite(amount)) return false;
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) return false;
        if (objectiveIndex != null && (objectiveIndex < 0 || objectiveIndex >= def.objectives().size())) {
            return false;
        }

        boolean completedNow = false;
        synchronized (modes.lock(owner)) {
            ChallengeState current = storage.getChallenge(owner, def.id());
            var criteria = new ArrayList<Double>(def.objectives().size());
            for (int i = 0; i < def.objectives().size(); i++) {
                double existing = i < current.criteria().size() ? current.criteria().get(i) : 0.0;
                if (objectiveIndex == null || objectiveIndex == i) {
                    double target = def.objectives().get(i).target();
                    double next = relative ? existing + amount : amount;
                    criteria.add(Math.clamp(next, 0.0, target));
                } else {
                    criteria.add(existing);
                }
            }
            if (ProgressModes.satisfied(def.objectives(), criteria) == def.objectives().size()) {
                completedNow = true;
            } else {
                storage.putChallenge(owner, def.id(), current.withCriteria(criteria));
            }
        }
        if (completedNow) {
            return complete(playerId, challengeId);
        }
        refreshMembers(owner, playerId);
        return true;
    }

    @Override
    public CompletableFuture<Void> resetScope(ScopeType scope, Object scopeKey, @Nullable String challengeId) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(scopeKey, "scopeKey");
        CompletableFuture<Void> future = storage.resetChallengeScopeAsync(scope, scopeKey, challengeId);
        refreshMembers(new Owner(scope, scopeKey), null);
        return future;
    }

    // ---------- Tier Rewards, Unlocks, Team Policies & Scope Events ----------

    private @Nullable String checkTeamContribution(Definition def, Owner owner, UUID playerId) {
        if (owner.type() != ScopeType.ISLAND && owner.type() != ScopeType.TEAM) return null;
        var policy = modes.teamPolicy(owner.type());
        if (policy == null) return null;
        if (!policy.canContribute(playerId, owner.scopeKey())) {
            return SubmitOutcome.REASON_CONTRIBUTE_DENIED;
        }
        if (def.minOnlineRatio() > 0.0 && policy.onlineRatio(owner.scopeKey()) < def.minOnlineRatio()) {
            return SubmitOutcome.REASON_ONLINE_RATIO;
        }
        return null;
    }

    private boolean isChallengeUnlocked(Catalog snap, Definition def, Owner owner, @Nullable Player player) {
        if (def.tierId().isEmpty()) return true;
        Tier tier = snap.tiersById().get(def.tierId());
        if (tier == null) return false;
        return isTierUnlocked(snap, tier, owner, player);
    }

    private boolean isTierUnlocked(Catalog snap, Tier target, Owner owner, @Nullable Player player) {
        if (!isTierEnabled(target)) return false;
        if (target.requirements() != com.aether.action.ConditionExpr.ALWAYS_TRUE) {
            if (player == null || !target.requirements().test(modes.context(player, target.id(), owner))) return false;
        }
        for (Tier previous : snap.orderedTiers()) {
            if (previous.order() >= target.order()) break;
            if (previous.scope() != target.scope() || !isTierEnabled(previous)) continue;
            if (uncompletedInTier(snap, previous, owner) > previous.waiver()) return false;
        }
        return true;
    }

    private int uncompletedInTier(Catalog snap, Tier tier, Owner owner) {
        int remaining = 0;
        for (Definition def : snap.defsByTier().getOrDefault(tier.id(), List.of())) {
            if (!isEnabledIn(snap, def)) continue;
            if (storage.getChallenge(owner, def.id()).completionCount() == 0) remaining++;
        }
        return remaining;
    }

    private Set<String> snapshotUnlockedHigherTiers(Catalog snap, Definition def, Owner owner, @Nullable Player player) {
        if (def.tierId().isEmpty()) return Set.of();
        Tier current = snap.tiersById().get(def.tierId());
        if (current == null) return Set.of();
        var set = new HashSet<String>();
        for (Tier candidate : snap.orderedTiers()) {
            if (candidate.order() > current.order() && candidate.scope() == current.scope()
                    && isTierUnlocked(snap, candidate, owner, player)) {
                set.add(candidate.id());
            }
        }
        return set;
    }

    private void checkTierCompletionAndUnlocks(Catalog snap, Player player, Definition def, Owner owner,
                                               Set<String> previouslyUnlockedHigherTiers) {
        if (def.tierId().isEmpty()) return;
        Tier current = snap.tiersById().get(def.tierId());
        if (current == null) return;

        // 1. Check tier completion reward
        if (!current.tierRewards().isEmpty()) {
            boolean canClaim = true;
            if (owner.type() == ScopeType.ISLAND || owner.type() == ScopeType.TEAM) {
                var policy = modes.teamPolicy(owner.type());
                if (policy != null && !policy.canClaimTeamReward(player.getUniqueId(), owner.scopeKey())) {
                    canClaim = false;
                }
            }
            if (canClaim) {
                ProgressModes.PreparedRewards tierReward = null;
                synchronized (modes.lock(owner)) {
                    if (!storage.isTierClaimed(owner, current.id()) && uncompletedInTier(snap, current, owner) == 0) {
                        try {
                            tierReward = modes.prepareRewards(player, "tier/" + current.id(), owner, current.tierRewards());
                            if (!storage.claimTier(owner, current.id(), modes.clock.millis(), player.getUniqueId())) {
                                tierReward = null;
                            }
                        } catch (RuntimeException invalid) {
                            modes.host.getSLF4JLogger().warn("Invalid tier reward for {}", current.id(), invalid);
                        }
                    }
                }
                if (tierReward != null) {
                    modes.deliverPrepared(player, owner, "challenge_tier", current.id(),
                            current.title() != null ? current.title() : current.id(), tierReward, null);
                }
            }
        }

        // 2. Check newly unlocked higher tiers -> fire ChallengeTierUnlockEvent
        for (Tier candidate : snap.orderedTiers()) {
            if (candidate.order() <= current.order() || candidate.scope() != current.scope()) continue;
            if (!previouslyUnlockedHigherTiers.contains(candidate.id())
                    && isTierUnlocked(snap, candidate, owner, player)) {
                PaperRuntime.callEvent(new ChallengeTierUnlockEvent(
                        player, candidate, owner.type(), owner.scopeKey(), PaperRuntime.isCurrentThreadAsync()));
            }
        }
    }

    private void onScopeEvent(ScopeRegistry.ScopeEvent event) {
        if (modes.closed) return;
        Catalog snap = this.catalog;
        Owner owner = new Owner(event.scope(), event.scopeKey());
        switch (event.change()) {
            case JOINED -> refreshMembers(owner, event.playerId());
            case LEFT -> {
                for (Definition def : snap.defsById().values()) {
                    if (def.scope() != event.scope()) continue;
                    boolean reset = switch (def.leavePolicy()) {
                        case KEEP -> false;
                        case RESET_ALWAYS -> true;
                        case RESET_IF_INCOMPLETE -> storage.getChallenge(owner, def.id()).completionCount() == 0;
                    };
                    if (reset) {
                        storage.resetChallengeScopeAsync(event.scope(), event.scopeKey(), def.id());
                    }
                }
                refreshMembers(owner, event.playerId());
            }
            case RESET, DELETED -> {
                boolean hasKeep = false;
                var toReset = new ArrayList<String>();
                for (Definition def : snap.defsById().values()) {
                    if (def.scope() != event.scope()) continue;
                    if (def.disbandPolicy() == TeamDisbandPolicy.KEEP) hasKeep = true;
                    else toReset.add(def.id());
                }
                if (!hasKeep) {
                    storage.resetChallengeScopeAsync(event.scope(), event.scopeKey(), null);
                } else {
                    for (String id : toReset) {
                        storage.resetChallengeScopeAsync(event.scope(), event.scopeKey(), id);
                    }
                }
                refreshMembers(owner, null);
            }
        }
    }

    // ---------- Reward Batching & Helpers ----------

    private ProgressModes.PreparedRewards prepareCompletionReward(
            Player player, Definition def, Owner owner, int priorCompletions, long now
    ) {
        var plan = priorCompletions == 0 ? def.firstRewards() : def.repeatRewards();
        String seed = "chl/" + owner.type() + "/" + owner.serializedId() + "/" + def.id() + "/" + (priorCompletions + 1) + "/" + now;
        return modes.prepareRewards(player, seed, owner, plan);
    }

    private int deliverChallengeBatch(Player player, Definition def, Owner owner,
                                      List<ProgressModes.PreparedRewards> batch) {
        if (batch.isEmpty()) return 0;
        var allItems = new ArrayList<ItemStack>();
        var allDisplays = new ArrayList<RewardDisplay>();
        for (var prepared : batch) {
            if (!prepared.remaining().isEmpty()) {
                prepared.remaining().execute(modes.actions.enrich(prepared.baseContext()));
            }
            allItems.addAll(prepared.items());
            allDisplays.addAll(prepared.displays());
        }
        String title = def.title() != null && !def.title().isBlank() ? def.title() : def.id();
        return modes.deliverItemsOrQueue(player, owner, "challenge", def.id(), title, allDisplays, allItems);
    }

    private void runHook(Player player, Definition def, Owner owner, com.aether.action.ReactionPlan plan) {
        if (plan == null || plan.isEmpty()) return;
        plan.execute(modes.context(player, def.id(), owner));
    }

    private void notifyHud(Player player, Definition def, double current, double target, boolean completed) {
        String title = def.title() != null && !def.title().isBlank() ? def.title() : def.id();
        modes.hud.notifyProgress(player, new ProgressFeedbackHud.HudEntry(
                "chl:" + def.id(), "chl", def.id(), title, current, target, completed));
    }

    // ---------- Snapshots, Interest Index & Placeholders ----------

    void onPlayerLoaded(Player player) {
        rebuildPlayerState(player);
    }

    void onPlayerQuit(UUID playerId) {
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

    private void rebuildOnlineSnapshots() {
        if (Bukkit.getServer() == null) return;
        for (Player online : Bukkit.getOnlinePlayers()) {
            modes.runForPlayer(online, () -> rebuildPlayerState(online));
        }
    }

    void rebuildPlayerState(Player player) {
        UUID playerId = player.getUniqueId();
        snapshots.put(playerId, buildSnapshot(playerId, player));
        rebuildInterest(playerId, player);
    }

    private void rebuildInterest(UUID playerId, @Nullable Player player) {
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
                ChallengeState state = storage.getChallenge(owner, def.id());
                if (state.cooldownUntil() > now) continue;
                if (!def.repeatable() && state.completionCount() > 0) continue;
                if (def.maxTimes() > 0 && state.completionCount() >= def.maxTimes()) continue;
                if (!isChallengeUnlocked(snap, def, owner, player)) continue;
                bits.set(slot);
                break;
            }
        }
        playerInterest.put(playerId, bits);
    }

    private Snapshot buildSnapshot(UUID playerId, @Nullable Player online) {
        Catalog snap = this.catalog;
        long now = modes.clock.millis();
        int globalCompleted = 0;
        int globalTotal = 0;
        var ownerCounts = new HashMap<String, int[]>();
        var nodes = new HashMap<String, Snapshot.NodeMetrics>();
        var nodesByOwner = new HashMap<String, Map<String, Snapshot.NodeMetrics>>();

        for (Definition def : snap.defsById().values()) {
            if (!isEnabledIn(snap, def)) continue;
            globalTotal++;
            Owner owner = modes.owner(playerId, def.scope());
            ChallengeState state = owner == null ? ChallengeState.EMPTY : storage.getChallenge(owner, def.id());
            boolean done = state.completionCount() > 0;
            if (done) globalCompleted++;
            int[] acc = ownerCounts.computeIfAbsent(def.owner(), _ -> new int[2]);
            acc[1]++;
            if (done) acc[0]++;

            boolean unlocked = owner != null && isChallengeUnlocked(snap, def, owner, online);
            boolean canSubmit = unlocked && state.cooldownUntil() <= now
                    && (def.repeatable() || state.completionCount() == 0)
                    && (def.maxTimes() == 0 || state.completionCount() < def.maxTimes());
            var metrics = new Snapshot.NodeMetrics(def.owner(), state.completionCount(), def.maxTimes(),
                    state.cooldownUntil(), canSubmit);
            nodes.put(def.id(), metrics);
            indexAliased(nodesByOwner, def.owner(), def.id(), metrics);
        }

        var tiers = new HashMap<String, Snapshot.TierMetrics>();
        var tiersByOwner = new HashMap<String, Map<String, Snapshot.TierMetrics>>();
        for (Tier tier : snap.orderedTiers()) {
            if (!isTierEnabled(tier)) continue;
            Owner owner = modes.owner(playerId, tier.scope());
            TierView tv = buildTierView(snap, tier, owner, online);
            var tm = new Snapshot.TierMetrics(tv.completed(), tv.total(), tv.unlocked(), tv.waiverLeft());
            tiers.put(tier.id(), tm);
            indexAliased(tiersByOwner, tier.owner(), tier.id(), tm);
        }

        var frozenOwnerCounts = new HashMap<String, Snapshot.OwnerCounts>(ownerCounts.size());
        ownerCounts.forEach((k, v) -> frozenOwnerCounts.put(k, new Snapshot.OwnerCounts(v[0], v[1])));
        return new Snapshot(globalCompleted, globalTotal, Map.copyOf(frozenOwnerCounts),
                Map.copyOf(tiers), freezeNested(tiersByOwner), Map.copyOf(nodes), freezeNested(nodesByOwner));
    }

    private Snapshot snapshotFor(UUID playerId) {
        Snapshot snap = snapshots.get(playerId);
        if (snap != null) return snap;
        // Build read-only snapshot from in-memory storage (never blocks on JDBC or requires region thread!)
        return buildSnapshot(playerId, null);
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
        builder.player(prefix + "completed", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return "0";
            Snapshot snap = snapshotFor(ctx.player().getUniqueId());
            if (includeGlobal) return Integer.toString(snap.completed);
            var counts = snap.byOwner.get(ownerId);
            return counts == null ? "0" : Integer.toString(counts.completed());
        });
        builder.player(prefix + "total", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return "0";
            Snapshot snap = snapshotFor(ctx.player().getUniqueId());
            if (includeGlobal) return Integer.toString(snap.total);
            var counts = snap.byOwner.get(ownerId);
            return counts == null ? "0" : Integer.toString(counts.total());
        });
        for (String metric : List.of("completed", "total", "unlocked", "waiver_left")) {
            builder.pattern(prefix + "tier_{tier}_" + metric, CachePolicy.none(), (ctx, args) -> {
                if (ctx.player() == null) return "unlocked".equals(metric) ? "false" : "0";
                Snapshot snap = snapshotFor(ctx.player().getUniqueId());
                String tierId = args.stringAt(0);
                Snapshot.TierMetrics tm = includeGlobal
                        ? snap.tiers.get(tierId)
                        : lookupNested(snap.tiersByOwner, ownerId, tierId);
                if (tm == null) return "unlocked".equals(metric) ? "false" : "0";
                return switch (metric) {
                    case "completed" -> Integer.toString(tm.completed());
                    case "total" -> Integer.toString(tm.total());
                    case "unlocked" -> Boolean.toString(tm.unlocked());
                    case "waiver_left" -> Integer.toString(tm.waiverLeft());
                    default -> "0";
                };
            });
        }
        for (String metric : List.of("count", "max", "cooldown", "can_submit")) {
            builder.pattern(prefix + "node_{id}_" + metric, CachePolicy.none(), (ctx, args) -> {
                if (ctx.player() == null) return "can_submit".equals(metric) ? "false" : "0";
                Snapshot snap = snapshotFor(ctx.player().getUniqueId());
                String nodeId = args.stringAt(0);
                Snapshot.NodeMetrics nm = includeGlobal
                        ? snap.nodes.get(nodeId)
                        : lookupNested(snap.nodesByOwner, ownerId, nodeId);
                if (nm == null) return "can_submit".equals(metric) ? "false" : "0";
                return switch (metric) {
                    case "count" -> Integer.toString(nm.completions());
                    case "max" -> Integer.toString(nm.maxTimes());
                    case "cooldown" -> ProgressFormatting.durationShort(Math.max(0L, nm.cooldownUntil() - modes.clock.millis()));
                    case "can_submit" -> Boolean.toString(nm.canSubmit());
                    default -> "0";
                };
            });
        }
    }

    // ---------- Static Utilities ----------

    static boolean hasConsumingObjective(Definition def) {
        for (ObjectiveSpec obj : def.objectives()) {
            switch (obj.triggerId()) {
                case InteractiveTriggerChannel.SUBMIT_ITEM,
                     InteractiveTriggerChannel.SUBMIT_CURRENCY,
                     InteractiveTriggerChannel.SUBMIT_EXP -> {
                    if (!Boolean.FALSE.equals(obj.params().get("consume"))) return true;
                }
                case InteractiveTriggerChannel.NEARBY_SCAN -> {
                    if (Boolean.TRUE.equals(obj.params().get("remove-blocks"))
                            || Boolean.TRUE.equals(obj.params().get("remove-entities"))) {
                        return true;
                    }
                }
                default -> {}
            }
        }
        return false;
    }

    private boolean isEnabledIn(Catalog snap, Definition def) {
        if (!def.tierId().isEmpty()) {
            Tier tier = snap.tiersById().get(def.tierId());
            if (tier == null || !isTierEnabled(tier)) return false;
        }
        Boolean override = enabledOverrides.get(def.id());
        return override != null ? override : def.enabled();
    }

    private static boolean isLevelExpMode(Map<String, Object> params) {
        if (Boolean.TRUE.equals(params.get("levels"))) return true;
        Object mode = params.get("mode");
        if (mode == null) mode = params.get("unit");
        if (mode == null) return false;
        String s = mode.toString().trim().toLowerCase(Locale.ROOT);
        return "level".equals(s) || "levels".equals(s);
    }

    private static double sumCriteria(List<ObjectiveSpec> objectives, List<Double> criteria) {
        double sum = 0.0;
        for (int i = 0; i < objectives.size(); i++) {
            double v = i < criteria.size() ? criteria.get(i) : 0.0;
            sum += Math.min(v, objectives.get(i).target());
        }
        return sum;
    }

    private static ItemStack[] cloneContents(ItemStack[] source) {
        ItemStack[] copy = new ItemStack[source.length];
        for (int i = 0; i < source.length; i++) {
            copy[i] = source[i] == null ? null : source[i].clone();
        }
        return copy;
    }

    private static boolean takeFromArray(ItemStack[] storage, ItemMatcher matcher, int needed, boolean consume) {
        int remaining = needed;
        for (int slot = 0; slot < storage.length; slot++) {
            ItemStack item = storage[slot];
            if (!matcher.matches(item)) continue;
            int take = Math.min(remaining, item.getAmount());
            if (consume) {
                storage[slot] = take == item.getAmount() ? null : item.asQuantity(item.getAmount() - take);
            }
            remaining -= take;
            if (remaining == 0) return true;
        }
        return false;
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
                modes.host.getSLF4JLogger().warn("Failed to close ChallengeEngine handle", error);
            }
        }
        engineHandles.clear();
        packs.clear();
        packHandles.clear();
        playerInterest.clear();
        snapshots.clear();
        enabledOverrides.clear();
        catalog = Catalog.EMPTY;
    }
}
