package com.aether.quests.engine;

import com.aether.advancement.delivery.RewardDisplay;
import com.aether.database.AetherDatabase;
import com.aether.database.SchemaMigration;
import com.aether.database.SchemaMigrator;
import com.aether.database.SqlDialect;
import com.aether.database.SqlWriteSession;
import com.aether.database.SqlReadSession;
import com.aether.database.WriteBehindBatcher;
import com.aether.item.InventoryOps;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.event.ClaimBoxClaimEvent;
import com.aether.quests.api.event.ClaimBoxQueueEvent;
import com.aether.runtime.PaperRuntime;
import com.aether.trigger.scope.ScopeType;
import com.aether.trigger.state.ScopedStateStore;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.IsoFields;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Non-blocking persistence layer for Challenges, Quests, Rotation Pools, Claim Box, and Period Points.
 *
 * <p>All hot reads strictly consult bounded in-memory caches/snapshots (zero blocking JDBC on entity,
 * region, command, or PlaceholderAPI threads). All SQL reads/writes/deletes execute on a single ordered
 * async IO worker so causal per-owner write/reset ordering is preserved without global tick locks.</p>
 */
public final class ProgressStorage implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ProgressStorage.class);
    private static final Gson GSON = new Gson();
    private static final int MAX_CACHED_OWNERS = 4096;
    private static final int LEADERBOARD_LIMIT = 100;

    @FunctionalInterface
    interface ItemCodec {
        byte[] serialize(ItemStack stack);

        default ItemStack deserialize(byte[] bytes) {
            return ItemStack.deserializeBytes(bytes);
        }

        static ItemCodec paper() {
            return ItemStack::serializeAsBytes;
        }
    }

    public enum Period {
        ALL,
        WEEK,
        MONTH;

        public String key(ZoneId zone, long epochMillis) {
            if (this == ALL) return "all";
            ZonedDateTime zdt = Instant.ofEpochMilli(epochMillis).atZone(zone);
            if (this == MONTH) {
                return "M-" + YearMonth.from(zdt);
            }
            int weekYear = zdt.get(IsoFields.WEEK_BASED_YEAR);
            int week = zdt.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
            return String.format("W-%04d-%02d", weekYear, week);
        }
    }

    public record Owner(ScopeType type, Object scopeKey) {
        public Owner {
            Objects.requireNonNull(type, "type");
            scopeKey = ScopedStateStore.normalizeScopeKey(type, scopeKey);
        }

        public String serializedId() {
            return ScopedStateStore.formatScopeKey(scopeKey);
        }
    }

    public record ChallengeState(
            int completionCount,
            long lastCompletedAt,
            long cooldownUntil,
            List<Double> criteria,
            long version
    ) {
        public static final ChallengeState EMPTY = new ChallengeState(0, 0L, 0L, List.of(), 0L);

        public ChallengeState {
            criteria = criteria == null ? List.of() : List.copyOf(criteria);
        }

        public ChallengeState withCriteria(List<Double> next) {
            return new ChallengeState(completionCount, lastCompletedAt, cooldownUntil, next, version + 1);
        }
    }

    public record TierClaimState(long claimedAt, @Nullable UUID claimedBy) {}

    public record ActiveQuestState(
            String poolInstanceId,
            int stageIndex,
            List<Double> criteria,
            long startedAt,
            long expiresAt,
            long version
    ) {
        public ActiveQuestState {
            poolInstanceId = poolInstanceId == null ? "" : poolInstanceId;
            criteria = criteria == null ? List.of() : List.copyOf(criteria);
        }

        public ActiveQuestState withCriteria(List<Double> next) {
            return new ActiveQuestState(poolInstanceId, stageIndex, next, startedAt, expiresAt, version + 1);
        }
    }

    public record QuestHistoryState(
            int completionCount,
            long lastCompletedAt,
            long cooldownUntil,
            QuestService.Status lastStatus
    ) {
        public static final QuestHistoryState EMPTY = new QuestHistoryState(0, 0L, 0L, QuestService.Status.AVAILABLE);

        public QuestHistoryState {
            lastStatus = lastStatus == null ? QuestService.Status.AVAILABLE : lastStatus;
        }
    }

    public record PoolCycleKey(String poolId, String cycleKey) {
        public PoolCycleKey {
            Objects.requireNonNull(poolId, "poolId");
            Objects.requireNonNull(cycleKey, "cycleKey");
        }
    }

    public record PoolAssignmentState(List<String> questIds, long generatedAt, int generation) {
        public PoolAssignmentState {
            questIds = questIds == null ? List.of() : List.copyOf(questIds);
        }
    }

    public record ClaimBoxEntry(
            String entryId,
            ScopeType ownerType,
            Object ownerKey,
            UUID recipientId,
            String sourceType,
            String sourceId,
            String titleJson,
            String displayJson,
            String payloadJson,
            long createdAt,
            long claimedAt
    ) {
        public ClaimBoxEntry {
            Objects.requireNonNull(entryId, "entryId");
            Objects.requireNonNull(ownerType, "ownerType");
            ownerKey = ScopedStateStore.normalizeScopeKey(ownerType, ownerKey);
            Objects.requireNonNull(recipientId, "recipientId");
            sourceType = sourceType == null ? "" : sourceType;
            sourceId = sourceId == null ? "" : sourceId;
            titleJson = titleJson == null ? "" : titleJson;
            displayJson = displayJson == null ? "[]" : displayJson;
            payloadJson = payloadJson == null ? "[]" : payloadJson;
        }

        public String title() {
            return decodeTitle(titleJson);
        }

        public List<RewardDisplay> displays() {
            return decodeDisplays(displayJson);
        }
    }

    public record ClaimBoxResult(int claimed, int overflow, boolean success, String reason) {
        public static ClaimBoxResult ok(int claimed, int overflow) {
            return new ClaimBoxResult(claimed, overflow, claimed > 0, claimed > 0 ? "OK" : (overflow > 0 ? "INVENTORY_FULL" : "EMPTY"));
        }

        public static ClaimBoxResult fail(String reason, int overflow) {
            return new ClaimBoxResult(0, overflow, false, reason);
        }
    }

    public record Ranking(ScopeType scopeType, Object ownerKey, String displayName, long points) {}

    public record LeaderboardSnapshot(List<Ranking> top, Map<Object, Integer> ranks) {
        public static final LeaderboardSnapshot EMPTY = new LeaderboardSnapshot(List.of(), Map.of());

        public LeaderboardSnapshot {
            top = top == null ? List.of() : List.copyOf(top);
            ranks = ranks == null ? Map.of() : Map.copyOf(ranks);
        }
    }

    private record EntryKey(Owner owner, String id) {}
    private record PoolWriteKey(Owner owner, String poolId, String cycleKey) {}
    private record PointKey(String periodKey, Owner owner) {}
    private record PendingPoints(String displayName, long delta, long updatedAt) {}
    private record LeaderboardKey(String periodKey, ScopeType scopeType) {}
    private record Stamped<V>(long seq, @Nullable V value) {}

    private static final class OwnerBucket {
        final ConcurrentHashMap<String, ChallengeState> challenges = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, TierClaimState> tierClaims = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, ActiveQuestState> activeQuests = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, QuestHistoryState> questHistory = new ConcurrentHashMap<>();
        final ConcurrentHashMap<PoolCycleKey, PoolAssignmentState> poolAssignments = new ConcurrentHashMap<>();

        final Set<String> mutatedChallenges = ConcurrentHashMap.newKeySet();
        final Set<String> mutatedTierClaims = ConcurrentHashMap.newKeySet();
        final Set<String> mutatedActiveQuests = ConcurrentHashMap.newKeySet();
        final Set<String> mutatedQuestHistory = ConcurrentHashMap.newKeySet();
        final Set<PoolCycleKey> mutatedPools = ConcurrentHashMap.newKeySet();

        final AtomicLong epoch = new AtomicLong();
        volatile boolean loaded;
        volatile long lastAccessNanos = System.nanoTime();
        volatile long challengeResetSeq;
        volatile long questResetSeq;
    }

    private final AetherDatabase database;
    private final ItemCodec itemCodec;
    private final ZoneId defaultZone;
    private final ExecutorService ioExecutor;
    private final Object[] locks = new Object[128];

    private final ProgressStorageSchema.SqlStatements sql;
    private final ClaimBoxStore claimBox;
    private final PeriodLeaderboardStore leaderboardStore;

    private final ConcurrentHashMap<Owner, OwnerBucket> owners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Owner, CompletableFuture<Void>> inFlightOwnerLoads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Owner, Long> pendingOwnerEvictions = new ConcurrentHashMap<>();

    private final WriteBehindBatcher<EntryKey, Stamped<ChallengeState>> challengeWrites = new WriteBehindBatcher<>();
    private final WriteBehindBatcher<EntryKey, Stamped<TierClaimState>> tierClaimWrites = new WriteBehindBatcher<>();
    private final WriteBehindBatcher<EntryKey, Stamped<ActiveQuestState>> activeQuestWrites = new WriteBehindBatcher<>();
    private final WriteBehindBatcher<EntryKey, Stamped<QuestHistoryState>> questHistoryWrites = new WriteBehindBatcher<>();
    private final WriteBehindBatcher<PoolWriteKey, Stamped<PoolAssignmentState>> poolAssignmentWrites = new WriteBehindBatcher<>();

    private final AtomicLong mutationSeq = new AtomicLong();
    private volatile boolean closed;

    public ProgressStorage(AetherDatabase database) throws SQLException {
        this(database, ZoneId.systemDefault(), ItemCodec.paper());
    }

    public ProgressStorage(AetherDatabase database, ZoneId defaultZone) throws SQLException {
        this(database, defaultZone, ItemCodec.paper());
    }

    ProgressStorage(AetherDatabase database, ZoneId defaultZone, ItemCodec itemCodec) throws SQLException {
        this.database = Objects.requireNonNull(database, "database");
        this.defaultZone = Objects.requireNonNull(defaultZone, "defaultZone");
        this.itemCodec = Objects.requireNonNull(itemCodec, "itemCodec");
        for (int i = 0; i < locks.length; i++) locks[i] = new Object();
        this.ioExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "aetherquests-storage-io");
            t.setDaemon(true);
            return t;
        });

        this.sql = ProgressStorageSchema.statementsFor(database.dialect());
        this.claimBox = new ClaimBoxStore(database, itemCodec, ioExecutor, this::lock, () -> closed);
        this.leaderboardStore = new PeriodLeaderboardStore(database, defaultZone, sql.pointsUpsert());

        ProgressStorageSchema.migrate(database);
    }

    public Object lock(Object key) {
        return locks[Math.floorMod(key.hashCode(), locks.length)];
    }

    public ZoneId defaultZone() {
        return defaultZone;
    }

    public ItemCodec itemCodec() {
        return itemCodec;
    }

    private OwnerBucket bucket(Owner owner) {
        OwnerBucket b = owners.computeIfAbsent(owner, _ -> new OwnerBucket());
        b.lastAccessNanos = System.nanoTime();
        pendingOwnerEvictions.remove(owner);
        return b;
    }

    public boolean isOwnerLoaded(Owner owner) {
        OwnerBucket b = owners.get(owner);
        return b != null && b.loaded;
    }

    /** Preloads all challenge/quest/pool state for {@code owner} asynchronously without blocking caller thread. */
    public CompletableFuture<Void> loadOwnerAsync(Owner owner) {
        Objects.requireNonNull(owner, "owner");
        synchronized (lock(owner)) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Progress storage closed"));
            OwnerBucket b = bucket(owner);
            if (b.loaded) return CompletableFuture.completedFuture(null);
            var active = inFlightOwnerLoads.get(owner);
            if (active != null) return active.copy();
            var result = new CompletableFuture<Void>();
            inFlightOwnerLoads.put(owner, result);
            try {
                database.readAsync(session -> readOwner(session, owner, b))
                        .whenComplete((merge, error) -> finishLoad(owner, result, inFlightOwnerLoads, merge, error));
            } catch (RuntimeException error) {
                finishLoad(owner, result, inFlightOwnerLoads, null, error);
            }
            return result.copy();
        }
    }

    private <K> void finishLoad(K key, CompletableFuture<Void> result,
                                ConcurrentHashMap<K, CompletableFuture<Void>> loads,
                                Runnable merge, Throwable error) {
        synchronized (lock(key)) {
            if (!loads.remove(key, result) || closed) {
                result.cancel(false);
                return;
            }
            if (error == null) {
                try {
                    merge.run();
                } catch (RuntimeException failure) {
                    error = failure;
                }
            }
        }
        if (error == null) result.complete(null);
        else {
            LOG.warn("Failed to preload progress for {}", key, error);
            result.completeExceptionally(error);
        }
    }

    private Runnable readOwner(SqlReadSession session, Owner owner, OwnerBucket b) throws SQLException {
        String type = owner.type().name();
        String id = owner.serializedId();
        var loadedChl = new HashMap<String, ChallengeState>();
        var loadedTiers = new HashMap<String, TierClaimState>();
        var loadedActive = new HashMap<String, ActiveQuestState>();
        var loadedHistory = new HashMap<String, QuestHistoryState>();
        var loadedPools = new HashMap<PoolCycleKey, PoolAssignmentState>();

        session.sql("""
                SELECT challenge_id,completion_count,last_completed_at,cooldown_until,criteria_json,version
                FROM {{chl_progress}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).forEach(row -> loadedChl.put(
                row.getString(1),
                new ChallengeState(row.getInt(2), row.getLong(3), row.getLong(4),
                        decodeDoubles(row.getString(5)), row.getLong(6))));
        session.sql("""
                SELECT tier_id,claimed_at,claimed_by
                FROM {{chl_tier_claims}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).forEach(row -> {
            String by = row.getString(3);
            loadedTiers.put(row.getString(1), new TierClaimState(row.getLong(2),
                    by == null || by.isBlank() ? null : UUID.fromString(by)));
        });
        session.sql("""
                SELECT quest_id,pool_instance_id,stage_index,criteria_json,started_at,expires_at,version
                FROM {{qst_active}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).forEach(row -> loadedActive.put(
                row.getString(1),
                new ActiveQuestState(row.getString(2), row.getInt(3), decodeDoubles(row.getString(4)),
                        row.getLong(5), row.getLong(6), row.getLong(7))));
        session.sql("""
                SELECT quest_id,completion_count,last_completed_at,cooldown_until,last_status
                FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).forEach(row -> loadedHistory.put(
                row.getString(1),
                new QuestHistoryState(row.getInt(2), row.getLong(3), row.getLong(4),
                        parseStatus(row.getString(5)))));
        session.sql("""
                SELECT pool_id,cycle_key,quest_ids_json,generated_at
                FROM {{qst_pool_assignment}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).forEach(row -> {
            var decoded = decodePoolJson(row.getString(3), row.getLong(4));
            loadedPools.put(new PoolCycleKey(row.getString(1), row.getString(2)), decoded);
        });

        return () -> {
            if (owners.get(owner) != b) throw new java.util.concurrent.CancellationException("Owner evicted");
            if (b.challengeResetSeq == 0) loadedChl.forEach((k, v) -> {
                if (!b.mutatedChallenges.contains(k)) b.challenges.putIfAbsent(k, v);
            });
            if (b.challengeResetSeq == 0) loadedTiers.forEach((k, v) -> {
                if (!b.mutatedTierClaims.contains(k)) b.tierClaims.putIfAbsent(k, v);
            });
            if (b.questResetSeq == 0) loadedActive.forEach((k, v) -> {
                if (!b.mutatedActiveQuests.contains(k)) b.activeQuests.putIfAbsent(k, v);
            });
            if (b.questResetSeq == 0) loadedHistory.forEach((k, v) -> {
                if (!b.mutatedQuestHistory.contains(k)) b.questHistory.putIfAbsent(k, v);
            });
            if (b.questResetSeq == 0) loadedPools.forEach((k, v) -> {
                if (!b.mutatedPools.contains(k)) b.poolAssignments.putIfAbsent(k, v);
            });
            b.loaded = true;
        };
    }

    /** Preloads all unclaimed {@code prg_claim_box} entries (no 128-row cap) asynchronously for {@code recipientId}. */
    public CompletableFuture<Void> loadPlayerClaimsAsync(UUID recipientId) {
        return claimBox.loadPlayerClaimsAsync(recipientId);
    }

    // ---------- Hot Non-Blocking Reads ----------

    public ChallengeState getChallenge(Owner owner, String challengeId) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        return b.challenges.getOrDefault(challengeId, ChallengeState.EMPTY);
    }

    public Map<String, ChallengeState> challengesSnapshot(Owner owner) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        return Map.copyOf(b.challenges);
    }

    public boolean isTierClaimed(Owner owner, String tierId) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        return b.tierClaims.containsKey(tierId);
    }

    public @Nullable ActiveQuestState getActiveQuest(Owner owner, String questId) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        return b.activeQuests.get(questId);
    }

    public Map<String, ActiveQuestState> activeQuestsSnapshot(Owner owner) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        return Map.copyOf(b.activeQuests);
    }

    public QuestHistoryState getQuestHistory(Owner owner, String questId) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        return b.questHistory.getOrDefault(questId, QuestHistoryState.EMPTY);
    }

    public Map<String, QuestHistoryState> questHistorySnapshot(Owner owner) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        return Map.copyOf(b.questHistory);
    }

    public @Nullable PoolAssignmentState getPoolAssignment(Owner owner, String poolId, String cycleKey) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        return b.poolAssignments.get(new PoolCycleKey(poolId, cycleKey));
    }

    public @Nullable PoolAssignmentState getLatestPoolAssignment(Owner owner, String poolId) {
        OwnerBucket b = bucket(owner);
        if (!b.loaded) loadOwnerAsync(owner);
        PoolAssignmentState best = null;
        for (var entry : b.poolAssignments.entrySet()) {
            if (!entry.getKey().poolId().equals(poolId)) continue;
            if (best == null || entry.getValue().generatedAt() > best.generatedAt()) {
                best = entry.getValue();
            }
        }
        return best;
    }

    public Set<Owner> cachedOwners() {
        return Set.copyOf(owners.keySet());
    }

    // ---------- Non-Blocking Mutations + Write-Behind ----------

    public void putChallenge(Owner owner, String challengeId, ChallengeState state) {
        OwnerBucket b = bucket(owner);
        long seq = mutationSeq.incrementAndGet();
        b.challenges.put(challengeId, state);
        b.mutatedChallenges.add(challengeId);
        b.epoch.incrementAndGet();
        challengeWrites.markDirty(new EntryKey(owner, challengeId), new Stamped<>(seq, state));
    }

    public void removeChallenge(Owner owner, String challengeId) {
        OwnerBucket b = bucket(owner);
        long seq = mutationSeq.incrementAndGet();
        b.challenges.remove(challengeId);
        b.mutatedChallenges.add(challengeId);
        b.epoch.incrementAndGet();
        challengeWrites.markDirty(new EntryKey(owner, challengeId), new Stamped<>(seq, null));
    }

    public boolean claimTier(Owner owner, String tierId, long claimedAt, @Nullable UUID claimedBy) {
        OwnerBucket b = bucket(owner);
        var state = new TierClaimState(claimedAt, claimedBy);
        if (b.tierClaims.putIfAbsent(tierId, state) != null) return false;
        long seq = mutationSeq.incrementAndGet();
        b.mutatedTierClaims.add(tierId);
        b.epoch.incrementAndGet();
        tierClaimWrites.markDirty(new EntryKey(owner, tierId), new Stamped<>(seq, state));
        return true;
    }

    public void putActiveQuest(Owner owner, String questId, ActiveQuestState state) {
        OwnerBucket b = bucket(owner);
        long seq = mutationSeq.incrementAndGet();
        b.activeQuests.put(questId, state);
        b.mutatedActiveQuests.add(questId);
        b.epoch.incrementAndGet();
        activeQuestWrites.markDirty(new EntryKey(owner, questId), new Stamped<>(seq, state));
    }

    public void removeActiveQuest(Owner owner, String questId) {
        OwnerBucket b = bucket(owner);
        long seq = mutationSeq.incrementAndGet();
        b.activeQuests.remove(questId);
        b.mutatedActiveQuests.add(questId);
        b.epoch.incrementAndGet();
        activeQuestWrites.markDirty(new EntryKey(owner, questId), new Stamped<>(seq, null));
    }

    public void putQuestHistory(Owner owner, String questId, QuestHistoryState state) {
        OwnerBucket b = bucket(owner);
        long seq = mutationSeq.incrementAndGet();
        b.questHistory.put(questId, state);
        b.mutatedQuestHistory.add(questId);
        b.epoch.incrementAndGet();
        questHistoryWrites.markDirty(new EntryKey(owner, questId), new Stamped<>(seq, state));
    }

    public void removeQuestHistory(Owner owner, String questId) {
        OwnerBucket b = bucket(owner);
        long seq = mutationSeq.incrementAndGet();
        b.questHistory.remove(questId);
        b.mutatedQuestHistory.add(questId);
        b.epoch.incrementAndGet();
        questHistoryWrites.markDirty(new EntryKey(owner, questId), new Stamped<>(seq, null));
    }

    public void putPoolAssignment(Owner owner, String poolId, String cycleKey, PoolAssignmentState state) {
        OwnerBucket b = bucket(owner);
        var key = new PoolCycleKey(poolId, cycleKey);
        long seq = mutationSeq.incrementAndGet();
        b.poolAssignments.put(key, state);
        b.mutatedPools.add(key);
        b.epoch.incrementAndGet();
        poolAssignmentWrites.markDirty(new PoolWriteKey(owner, poolId, cycleKey), new Stamped<>(seq, state));
    }

    // ---------- Claim Box ----------

    public ClaimBoxEntry enqueueClaim(
            ScopeType ownerType,
            Object ownerKey,
            UUID recipientId,
            String sourceType,
            String sourceId,
            @Nullable String title,
            List<RewardDisplay> displays,
            List<ItemStack> items
    ) {
        return claimBox.enqueueClaim(ownerType, ownerKey, recipientId, sourceType, sourceId, title, displays, items);
    }

    public List<ClaimBoxEntry> enqueueSplitItems(
            ScopeType ownerType,
            Object ownerKey,
            UUID recipientId,
            String sourceType,
            String sourceId,
            @Nullable String title,
            List<RewardDisplay> displays,
            List<ItemStack> items
    ) {
        return claimBox.enqueueSplitItems(ownerType, ownerKey, recipientId, sourceType, sourceId, title, displays, items);
    }

    public void enqueueClaimEntry(ClaimBoxEntry entry) {
        claimBox.enqueueClaimEntry(entry);
    }

    public List<ClaimBoxEntry> pendingClaimsSnapshot(UUID recipientId) {
        return claimBox.pendingClaimsSnapshot(recipientId);
    }

    public List<ClaimBoxEntry> pendingClaimsPage(UUID recipientId, int page, int pageSize) {
        return claimBox.pendingClaimsPage(recipientId, page, pageSize);
    }

    public int pendingClaimCount(UUID recipientId) {
        return claimBox.pendingClaimCount(recipientId);
    }

    public @Nullable ClaimBoxEntry findPendingClaim(UUID recipientId, String entryId) {
        return claimBox.findPendingClaim(recipientId, entryId);
    }

    public List<ItemStack> decodeEntryItems(ClaimBoxEntry entry) {
        return decodeItems(entry.payloadJson(), itemCodec);
    }

    public ClaimBoxResult claimEntry(Player player, String entryId) {
        return claimBox.claimEntry(player, entryId);
    }

    public ClaimBoxResult claimAll(Player player) {
        return claimBox.claimAll(player);
    }

    // ---------- Period Points & Leaderboards ----------

    public void addPeriodPoints(Owner owner, String displayName, long points) {
        addPeriodPoints(owner, displayName, points, System.currentTimeMillis());
    }

    public void addPeriodPoints(Owner owner, String displayName, long points, long nowMillis) {
        leaderboardStore.addPeriodPoints(owner, displayName, points, nowMillis);
    }

    public List<Ranking> top(Period period, ScopeType scopeType, int limit) {
        return top(period, scopeType, limit, System.currentTimeMillis());
    }

    public List<Ranking> top(Period period, ScopeType scopeType, int limit, long nowMillis) {
        return leaderboardStore.top(period, scopeType, limit, nowMillis);
    }

    public int rank(Period period, ScopeType scopeType, Object ownerKey) {
        return rank(period, scopeType, ownerKey, System.currentTimeMillis());
    }

    public int rank(Period period, ScopeType scopeType, Object ownerKey, long nowMillis) {
        return leaderboardStore.rank(period, scopeType, ownerKey, nowMillis);
    }

    public CompletableFuture<Void> refreshLeaderboardsAsync() {
        return refreshLeaderboardsAsync(System.currentTimeMillis());
    }

    public CompletableFuture<Void> refreshLeaderboardsAsync(long nowMillis) {
        if (closed) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> {
            try {
                flushBlocking();
                leaderboardStore.refreshLeaderboardsBlocking(nowMillis);
            } catch (SQLException error) {
                LOG.warn("Failed to refresh period leaderboards", error);
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    // ---------- Eviction & Async Scope Reset/Delete ----------

    public void evictOwner(Owner owner) {
        Objects.requireNonNull(owner, "owner");
        OwnerBucket b = owners.get(owner);
        if (b != null) {
            pendingOwnerEvictions.put(owner, b.epoch.get());
        }
    }

    public void evictPlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        evictOwner(new Owner(ScopeType.PLAYER, playerId));
        claimBox.evictPlayer(playerId);
    }

    public CompletableFuture<Void> resetChallengeScopeAsync(ScopeType type, Object scopeKey, @Nullable String challengeId) {
        Owner owner = new Owner(type, scopeKey);
        long resetSeq = mutationSeq.incrementAndGet();
        synchronized (lock(owner)) {
            OwnerBucket b = bucket(owner);
            if (challengeId == null) {
                b.challengeResetSeq = resetSeq;
                b.challenges.clear();
                b.tierClaims.clear();
                b.mutatedChallenges.clear();
                b.mutatedTierClaims.clear();
            } else {
                b.challenges.remove(challengeId);
                b.mutatedChallenges.add(challengeId);
                challengeWrites.markDirty(new EntryKey(owner, challengeId), new Stamped<>(resetSeq, null));
            }
            b.epoch.incrementAndGet();
        }
        if (closed) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> {
            try {
                database.transaction(session -> {
                    if (challengeId == null) {
                        session.exec("DELETE FROM {{chl_progress}} WHERE owner_type=:type AND owner_id=:owner")
                                .bind("type", owner.type().name()).bind("owner", owner.serializedId()).execute();
                        session.exec("DELETE FROM {{chl_tier_claims}} WHERE owner_type=:type AND owner_id=:owner")
                                .bind("type", owner.type().name()).bind("owner", owner.serializedId()).execute();
                    } else {
                        session.exec("DELETE FROM {{chl_progress}} WHERE owner_type=:type AND owner_id=:owner AND challenge_id=:id")
                                .bind("type", owner.type().name()).bind("owner", owner.serializedId())
                                .bind("id", challengeId).execute();
                    }
                    return null;
                });
            } catch (SQLException error) {
                LOG.warn("Failed to reset challenge scope {} ({})", owner, challengeId, error);
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    public CompletableFuture<Void> resetQuestScopeAsync(ScopeType type, Object scopeKey, @Nullable String questId) {
        Owner owner = new Owner(type, scopeKey);
        long resetSeq = mutationSeq.incrementAndGet();
        synchronized (lock(owner)) {
            OwnerBucket b = bucket(owner);
            if (questId == null) {
                b.questResetSeq = resetSeq;
                b.activeQuests.clear();
                b.questHistory.clear();
                b.poolAssignments.clear();
                b.mutatedActiveQuests.clear();
                b.mutatedQuestHistory.clear();
                b.mutatedPools.clear();
            } else {
                b.activeQuests.remove(questId);
                b.questHistory.remove(questId);
                b.mutatedActiveQuests.add(questId);
                b.mutatedQuestHistory.add(questId);
                activeQuestWrites.markDirty(new EntryKey(owner, questId), new Stamped<>(resetSeq, null));
                questHistoryWrites.markDirty(new EntryKey(owner, questId), new Stamped<>(resetSeq, null));
            }
            b.epoch.incrementAndGet();
        }
        if (closed) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> {
            try {
                database.transaction(session -> {
                    if (questId == null) {
                        session.exec("DELETE FROM {{qst_active}} WHERE owner_type=:type AND owner_id=:owner")
                                .bind("type", owner.type().name()).bind("owner", owner.serializedId()).execute();
                        session.exec("DELETE FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner")
                                .bind("type", owner.type().name()).bind("owner", owner.serializedId()).execute();
                        session.exec("DELETE FROM {{qst_pool_assignment}} WHERE owner_type=:type AND owner_id=:owner")
                                .bind("type", owner.type().name()).bind("owner", owner.serializedId()).execute();
                    } else {
                        session.exec("DELETE FROM {{qst_active}} WHERE owner_type=:type AND owner_id=:owner AND quest_id=:id")
                                .bind("type", owner.type().name()).bind("owner", owner.serializedId())
                                .bind("id", questId).execute();
                        session.exec("DELETE FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner AND quest_id=:id")
                                .bind("type", owner.type().name()).bind("owner", owner.serializedId())
                                .bind("id", questId).execute();
                    }
                    return null;
                });
            } catch (SQLException error) {
                LOG.warn("Failed to reset quest scope {} ({})", owner, questId, error);
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    public CompletableFuture<Void> deleteScopeAsync(ScopeType type, Object scopeKey) {
        Owner owner = new Owner(type, scopeKey);
        long resetSeq = mutationSeq.incrementAndGet();
        synchronized (lock(owner)) {
            OwnerBucket b = bucket(owner);
            b.challengeResetSeq = resetSeq;
            b.questResetSeq = resetSeq;
            b.challenges.clear();
            b.tierClaims.clear();
            b.activeQuests.clear();
            b.questHistory.clear();
            b.poolAssignments.clear();
            b.mutatedChallenges.clear();
            b.mutatedTierClaims.clear();
            b.mutatedActiveQuests.clear();
            b.mutatedQuestHistory.clear();
            b.mutatedPools.clear();
            b.loaded = true;
            b.epoch.incrementAndGet();
        }
        leaderboardStore.removePendingForOwner(owner);
        if (closed) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> {
            try {
                database.transaction(session -> {
                    String t = owner.type().name();
                    String id = owner.serializedId();
                    session.exec("DELETE FROM {{chl_progress}} WHERE owner_type=:type AND owner_id=:owner")
                            .bind("type", t).bind("owner", id).execute();
                    session.exec("DELETE FROM {{chl_tier_claims}} WHERE owner_type=:type AND owner_id=:owner")
                            .bind("type", t).bind("owner", id).execute();
                    session.exec("DELETE FROM {{qst_active}} WHERE owner_type=:type AND owner_id=:owner")
                            .bind("type", t).bind("owner", id).execute();
                    session.exec("DELETE FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner")
                            .bind("type", t).bind("owner", id).execute();
                    session.exec("DELETE FROM {{qst_pool_assignment}} WHERE owner_type=:type AND owner_id=:owner")
                            .bind("type", t).bind("owner", id).execute();
                    session.exec("DELETE FROM {{prg_period_points}} WHERE owner_type=:type AND owner_id=:owner")
                            .bind("type", t).bind("owner", id).execute();
                    return null;
                });
                leaderboardStore.markVersionChanged();
                leaderboardStore.refreshLeaderboardsBlocking(System.currentTimeMillis());
            } catch (SQLException error) {
                LOG.warn("Failed to delete scope {}", owner, error);
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    // ---------- Flushing & Maintenance ----------

    public CompletableFuture<Void> flushAsync() {
        if (closed) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> {
            try {
                flushBlocking();
                if (leaderboardStore.needsRefresh()) {
                    leaderboardStore.refreshLeaderboardsBlocking(System.currentTimeMillis());
                }
            } catch (SQLException error) {
                LOG.warn("Progress storage async flush failed", error);
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    /** Synchronously drains all queued async IO tasks and flushes all pending dirty writes. */
    public void flush() throws SQLException {
        CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
            try {
                flushBlocking();
                if (leaderboardStore.needsRefresh()) {
                    leaderboardStore.refreshLeaderboardsBlocking(System.currentTimeMillis());
                }
            } catch (SQLException error) {
                throw new CompletionException(error);
            }
        }, ioExecutor);
        try {
            future.join();
        } catch (CompletionException error) {
            if (error.getCause() instanceof SQLException sql) throw sql;
            if (error.getCause() instanceof RuntimeException runtime) throw runtime;
            throw error;
        }
    }

    private void flushBlocking() throws SQLException {
        var evictions = pendingOwnerEvictions.isEmpty() ? Map.<Owner, Long>of() : Map.copyOf(pendingOwnerEvictions);
        var chlBatch = challengeWrites.drainAll();
        var tierBatch = tierClaimWrites.drainAll();
        var activeBatch = activeQuestWrites.drainAll();
        var historyBatch = questHistoryWrites.drainAll();
        var poolBatch = poolAssignmentWrites.drainAll();
        var pointBatch = leaderboardStore.drainPendingPoints();

        boolean hasWrites = !chlBatch.isEmpty() || !tierBatch.isEmpty() || !activeBatch.isEmpty()
                || !historyBatch.isEmpty() || !poolBatch.isEmpty() || !pointBatch.isEmpty();

        if (hasWrites) {
            try {
                database.transaction(session -> {
                    writeChallenges(session, chlBatch);
                    writeTierClaims(session, tierBatch);
                    writeActiveQuests(session, activeBatch);
                    writeQuestHistory(session, historyBatch);
                    writePoolAssignments(session, poolBatch);
                    leaderboardStore.writePeriodPoints(session, pointBatch);
                    return null;
                });
            } catch (SQLException | RuntimeException error) {
                challengeWrites.restoreMissing(chlBatch);
                tierClaimWrites.restoreMissing(tierBatch);
                activeQuestWrites.restoreMissing(activeBatch);
                questHistoryWrites.restoreMissing(historyBatch);
                poolAssignmentWrites.restoreMissing(poolBatch);
                leaderboardStore.restorePoints(pointBatch);
                throw error;
            }
        }

        if (!evictions.isEmpty()) {
            evictions.forEach((owner, expectedEpoch) -> {
                synchronized (lock(owner)) {
                    OwnerBucket b = owners.get(owner);
                    if (b != null && b.epoch.get() == expectedEpoch && pendingOwnerEvictions.remove(owner, expectedEpoch)) {
                        inFlightOwnerLoads.remove(owner);
                        owners.remove(owner, b);
                    }
                }
            });
        }
        trimBoundedOwners();
    }

    private void trimBoundedOwners() {
        int excess = owners.size() - MAX_CACHED_OWNERS;
        if (excess <= 0) return;
        var candidates = owners.entrySet().stream()
                .sorted(Comparator.comparingLong(e -> e.getValue().lastAccessNanos))
                .limit(excess)
                .toList();
        for (var entry : candidates) {
            Owner owner = entry.getKey();
            OwnerBucket b = entry.getValue();
            long epoch = b.epoch.get();
            synchronized (lock(owner)) {
                if (b.epoch.get() == epoch && !inFlightOwnerLoads.containsKey(owner)) {
                    owners.remove(owner, b);
                }
            }
        }
    }

    private void writeChallenges(SqlWriteSession session, Map<EntryKey, Stamped<ChallengeState>> batch) throws SQLException {
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<ChallengeState> stamped = entry.getValue();
            OwnerBucket b = owners.get(key.owner());
            if (b != null && stamped.seq() <= b.challengeResetSeq) continue;
            ChallengeState val = stamped.value();
            if (val == null) {
                session.exec("DELETE FROM {{chl_progress}} WHERE owner_type=:type AND owner_id=:owner AND challenge_id=:id")
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("id", key.id())
                        .execute();
            } else {
                session.exec(sql.chlUpsert())
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("id", key.id())
                        .bind("count", val.completionCount())
                        .bind("lastCompleted", val.lastCompletedAt())
                        .bind("cooldown", val.cooldownUntil())
                        .bind("criteria", encodeDoubles(val.criteria()))
                        .bind("version", val.version())
                        .execute();
            }
        }
    }

    private void writeTierClaims(SqlWriteSession session, Map<EntryKey, Stamped<TierClaimState>> batch) throws SQLException {
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<TierClaimState> stamped = entry.getValue();
            OwnerBucket b = owners.get(key.owner());
            if (b != null && stamped.seq() <= b.challengeResetSeq) continue;
            TierClaimState val = stamped.value();
            if (val == null) {
                session.exec("DELETE FROM {{chl_tier_claims}} WHERE owner_type=:type AND owner_id=:owner AND tier_id=:id")
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("id", key.id())
                        .execute();
            } else {
                session.exec(sql.tierInsertIgnore() + """
                         INTO {{chl_tier_claims}} (owner_type,owner_id,tier_id,claimed_at,claimed_by)
                         VALUES (:type,:owner,:id,:at,:by)
                        """)
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("id", key.id())
                        .bind("at", val.claimedAt())
                        .bind("by", val.claimedBy() == null ? null : val.claimedBy().toString())
                        .execute();
            }
        }
    }

    private void writeActiveQuests(SqlWriteSession session, Map<EntryKey, Stamped<ActiveQuestState>> batch) throws SQLException {
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<ActiveQuestState> stamped = entry.getValue();
            OwnerBucket b = owners.get(key.owner());
            if (b != null && stamped.seq() <= b.questResetSeq) continue;
            ActiveQuestState val = stamped.value();
            if (val == null) {
                session.exec("DELETE FROM {{qst_active}} WHERE owner_type=:type AND owner_id=:owner AND quest_id=:id")
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("id", key.id())
                        .execute();
            } else {
                session.exec(sql.qstActiveUpsert())
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("id", key.id())
                        .bind("poolInstance", val.poolInstanceId())
                        .bind("stage", val.stageIndex())
                        .bind("criteria", encodeDoubles(val.criteria()))
                        .bind("started", val.startedAt())
                        .bind("expires", val.expiresAt())
                        .bind("version", val.version())
                        .execute();
            }
        }
    }

    private void writeQuestHistory(SqlWriteSession session, Map<EntryKey, Stamped<QuestHistoryState>> batch) throws SQLException {
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<QuestHistoryState> stamped = entry.getValue();
            OwnerBucket b = owners.get(key.owner());
            if (b != null && stamped.seq() <= b.questResetSeq) continue;
            QuestHistoryState val = stamped.value();
            if (val == null) {
                session.exec("DELETE FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner AND quest_id=:id")
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("id", key.id())
                        .execute();
            } else {
                session.exec(sql.qstHistoryUpsert())
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("id", key.id())
                        .bind("count", val.completionCount())
                        .bind("lastCompleted", val.lastCompletedAt())
                        .bind("cooldown", val.cooldownUntil())
                        .bind("status", val.lastStatus().name())
                        .execute();
            }
        }
    }

    private void writePoolAssignments(SqlWriteSession session, Map<PoolWriteKey, Stamped<PoolAssignmentState>> batch) throws SQLException {
        for (var entry : batch.entrySet()) {
            PoolWriteKey key = entry.getKey();
            Stamped<PoolAssignmentState> stamped = entry.getValue();
            OwnerBucket b = owners.get(key.owner());
            if (b != null && stamped.seq() <= b.questResetSeq) continue;
            PoolAssignmentState val = stamped.value();
            if (val == null) {
                session.exec("""
                        DELETE FROM {{qst_pool_assignment}}
                        WHERE pool_id=:pool AND cycle_key=:cycle AND owner_type=:type AND owner_id=:owner
                        """)
                        .bind("pool", key.poolId())
                        .bind("cycle", key.cycleKey())
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .execute();
            } else {
                session.exec(sql.poolUpsert())
                        .bind("pool", key.poolId())
                        .bind("cycle", key.cycleKey())
                        .bind("type", key.owner().type().name())
                        .bind("owner", key.owner().serializedId())
                        .bind("quests", encodePoolJson(val))
                        .bind("generated", val.generatedAt())
                        .execute();
            }
        }
    }

    // ---------- JSON Encoding / Decoding Delegations ----------

    static String encodeDoubles(List<Double> values) { return ProgressStorageCodecs.encodeDoubles(values); }
    static List<Double> decodeDoubles(@Nullable String json) { return ProgressStorageCodecs.decodeDoubles(json); }
    static String encodeTitle(@Nullable String title) { return ProgressStorageCodecs.encodeTitle(title); }
    static String decodeTitle(@Nullable String json) { return ProgressStorageCodecs.decodeTitle(json); }
    static String encodeDisplays(@Nullable List<RewardDisplay> displays) { return ProgressStorageCodecs.encodeDisplays(displays); }
    static List<RewardDisplay> decodeDisplays(@Nullable String json) { return ProgressStorageCodecs.decodeDisplays(json); }
    static String encodeItems(@Nullable List<ItemStack> items, ItemCodec codec) { return ProgressStorageCodecs.encodeItems(items, codec); }
    static List<ItemStack> decodeItems(@Nullable String payloadJson) { return ProgressStorageCodecs.decodeItems(payloadJson, ItemCodec.paper()); }
    static List<ItemStack> decodeItems(@Nullable String payloadJson, ItemCodec codec) { return ProgressStorageCodecs.decodeItems(payloadJson, codec); }
    static String encodePoolJson(PoolAssignmentState state) { return ProgressStorageCodecs.encodePoolJson(state); }
    static PoolAssignmentState decodePoolJson(@Nullable String json, long generatedAt) { return ProgressStorageCodecs.decodePoolJson(json, generatedAt); }
    private static QuestService.Status parseStatus(@Nullable String raw) { return ProgressStorageCodecs.parseStatus(raw); }

    @Override
    public void close() throws SQLException {
        if (closed) return;
        closed = true;
        SQLException flushError = null;
        try {
            flush();
        } catch (SQLException error) {
            flushError = error;
        } finally {
            ioExecutor.shutdown();
            try {
                if (!ioExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    ioExecutor.shutdownNow();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                ioExecutor.shutdownNow();
            }
        }
        if (flushError != null) throw flushError;
    }
}
