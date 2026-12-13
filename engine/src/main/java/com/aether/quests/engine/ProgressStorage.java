package com.aether.quests.engine;

import com.aether.advancement.delivery.RewardDisplay;
import com.aether.database.AetherDatabase;
import com.aether.database.SchemaMigration;
import com.aether.database.SchemaMigrator;
import com.aether.database.SqlDialect;
import com.aether.database.SqlWriteSession;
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

    private final String chlUpsert;
    private final String tierInsertIgnore;
    private final String qstActiveUpsert;
    private final String qstHistoryUpsert;
    private final String poolUpsert;
    private final String pointsUpsert;

    private final ConcurrentHashMap<Owner, OwnerBucket> owners = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Owner, CompletableFuture<Void>> inFlightOwnerLoads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Owner, Long> pendingOwnerEvictions = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<UUID, ConcurrentHashMap<String, ClaimBoxEntry>> pendingClaims = new ConcurrentHashMap<>();
    private final Set<UUID> loadedClaimRecipients = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> inFlightClaimLoads = new ConcurrentHashMap<>();
    private final Set<String> mutatedClaimIds = ConcurrentHashMap.newKeySet();
    private final Set<String> inFlightClaims = ConcurrentHashMap.newKeySet();

    private final WriteBehindBatcher<EntryKey, Stamped<ChallengeState>> challengeWrites = new WriteBehindBatcher<>();
    private final WriteBehindBatcher<EntryKey, Stamped<TierClaimState>> tierClaimWrites = new WriteBehindBatcher<>();
    private final WriteBehindBatcher<EntryKey, Stamped<ActiveQuestState>> activeQuestWrites = new WriteBehindBatcher<>();
    private final WriteBehindBatcher<EntryKey, Stamped<QuestHistoryState>> questHistoryWrites = new WriteBehindBatcher<>();
    private final WriteBehindBatcher<PoolWriteKey, Stamped<PoolAssignmentState>> poolAssignmentWrites = new WriteBehindBatcher<>();
    private final ConcurrentHashMap<PointKey, PendingPoints> pendingPoints = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<LeaderboardKey, LeaderboardSnapshot> leaderboards = new ConcurrentHashMap<>();
    private final AtomicLong mutationSeq = new AtomicLong();
    private final AtomicLong pointsVersion = new AtomicLong();
    private volatile long lastRefreshedPointsVersion = -1L;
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

        boolean mysql = database.dialect() == SqlDialect.MYSQL || database.dialect() == SqlDialect.MARIADB;
        this.tierInsertIgnore = mysql ? "INSERT IGNORE" : "INSERT OR IGNORE";
        this.chlUpsert = """
                INSERT INTO {{chl_progress}}
                    (owner_type,owner_id,challenge_id,completion_count,last_completed_at,cooldown_until,criteria_json,version)
                VALUES (:type,:owner,:id,:count,:lastCompleted,:cooldown,:criteria,:version)
                """ + upsertClause(mysql, "owner_type,owner_id,challenge_id",
                "completion_count", "last_completed_at", "cooldown_until", "criteria_json", "version");
        this.qstActiveUpsert = """
                INSERT INTO {{qst_active}}
                    (owner_type,owner_id,quest_id,pool_instance_id,stage_index,criteria_json,started_at,expires_at,version)
                VALUES (:type,:owner,:id,:poolInstance,:stage,:criteria,:started,:expires,:version)
                """ + upsertClause(mysql, "owner_type,owner_id,quest_id",
                "pool_instance_id", "stage_index", "criteria_json", "started_at", "expires_at", "version");
        this.qstHistoryUpsert = """
                INSERT INTO {{qst_history}}
                    (owner_type,owner_id,quest_id,completion_count,last_completed_at,cooldown_until,last_status)
                VALUES (:type,:owner,:id,:count,:lastCompleted,:cooldown,:status)
                """ + upsertClause(mysql, "owner_type,owner_id,quest_id",
                "completion_count", "last_completed_at", "cooldown_until", "last_status");
        this.poolUpsert = """
                INSERT INTO {{qst_pool_assignment}}
                    (pool_id,cycle_key,owner_type,owner_id,quest_ids_json,generated_at)
                VALUES (:pool,:cycle,:type,:owner,:quests,:generated)
                """ + upsertClause(mysql, "pool_id,cycle_key,owner_type,owner_id",
                "quest_ids_json", "generated_at");
        this.pointsUpsert = mysql
                ? """
                  INSERT INTO {{prg_period_points}}
                      (period_key,owner_type,owner_id,display_name,points,updated_at)
                  VALUES (:period,:type,:owner,:display,:points,:updated)
                  AS _v ON DUPLICATE KEY UPDATE
                      points=points+_v.points, display_name=_v.display_name, updated_at=_v.updated_at
                  """
                : """
                  INSERT INTO {{prg_period_points}}
                      (period_key,owner_type,owner_id,display_name,points,updated_at)
                  VALUES (:period,:type,:owner,:display,:points,:updated)
                  ON CONFLICT (period_key,owner_type,owner_id) DO UPDATE SET
                      points=points+excluded.points, display_name=excluded.display_name, updated_at=excluded.updated_at
                  """;

        migrate(database);
    }

    private static String upsertClause(boolean mysql, String primaryKeys, String... updateCols) {
        if (mysql) {
            return " AS _v ON DUPLICATE KEY UPDATE " + Arrays.stream(updateCols)
                    .map(col -> col + "=_v." + col)
                    .collect(Collectors.joining(", "));
        }
        return " ON CONFLICT (" + primaryKeys + ") DO UPDATE SET " + Arrays.stream(updateCols)
                .map(col -> col + "=excluded." + col)
                .collect(Collectors.joining(", "));
    }

    private static void migrate(AetherDatabase database) throws SQLException {
        SchemaMigrator.migrate(database, "aether_quests_progress", List.of(SchemaMigration.of(1, session -> {
            session.exec("""
                    CREATE TABLE IF NOT EXISTS {{chl_progress}} (
                        owner_type VARCHAR(16) NOT NULL,
                        owner_id VARCHAR(64) NOT NULL,
                        challenge_id VARCHAR(128) NOT NULL,
                        completion_count INT NOT NULL DEFAULT 0,
                        last_completed_at BIGINT NOT NULL DEFAULT 0,
                        cooldown_until BIGINT NOT NULL DEFAULT 0,
                        criteria_json TEXT NOT NULL,
                        version BIGINT NOT NULL DEFAULT 0,
                        PRIMARY KEY (owner_type, owner_id, challenge_id)
                    )
                    """).execute();
            session.exec("""
                    CREATE TABLE IF NOT EXISTS {{chl_tier_claims}} (
                        owner_type VARCHAR(16) NOT NULL,
                        owner_id VARCHAR(64) NOT NULL,
                        tier_id VARCHAR(128) NOT NULL,
                        claimed_at BIGINT NOT NULL DEFAULT 0,
                        claimed_by VARCHAR(36) NULL,
                        PRIMARY KEY (owner_type, owner_id, tier_id)
                    )
                    """).execute();
            session.exec("""
                    CREATE TABLE IF NOT EXISTS {{qst_active}} (
                        owner_type VARCHAR(16) NOT NULL,
                        owner_id VARCHAR(64) NOT NULL,
                        quest_id VARCHAR(128) NOT NULL,
                        pool_instance_id VARCHAR(192) NOT NULL DEFAULT '',
                        stage_index INT NOT NULL DEFAULT 0,
                        criteria_json TEXT NOT NULL,
                        started_at BIGINT NOT NULL DEFAULT 0,
                        expires_at BIGINT NOT NULL DEFAULT 0,
                        version BIGINT NOT NULL DEFAULT 0,
                        PRIMARY KEY (owner_type, owner_id, quest_id)
                    )
                    """).execute();
            session.exec("""
                    CREATE TABLE IF NOT EXISTS {{qst_history}} (
                        owner_type VARCHAR(16) NOT NULL,
                        owner_id VARCHAR(64) NOT NULL,
                        quest_id VARCHAR(128) NOT NULL,
                        completion_count INT NOT NULL DEFAULT 0,
                        last_completed_at BIGINT NOT NULL DEFAULT 0,
                        cooldown_until BIGINT NOT NULL DEFAULT 0,
                        last_status VARCHAR(16) NOT NULL DEFAULT 'AVAILABLE',
                        PRIMARY KEY (owner_type, owner_id, quest_id)
                    )
                    """).execute();
            session.exec("""
                    CREATE TABLE IF NOT EXISTS {{qst_pool_assignment}} (
                        pool_id VARCHAR(96) NOT NULL,
                        cycle_key VARCHAR(64) NOT NULL,
                        owner_type VARCHAR(16) NOT NULL,
                        owner_id VARCHAR(64) NOT NULL,
                        quest_ids_json TEXT NOT NULL,
                        generated_at BIGINT NOT NULL DEFAULT 0,
                        PRIMARY KEY (pool_id, cycle_key, owner_type, owner_id)
                    )
                    """).execute();
            session.exec("""
                    CREATE TABLE IF NOT EXISTS {{prg_claim_box}} (
                        entry_id VARCHAR(36) PRIMARY KEY,
                        owner_type VARCHAR(16) NOT NULL,
                        owner_id VARCHAR(64) NOT NULL,
                        recipient_uuid VARCHAR(36) NOT NULL,
                        source_type VARCHAR(24) NOT NULL,
                        source_id VARCHAR(128) NOT NULL,
                        title_json TEXT NOT NULL,
                        display_json TEXT NOT NULL,
                        payload_json TEXT NOT NULL,
                        created_at BIGINT NOT NULL DEFAULT 0,
                        claimed_at BIGINT NOT NULL DEFAULT 0
                    )
                    """).execute();
            String claimBoxTable = session.table("prg_claim_box");
            SchemaMigrator.ensureIndex(session.rawConnection(), session.dialect(), claimBoxTable,
                    "idx_prg_claim_box_recipient", false, "recipient_uuid", "claimed_at");

            session.exec("""
                    CREATE TABLE IF NOT EXISTS {{prg_period_points}} (
                        period_key VARCHAR(24) NOT NULL,
                        owner_type VARCHAR(16) NOT NULL,
                        owner_id VARCHAR(64) NOT NULL,
                        display_name VARCHAR(96) NOT NULL,
                        points BIGINT NOT NULL DEFAULT 0,
                        updated_at BIGINT NOT NULL DEFAULT 0,
                        PRIMARY KEY (period_key, owner_type, owner_id)
                    )
                    """).execute();
            String periodTable = session.table("prg_period_points");
            SchemaMigrator.ensureIndex(session.rawConnection(), session.dialect(), periodTable,
                    "idx_prg_period_points_rank", false, "period_key", "owner_type", "points DESC", "owner_id");
        })));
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
        OwnerBucket b = bucket(owner);
        if (b.loaded || closed) return CompletableFuture.completedFuture(null);
        return inFlightOwnerLoads.computeIfAbsent(owner, key -> CompletableFuture.runAsync(() -> {
            try {
                loadOwnerBlocking(key, b);
            } catch (SQLException error) {
                LOG.warn("Failed to preload progress for {}", key, error);
                throw new CompletionException(error);
            } finally {
                inFlightOwnerLoads.remove(key);
            }
        }, ioExecutor));
    }

    private void loadOwnerBlocking(Owner owner, OwnerBucket b) throws SQLException {
        if (b.loaded) return;
        String type = owner.type().name();
        String id = owner.serializedId();
        var loadedChl = new HashMap<String, ChallengeState>();
        var loadedTiers = new HashMap<String, TierClaimState>();
        var loadedActive = new HashMap<String, ActiveQuestState>();
        var loadedHistory = new HashMap<String, QuestHistoryState>();
        var loadedPools = new HashMap<PoolCycleKey, PoolAssignmentState>();

        database.read(session -> {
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
            return null;
        });

        synchronized (lock(owner)) {
            loadedChl.forEach((k, v) -> {
                if (!b.mutatedChallenges.contains(k)) b.challenges.putIfAbsent(k, v);
            });
            loadedTiers.forEach((k, v) -> {
                if (!b.mutatedTierClaims.contains(k)) b.tierClaims.putIfAbsent(k, v);
            });
            loadedActive.forEach((k, v) -> {
                if (!b.mutatedActiveQuests.contains(k)) b.activeQuests.putIfAbsent(k, v);
            });
            loadedHistory.forEach((k, v) -> {
                if (!b.mutatedQuestHistory.contains(k)) b.questHistory.putIfAbsent(k, v);
            });
            loadedPools.forEach((k, v) -> {
                if (!b.mutatedPools.contains(k)) b.poolAssignments.putIfAbsent(k, v);
            });
            b.loaded = true;
            b.epoch.incrementAndGet();
        }
    }

    /** Preloads all unclaimed {@code prg_claim_box} entries (no 128-row cap) asynchronously for {@code recipientId}. */
    public CompletableFuture<Void> loadPlayerClaimsAsync(UUID recipientId) {
        Objects.requireNonNull(recipientId, "recipientId");
        if (loadedClaimRecipients.contains(recipientId) || closed) {
            return CompletableFuture.completedFuture(null);
        }
        return inFlightClaimLoads.computeIfAbsent(recipientId, id -> CompletableFuture.runAsync(() -> {
            try {
                var loaded = new ArrayList<ClaimBoxEntry>();
                database.read(session -> {
                    session.sql("""
                            SELECT entry_id,owner_type,owner_id,source_type,source_id,title_json,display_json,payload_json,created_at,claimed_at
                            FROM {{prg_claim_box}}
                            WHERE recipient_uuid=:recipient AND claimed_at=0
                            ORDER BY created_at, entry_id
                            """).bind("recipient", id.toString()).forEach(row -> {
                        ScopeType ownerType = ScopeType.valueOf(row.getString(2));
                        Object ownerKey = ScopedStateStore.parseScopeKey(ownerType, row.getString(3));
                        loaded.add(new ClaimBoxEntry(
                                row.getString(1), ownerType, ownerKey, id,
                                row.getString(4), row.getString(5), row.getString(6),
                                row.getString(7), row.getString(8), row.getLong(9), row.getLong(10)
                        ));
                    });
                    return null;
                });
                synchronized (lock(id)) {
                    var map = pendingClaims.computeIfAbsent(id, _ -> new ConcurrentHashMap<>());
                    for (var entry : loaded) {
                        if (!mutatedClaimIds.contains(entry.entryId())) {
                            map.putIfAbsent(entry.entryId(), entry);
                        }
                    }
                    loadedClaimRecipients.add(id);
                }
            } catch (SQLException error) {
                LOG.warn("Failed to preload claim box for {}", id, error);
                throw new CompletionException(error);
            } finally {
                inFlightClaimLoads.remove(id);
            }
        }, ioExecutor));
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
        String entryId = UUID.randomUUID().toString();
        String titleJson = encodeTitle(title);
        String displayJson = encodeDisplays(displays);
        String payloadJson = encodeItems(items, itemCodec);
        long now = System.currentTimeMillis();
        var entry = new ClaimBoxEntry(entryId, ownerType, ownerKey, recipientId,
                sourceType, sourceId, titleJson, displayJson, payloadJson, now, 0L);
        enqueueClaimEntry(entry);
        return entry;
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
        if (items == null || items.isEmpty()) return List.of();
        var created = new ArrayList<ClaimBoxEntry>();
        long now = System.currentTimeMillis();
        String titleJson = encodeTitle(title);
        for (ItemStack item : items) {
            if (item == null || item.isEmpty()) continue;
            int maxStack = Math.max(1, item.getMaxStackSize());
            int remaining = item.getAmount();
            while (remaining > 0) {
                int qty = Math.min(remaining, maxStack);
                ItemStack piece = item.asQuantity(qty);
                List<RewardDisplay> entryDisplays = displays != null && !displays.isEmpty()
                        ? displays
                        : List.of(RewardDisplay.forItem(piece));
                var entry = new ClaimBoxEntry(
                        UUID.randomUUID().toString(), ownerType, ownerKey, recipientId,
                        sourceType, sourceId, titleJson, encodeDisplays(entryDisplays),
                        encodeItems(List.of(piece), itemCodec), now, 0L
                );
                enqueueClaimEntry(entry);
                created.add(entry);
                remaining -= qty;
            }
        }
        return List.copyOf(created);
    }

    public void enqueueClaimEntry(ClaimBoxEntry entry) {
        Objects.requireNonNull(entry, "entry");
        synchronized (lock(entry.recipientId())) {
            mutatedClaimIds.add(entry.entryId());
            pendingClaims.computeIfAbsent(entry.recipientId(), _ -> new ConcurrentHashMap<>())
                    .put(entry.entryId(), entry);
        }
        if (!closed) {
            ioExecutor.execute(() -> {
                try {
                    database.transaction(session -> session.exec("""
                            INSERT INTO {{prg_claim_box}}
                                (entry_id,owner_type,owner_id,recipient_uuid,source_type,source_id,
                                 title_json,display_json,payload_json,created_at,claimed_at)
                            VALUES (:entry,:type,:owner,:recipient,:sourceType,:sourceId,:title,:display,:payload,:created,:claimed)
                            """)
                            .bind("entry", entry.entryId())
                            .bind("type", entry.ownerType().name())
                            .bind("owner", ScopedStateStore.formatScopeKey(entry.ownerKey()))
                            .bind("recipient", entry.recipientId().toString())
                            .bind("sourceType", entry.sourceType())
                            .bind("sourceId", entry.sourceId())
                            .bind("title", entry.titleJson())
                            .bind("display", entry.displayJson())
                            .bind("payload", entry.payloadJson())
                            .bind("created", entry.createdAt())
                            .bind("claimed", entry.claimedAt())
                            .execute());
                } catch (SQLException | RuntimeException error) {
                    LOG.warn("Failed to persist claim box entry {}", entry.entryId(), error);
                }
            });
        }
        PaperRuntime.callEvent(new ClaimBoxQueueEvent(
                entry.recipientId(), entry.entryId(), entry.sourceType(), entry.sourceId(),
                PaperRuntime.isCurrentThreadAsync()));
    }

    public List<ClaimBoxEntry> pendingClaimsSnapshot(UUID recipientId) {
        if (!loadedClaimRecipients.contains(recipientId)) {
            loadPlayerClaimsAsync(recipientId);
        }
        var map = pendingClaims.get(recipientId);
        if (map == null || map.isEmpty()) return List.of();
        return map.values().stream()
                .sorted(Comparator.comparingLong(ClaimBoxEntry::createdAt).thenComparing(ClaimBoxEntry::entryId))
                .toList();
    }

    public List<ClaimBoxEntry> pendingClaimsPage(UUID recipientId, int page, int pageSize) {
        if (page < 0 || pageSize <= 0) return List.of();
        var all = pendingClaimsSnapshot(recipientId);
        int from = page * pageSize;
        if (from >= all.size()) return List.of();
        return all.subList(from, Math.min(all.size(), from + pageSize));
    }

    public int pendingClaimCount(UUID recipientId) {
        if (!loadedClaimRecipients.contains(recipientId)) {
            loadPlayerClaimsAsync(recipientId);
        }
        var map = pendingClaims.get(recipientId);
        return map == null ? 0 : map.size();
    }

    public @Nullable ClaimBoxEntry findPendingClaim(UUID recipientId, String entryId) {
        if (!loadedClaimRecipients.contains(recipientId)) {
            loadPlayerClaimsAsync(recipientId);
        }
        var map = pendingClaims.get(recipientId);
        return map == null ? null : map.get(entryId);
    }

    public List<ItemStack> decodeEntryItems(ClaimBoxEntry entry) {
        return decodeItems(entry.payloadJson(), itemCodec);
    }

    /**
     * Atomically reserves and delivers a single claim box entry on the player's entity thread with full
     * inventory rollback on failure, then flushes the conditional SQL claim marker asynchronously.
     */
    public ClaimBoxResult claimEntry(Player player, String entryId) {
        Objects.requireNonNull(player, "player");
        if (entryId == null || entryId.isBlank()) return ClaimBoxResult.fail("NOT_FOUND", 0);
        UUID playerId = player.getUniqueId();
        ClaimBoxEntry claimed;
        long now = System.currentTimeMillis();
        synchronized (lock(playerId)) {
            var map = pendingClaims.get(playerId);
            ClaimBoxEntry entry = map == null ? null : map.get(entryId);
            if (entry == null || !inFlightClaims.add(entryId)) {
                return ClaimBoxResult.fail("NOT_FOUND", 0);
            }
            try {
                if (!deliverEntryToInventory(player, entry)) {
                    return ClaimBoxResult.fail("INVENTORY_FULL", 1);
                }
                map.remove(entryId, entry);
                mutatedClaimIds.add(entryId);
                claimed = entry;
            } finally {
                inFlightClaims.remove(entryId);
            }
        }
        persistClaimedAsync(playerId, List.of(claimed.entryId()), now);
        PaperRuntime.callEvent(new ClaimBoxClaimEvent(
                player, claimed.entryId(), claimed.sourceType(), claimed.sourceId(),
                PaperRuntime.isCurrentThreadAsync()));
        return ClaimBoxResult.ok(1, 0);
    }

    /**
     * Atomically delivers as many pending claim box entries as fit into the player's inventory (past row 128),
     * with per-entry rollback on failure, flushing all claimed rows in one async SQL transaction.
     */
    public ClaimBoxResult claimAll(Player player) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        var claimedEntries = new ArrayList<ClaimBoxEntry>();
        int overflow = 0;
        long now = System.currentTimeMillis();
        synchronized (lock(playerId)) {
            var map = pendingClaims.get(playerId);
            if (map == null || map.isEmpty()) {
                return ClaimBoxResult.ok(0, 0);
            }
            var ordered = map.values().stream()
                    .sorted(Comparator.comparingLong(ClaimBoxEntry::createdAt).thenComparing(ClaimBoxEntry::entryId))
                    .toList();
            for (var entry : ordered) {
                if (!inFlightClaims.add(entry.entryId())) continue;
                try {
                    if (!deliverEntryToInventory(player, entry)) {
                        overflow++;
                        continue;
                    }
                    map.remove(entry.entryId(), entry);
                    mutatedClaimIds.add(entry.entryId());
                    claimedEntries.add(entry);
                } finally {
                    inFlightClaims.remove(entry.entryId());
                }
            }
        }
        if (!claimedEntries.isEmpty()) {
            persistClaimedAsync(playerId, claimedEntries.stream().map(ClaimBoxEntry::entryId).toList(), now);
            boolean async = PaperRuntime.isCurrentThreadAsync();
            for (var entry : claimedEntries) {
                PaperRuntime.callEvent(new ClaimBoxClaimEvent(
                        player, entry.entryId(), entry.sourceType(), entry.sourceId(), async));
            }
        }
        return ClaimBoxResult.ok(claimedEntries.size(), overflow);
    }

    private boolean deliverEntryToInventory(Player player, ClaimBoxEntry entry) {
        List<ItemStack> items = decodeItems(entry.payloadJson(), itemCodec);
        if (items.isEmpty()) return true;
        var inventory = player.getInventory();
        ItemStack[] current = inventory.getStorageContents();
        if (!InventoryOps.fits(current, inventory.getMaxStackSize(), items)) {
            return false;
        }
        ItemStack[] backup = cloneContents(current);
        boolean modified = false;
        try {
            for (ItemStack item : items) {
                if (item == null || item.isEmpty()) continue;
                modified = true;
                var leftover = inventory.addItem(item.clone());
                if (leftover != null && !leftover.isEmpty()) {
                    inventory.setStorageContents(backup);
                    return false;
                }
            }
            return true;
        } catch (RuntimeException failure) {
            if (modified) {
                inventory.setStorageContents(backup);
            }
            throw failure;
        }
    }

    private static ItemStack[] cloneContents(ItemStack[] source) {
        ItemStack[] copy = new ItemStack[source.length];
        for (int i = 0; i < source.length; i++) {
            copy[i] = source[i] == null ? null : source[i].clone();
        }
        return copy;
    }

    private void persistClaimedAsync(UUID recipientId, List<String> entryIds, long claimedAt) {
        if (closed || entryIds.isEmpty()) return;
        ioExecutor.execute(() -> {
            try {
                database.transaction(session -> {
                    for (String entryId : entryIds) {
                        session.exec("""
                                UPDATE {{prg_claim_box}} SET claimed_at=:now
                                WHERE entry_id=:entry AND recipient_uuid=:recipient AND claimed_at=0
                                """)
                                .bind("now", claimedAt)
                                .bind("entry", entryId)
                                .bind("recipient", recipientId.toString())
                                .execute();
                    }
                    return null;
                });
            } catch (SQLException | RuntimeException error) {
                LOG.warn("Failed to mark claim box entries claimed for {}", recipientId, error);
            }
        });
    }

    // ---------- Period Points & Leaderboards ----------

    public void addPeriodPoints(Owner owner, String displayName, long points) {
        addPeriodPoints(owner, displayName, points, System.currentTimeMillis());
    }

    public void addPeriodPoints(Owner owner, String displayName, long points, long nowMillis) {
        if (points <= 0L) return;
        Objects.requireNonNull(owner, "owner");
        String safeName = sanitizeDisplayName(displayName, owner);
        for (Period period : Period.values()) {
            String periodKey = period.key(defaultZone, nowMillis);
            var key = new PointKey(periodKey, owner);
            pendingPoints.merge(key, new PendingPoints(safeName, points, nowMillis),
                    (oldVal, inc) -> new PendingPoints(
                            inc.displayName(),
                            clampAdd(oldVal.delta(), inc.delta()),
                            Math.max(oldVal.updatedAt(), inc.updatedAt())
                    ));
        }
        pointsVersion.incrementAndGet();
    }

    public List<Ranking> top(Period period, ScopeType scopeType, int limit) {
        return top(period, scopeType, limit, System.currentTimeMillis());
    }

    public List<Ranking> top(Period period, ScopeType scopeType, int limit, long nowMillis) {
        if (limit <= 0) return List.of();
        var key = new LeaderboardKey(period.key(defaultZone, nowMillis), scopeType);
        var snapshot = leaderboards.getOrDefault(key, LeaderboardSnapshot.EMPTY);
        List<Ranking> list = snapshot.top();
        return list.size() <= limit ? list : list.subList(0, limit);
    }

    public int rank(Period period, ScopeType scopeType, Object ownerKey) {
        return rank(period, scopeType, ownerKey, System.currentTimeMillis());
    }

    public int rank(Period period, ScopeType scopeType, Object ownerKey, long nowMillis) {
        if (ownerKey == null) return 0;
        Object normalized = ScopedStateStore.normalizeScopeKey(scopeType, ownerKey);
        var key = new LeaderboardKey(period.key(defaultZone, nowMillis), scopeType);
        var snapshot = leaderboards.getOrDefault(key, LeaderboardSnapshot.EMPTY);
        return snapshot.ranks().getOrDefault(normalized, 0);
    }

    public CompletableFuture<Void> refreshLeaderboardsAsync() {
        return refreshLeaderboardsAsync(System.currentTimeMillis());
    }

    public CompletableFuture<Void> refreshLeaderboardsAsync(long nowMillis) {
        if (closed) return CompletableFuture.completedFuture(null);
        return CompletableFuture.runAsync(() -> {
            try {
                flushBlocking();
                refreshLeaderboardsBlocking(nowMillis);
            } catch (SQLException error) {
                LOG.warn("Failed to refresh period leaderboards", error);
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    private void refreshLeaderboardsBlocking(long nowMillis) throws SQLException {
        long ver = pointsVersion.get();
        List<String> keys = List.of(
                Period.ALL.key(defaultZone, nowMillis),
                Period.WEEK.key(defaultZone, nowMillis),
                Period.MONTH.key(defaultZone, nowMillis)
        );
        List<ScopeType> scopes = List.of(ScopeType.PLAYER, ScopeType.ISLAND, ScopeType.TEAM);
        for (String periodKey : keys) {
            for (ScopeType scope : scopes) {
                LeaderboardSnapshot snapshot = loadLeaderboardBlocking(periodKey, scope, LEADERBOARD_LIMIT);
                leaderboards.put(new LeaderboardKey(periodKey, scope), snapshot);
            }
        }
        lastRefreshedPointsVersion = ver;
    }

    private LeaderboardSnapshot loadLeaderboardBlocking(String periodKey, ScopeType scopeType, int limit) throws SQLException {
        return database.read(session -> {
            var top = new ArrayList<Ranking>(Math.min(limit, 32));
            var ranks = new HashMap<Object, Integer>();
            session.sql("""
                    SELECT owner_id,display_name,points FROM {{prg_period_points}}
                    WHERE period_key=:period AND owner_type=:type
                    ORDER BY points DESC, owner_id
                    """).bind("period", periodKey).bind("type", scopeType.name()).forEach(row -> {
                Object key = ScopedStateStore.parseScopeKey(scopeType, row.getString(1));
                int rank = ranks.size() + 1;
                ranks.put(key, rank);
                if (rank <= limit) {
                    top.add(new Ranking(scopeType, key, row.getString(2), row.getLong(3)));
                }
            });
            return new LeaderboardSnapshot(top, ranks);
        });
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
        synchronized (lock(playerId)) {
            loadedClaimRecipients.remove(playerId);
            pendingClaims.remove(playerId);
        }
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
                b.loaded = true;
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
                b.loaded = true;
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
        pendingPoints.keySet().removeIf(pk -> pk.owner().equals(owner));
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
                pointsVersion.incrementAndGet();
                refreshLeaderboardsBlocking(System.currentTimeMillis());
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
                if (pointsVersion.get() != lastRefreshedPointsVersion) {
                    refreshLeaderboardsBlocking(System.currentTimeMillis());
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
                if (pointsVersion.get() != lastRefreshedPointsVersion) {
                    refreshLeaderboardsBlocking(System.currentTimeMillis());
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
        var pointBatch = drainPendingPoints();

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
                    writePeriodPoints(session, pointBatch);
                    return null;
                });
            } catch (SQLException | RuntimeException error) {
                challengeWrites.restoreMissing(chlBatch);
                tierClaimWrites.restoreMissing(tierBatch);
                activeQuestWrites.restoreMissing(activeBatch);
                questHistoryWrites.restoreMissing(historyBatch);
                poolAssignmentWrites.restoreMissing(poolBatch);
                restorePoints(pointBatch);
                throw error;
            }
        }

        if (!evictions.isEmpty()) {
            evictions.forEach((owner, expectedEpoch) -> {
                synchronized (lock(owner)) {
                    OwnerBucket b = owners.get(owner);
                    if (b != null && b.epoch.get() == expectedEpoch && pendingOwnerEvictions.remove(owner, expectedEpoch)) {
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

    private Map<PointKey, PendingPoints> drainPendingPoints() {
        if (pendingPoints.isEmpty()) return Map.of();
        var drained = new HashMap<PointKey, PendingPoints>();
        for (PointKey key : List.copyOf(pendingPoints.keySet())) {
            PendingPoints val = pendingPoints.remove(key);
            if (val != null) drained.put(key, val);
        }
        return drained;
    }

    private void restorePoints(Map<PointKey, PendingPoints> failed) {
        failed.forEach((key, val) -> pendingPoints.merge(key, val, (existing, restored) ->
                new PendingPoints(existing.displayName(),
                        clampAdd(existing.delta(), restored.delta()),
                        Math.max(existing.updatedAt(), restored.updatedAt()))));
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
                session.exec(chlUpsert)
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
                session.exec(tierInsertIgnore + """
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
                session.exec(qstActiveUpsert)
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
                session.exec(qstHistoryUpsert)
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
                session.exec(poolUpsert)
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

    private void writePeriodPoints(SqlWriteSession session, Map<PointKey, PendingPoints> batch) throws SQLException {
        for (var entry : batch.entrySet()) {
            PointKey key = entry.getKey();
            PendingPoints val = entry.getValue();
            session.exec(pointsUpsert)
                    .bind("period", key.periodKey())
                    .bind("type", key.owner().type().name())
                    .bind("owner", key.owner().serializedId())
                    .bind("display", val.displayName())
                    .bind("points", val.delta())
                    .bind("updated", val.updatedAt())
                    .execute();
        }
    }

    // ---------- JSON Encoding / Decoding ----------

    static String encodeDoubles(List<Double> values) {
        if (values == null || values.isEmpty()) return "[]";
        var arr = new JsonArray(values.size());
        for (Double v : values) arr.add(v == null ? 0.0 : v);
        return GSON.toJson(arr);
    }

    static List<Double> decodeDoubles(@Nullable String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) return List.of();
        try {
            JsonElement elem = JsonParser.parseString(json);
            if (!elem.isJsonArray()) return List.of();
            JsonArray arr = elem.getAsJsonArray();
            if (arr.isEmpty()) return List.of();
            var list = new ArrayList<Double>(arr.size());
            for (JsonElement item : arr) {
                list.add(item.getAsDouble());
            }
            return List.copyOf(list);
        } catch (RuntimeException invalid) {
            return List.of();
        }
    }

    static String encodeTitle(@Nullable String title) {
        return title == null ? "\"\"" : GSON.toJson(title);
    }

    static String decodeTitle(@Nullable String json) {
        if (json == null || json.isBlank()) return "";
        try {
            JsonElement elem = JsonParser.parseString(json);
            return elem.isJsonPrimitive() ? elem.getAsString() : json;
        } catch (RuntimeException ignored) {
            return json;
        }
    }

    static String encodeDisplays(@Nullable List<RewardDisplay> displays) {
        if (displays == null || displays.isEmpty()) return "[]";
        var arr = new JsonArray(displays.size());
        for (var d : displays) {
            var obj = new JsonObject();
            obj.addProperty("kind", d.kind());
            obj.addProperty("key", d.key());
            obj.addProperty("summary", d.summary());
            arr.add(obj);
        }
        return GSON.toJson(arr);
    }

    static List<RewardDisplay> decodeDisplays(@Nullable String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) return List.of();
        try {
            JsonElement elem = JsonParser.parseString(json);
            if (!elem.isJsonArray()) return List.of();
            JsonArray arr = elem.getAsJsonArray();
            var list = new ArrayList<RewardDisplay>(arr.size());
            for (JsonElement item : arr) {
                if (!item.isJsonObject()) continue;
                JsonObject obj = item.getAsJsonObject();
                String kind = obj.has("kind") ? obj.get("kind").getAsString() : "";
                String key = obj.has("key") ? obj.get("key").getAsString() : "";
                String summary = obj.has("summary") ? obj.get("summary").getAsString() : "";
                list.add(new RewardDisplay(kind, key, summary));
            }
            return List.copyOf(list);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    static String encodeItems(@Nullable List<ItemStack> items, ItemCodec codec) {
        if (items == null || items.isEmpty()) return "[]";
        var arr = new JsonArray();
        for (ItemStack item : items) {
            if (item == null || item.isEmpty()) continue;
            int limit = Math.max(1, item.getMaxStackSize());
            int remaining = item.getAmount();
            while (remaining > 0) {
                int qty = Math.min(remaining, limit);
                byte[] bytes = codec.serialize(qty == item.getAmount() ? item : item.asQuantity(qty));
                arr.add(Base64.getEncoder().encodeToString(bytes));
                remaining -= qty;
            }
        }
        return GSON.toJson(arr);
    }

    static List<ItemStack> decodeItems(@Nullable String payloadJson) {
        return decodeItems(payloadJson, ItemCodec.paper());
    }

    static List<ItemStack> decodeItems(@Nullable String payloadJson, ItemCodec codec) {
        if (payloadJson == null || payloadJson.isBlank()) return List.of();
        String trimmed = payloadJson.trim();
        if ("[]".equals(trimmed)) return List.of();
        try {
            JsonElement elem = JsonParser.parseString(trimmed);
            if (!elem.isJsonArray()) return List.of();
            JsonArray arr = elem.getAsJsonArray();
            if (arr.isEmpty()) return List.of();
            var list = new ArrayList<ItemStack>(arr.size());
            for (JsonElement entry : arr) {
                if (!entry.isJsonPrimitive()) continue;
                String b64 = entry.getAsString();
                if (b64.isBlank()) continue;
                list.add(codec.deserialize(Base64.getDecoder().decode(b64)));
            }
            return List.copyOf(list);
        } catch (RuntimeException invalid) {
            LOG.warn("Failed to decode claim box items payload", invalid);
            return List.of();
        }
    }

    static String encodePoolJson(PoolAssignmentState state) {
        var obj = new JsonObject();
        obj.addProperty("generation", state.generation());
        var arr = new JsonArray(state.questIds().size());
        for (String id : state.questIds()) arr.add(id);
        obj.add("quests", arr);
        return GSON.toJson(obj);
    }

    static PoolAssignmentState decodePoolJson(@Nullable String json, long generatedAt) {
        if (json == null || json.isBlank()) return new PoolAssignmentState(List.of(), generatedAt, 0);
        try {
            JsonElement elem = JsonParser.parseString(json);
            if (elem.isJsonObject()) {
                JsonObject obj = elem.getAsJsonObject();
                int gen = obj.has("generation") ? obj.get("generation").getAsInt() : 0;
                var ids = new ArrayList<String>();
                if (obj.has("quests") && obj.get("quests").isJsonArray()) {
                    for (JsonElement q : obj.getAsJsonArray("quests")) ids.add(q.getAsString());
                }
                return new PoolAssignmentState(ids, generatedAt, gen);
            }
            if (elem.isJsonArray()) {
                var ids = new ArrayList<String>();
                for (JsonElement q : elem.getAsJsonArray()) ids.add(q.getAsString());
                return new PoolAssignmentState(ids, generatedAt, 0);
            }
        } catch (RuntimeException ignored) {
        }
        return new PoolAssignmentState(List.of(), generatedAt, 0);
    }

    private static QuestService.Status parseStatus(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return QuestService.Status.AVAILABLE;
        try {
            return QuestService.Status.valueOf(raw);
        } catch (IllegalArgumentException invalid) {
            return QuestService.Status.AVAILABLE;
        }
    }

    private static String sanitizeDisplayName(@Nullable String displayName, Owner owner) {
        String name = (displayName == null || displayName.isBlank()) ? owner.serializedId() : displayName.trim();
        return name.length() <= 96 ? name : name.substring(0, 96);
    }

    private static long clampAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) return Long.MAX_VALUE;
        return r;
    }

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
