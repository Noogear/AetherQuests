package com.aether.quests.engine;

import com.aether.quests.api.QuestService.Pool;
import com.aether.quests.api.QuestService.PoolEntry;
import com.aether.quests.engine.ProgressStorage.Owner;
import com.aether.quests.engine.ProgressStorage.PoolAssignmentState;
import org.jetbrains.annotations.Nullable;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.random.RandomGenerator;

/**
 * Non-blocking in-memory quest rotation pool scheduler backed by {@link ProgressStorage} async persistence.
 * Supports cron expressions (including named weekdays/months), shorthand durations ({@code daily}/{@code weekly}/
 * {@code monthly}/{@code 12h}/{@code 7d}), weighted random draws without replacement, {@code no-repeat-last},
 * and generation-isolated {@code pool_instance_id} tracking across rerolls.
 */
public final class RotationScheduler {
    record Selection(String poolId, String cycleKey, long expiresAt, int generation, List<String> quests) {
        String poolInstanceId() {
            return poolId + ":" + cycleKey + ":" + generation;
        }
    }

    private record CycleCache(long calculatedAt, long endsAt) {}

    private static final class CompiledPool {
        final Pool pool;
        final RotationWindow window;
        final Map<String, PoolEntry> entryByQuest;
        volatile @Nullable CycleCache cycle;

        CompiledPool(Pool pool, RotationWindow window) {
            this.pool = pool;
            this.window = window;
            var map = new HashMap<String, PoolEntry>(pool.entries().size());
            for (PoolEntry entry : pool.entries()) {
                map.put(entry.questId(), entry);
            }
            this.entryByQuest = Map.copyOf(map);
        }

        long cycleEndsAt(long now) {
            CycleCache cached = cycle;
            if (cached != null && now >= cached.calculatedAt() && now < cached.endsAt()) {
                return cached.endsAt();
            }
            long next = window.nextResetAfter(now);
            cycle = new CycleCache(now, next);
            return next;
        }
    }

    private record Catalog(Map<String, CompiledPool> pools, Map<String, CompiledPool> byQuest) {
        static final Catalog EMPTY = new Catalog(Map.of(), Map.of());
    }

    private final ProgressStorage storage;
    private final ZoneId zone;
    private final ConcurrentHashMap<String, AtomicInteger> floorGenerations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastObservedCycles = new ConcurrentHashMap<>();
    private volatile Catalog catalog = Catalog.EMPTY;

    RotationScheduler(ProgressStorage storage, ZoneId zone) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    synchronized void configure(Collection<Pool> pools) {
        var byId = new HashMap<String, CompiledPool>();
        var byQuest = new HashMap<String, CompiledPool>();
        for (Pool pool : pools) {
            RotationWindow window = RotationWindow.parse(pool.schedule(), zone);
            window.nextResetAfter(System.currentTimeMillis());
            var compiled = new CompiledPool(pool, window);
            if (byId.putIfAbsent(pool.id(), compiled) != null) {
                throw new IllegalArgumentException("Duplicate rotation pool: " + pool.id());
            }
            for (PoolEntry entry : pool.entries()) {
                if (byQuest.putIfAbsent(entry.questId(), compiled) != null) {
                    throw new IllegalArgumentException("Quest belongs to multiple rotation pools: " + entry.questId());
                }
            }
        }
        this.catalog = new Catalog(Map.copyOf(byId), Map.copyOf(byQuest));
    }

    public @Nullable Pool pool(String poolId) {
        CompiledPool compiled = catalog.pools().get(poolId);
        return compiled == null ? null : compiled.pool;
    }

    public List<Pool> pools() {
        return catalog.pools().values().stream()
                .map(c -> c.pool)
                .sorted(Comparator.comparing(Pool::id))
                .toList();
    }

    public @Nullable Pool poolForQuest(String questId) {
        CompiledPool compiled = catalog.byQuest().get(questId);
        return compiled == null ? null : compiled.pool;
    }

    /** Returns {@code null} if quest is NOT governed by any rotation pool. */
    @Nullable Selection selectionForQuest(Owner owner, String questId, long now,
                                          Predicate<String> isQuestEnabled, boolean poolEnabled) {
        CompiledPool compiled = catalog.byQuest().get(questId);
        if (compiled == null) return null;
        if (!poolEnabled) {
            long endsAt = compiled.cycleEndsAt(now);
            return new Selection(compiled.pool.id(), Long.toString(endsAt), endsAt, 0, List.of());
        }
        return selection(owner, compiled, now, false, isQuestEnabled);
    }

    Selection selectionForPool(Owner owner, String poolId, long now, boolean forceReroll,
                               Predicate<String> isQuestEnabled, boolean poolEnabled) {
        CompiledPool compiled = catalog.pools().get(poolId);
        if (compiled == null) {
            return new Selection(poolId, "0", Long.MAX_VALUE, 0, List.of());
        }
        if (!poolEnabled) {
            long endsAt = compiled.cycleEndsAt(now);
            return new Selection(poolId, Long.toString(endsAt), endsAt, 0, List.of());
        }
        return selection(owner, compiled, now, forceReroll, isQuestEnabled);
    }

    long resetInMillis(String poolId, long now) {
        CompiledPool compiled = catalog.pools().get(poolId);
        if (compiled == null) return 0L;
        return Math.max(0L, compiled.cycleEndsAt(now) - now);
    }

    int bumpGlobalGeneration(String poolId) {
        return floorGenerations.computeIfAbsent(poolId, _ -> new AtomicInteger()).incrementAndGet();
    }

    /** Checks if any pool crossed into a new cycle since the previous check; returns rolled-over pool IDs. */
    List<String> detectRollovers(long now) {
        List<String> rolled = null;
        for (CompiledPool compiled : catalog.pools().values()) {
            long endsAt = compiled.cycleEndsAt(now);
            Long prev = lastObservedCycles.put(compiled.pool.id(), endsAt);
            if (prev != null && prev != endsAt) {
                if (rolled == null) rolled = new ArrayList<>();
                rolled.add(compiled.pool.id());
            }
        }
        return rolled == null ? List.of() : rolled;
    }

    private Selection selection(Owner owner, CompiledPool compiled, long now, boolean forceReroll,
                                Predicate<String> isQuestEnabled) {
        Pool pool = compiled.pool;
        long endsAt = compiled.cycleEndsAt(now);
        String cycleKey = Long.toString(endsAt);
        AtomicInteger floorCounter = floorGenerations.get(pool.id());
        int minGen = floorCounter == null ? 0 : floorCounter.get();

        synchronized (storage.lock(owner)) {
            PoolAssignmentState existing = storage.getPoolAssignment(owner, pool.id(), cycleKey);
            if (!forceReroll && existing != null && existing.generation() >= minGen) {
                var filtered = new ArrayList<String>(existing.questIds().size());
                for (String qid : existing.questIds()) {
                    if (compiled.entryByQuest.containsKey(qid) && isQuestEnabled.test(qid)) {
                        filtered.add(qid);
                    }
                }
                return new Selection(pool.id(), cycleKey, endsAt, existing.generation(), List.copyOf(filtered));
            }

            List<PoolEntry> eligible = new ArrayList<>(pool.entries().size());
            for (PoolEntry entry : pool.entries()) {
                if (isQuestEnabled.test(entry.questId())) {
                    eligible.add(entry);
                }
            }
            int nextGen = existing == null
                    ? Math.max(minGen, forceReroll ? 1 : 0)
                    : Math.max(minGen, existing.generation() + 1);
            if (eligible.isEmpty()) {
                var empty = new PoolAssignmentState(List.of(), now, nextGen);
                storage.putPoolAssignment(owner, pool.id(), cycleKey, empty);
                return new Selection(pool.id(), cycleKey, endsAt, nextGen, List.of());
            }

            Set<String> excluded = Set.of();
            if (pool.noRepeatLast()) {
                PoolAssignmentState prev = existing != null ? existing : storage.getLatestPoolAssignment(owner, pool.id());
                if (prev != null && !prev.questIds().isEmpty()) {
                    excluded = Set.copyOf(prev.questIds());
                }
            }

            int picks = Math.min(pool.drawCount(), eligible.size());
            List<String> drawn = draw(eligible, picks, excluded, ThreadLocalRandom.current());
            storage.putPoolAssignment(owner, pool.id(), cycleKey, new PoolAssignmentState(drawn, now, nextGen));
            return new Selection(pool.id(), cycleKey, endsAt, nextGen, drawn);
        }
    }

    static List<String> draw(List<PoolEntry> eligible, int picks, Set<String> excluded, RandomGenerator random) {
        if (eligible.isEmpty() || picks <= 0) return List.of();
        int target = Math.min(picks, eligible.size());
        var fresh = new ArrayList<PoolEntry>();
        var repeated = new ArrayList<PoolEntry>();
        for (PoolEntry entry : eligible) {
            if (excluded.contains(entry.questId())) {
                repeated.add(entry);
            } else {
                fresh.add(entry);
            }
        }
        fresh.sort(Comparator.comparing(PoolEntry::questId));
        repeated.sort(Comparator.comparing(PoolEntry::questId));

        var result = new ArrayList<String>(target);
        var seen = new HashSet<String>(target);
        while (result.size() < target) {
            List<PoolEntry> bucket = !fresh.isEmpty() ? fresh : repeated;
            if (bucket.isEmpty()) break;
            double totalWeight = 0.0;
            for (PoolEntry e : bucket) totalWeight += e.weight();
            double roll = random.nextDouble() * totalWeight;
            int chosen = bucket.size() - 1;
            double acc = 0.0;
            for (int i = 0; i < bucket.size(); i++) {
                acc += bucket.get(i).weight();
                if (roll < acc) {
                    chosen = i;
                    break;
                }
            }
            PoolEntry picked = bucket.remove(chosen);
            if (seen.add(picked.questId())) {
                result.add(picked.questId());
            }
        }
        return List.copyOf(result);
    }
}
