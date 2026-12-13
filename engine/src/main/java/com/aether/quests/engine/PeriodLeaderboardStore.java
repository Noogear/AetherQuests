package com.aether.quests.engine;

import com.aether.database.AetherDatabase;
import com.aether.database.SqlWriteSession;
import com.aether.quests.engine.schema.PeriodPointsRow;
import com.aether.quests.engine.schema.PeriodPointsRowTable;
import com.aether.trigger.scope.ScopeType;
import com.aether.trigger.state.ScopedStateStore;

import java.sql.SQLException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Period points batching and lock-free leaderboard snapshot cache extracted from {@link ProgressStorage}.
 */
final class PeriodLeaderboardStore {

    private static final int LEADERBOARD_LIMIT = 100;

    record PointKey(String periodKey, ProgressStorage.Owner owner) {}
    record PendingPoints(String displayName, long delta, long updatedAt) {}
    private record LeaderboardKey(String periodKey, ScopeType scopeType) {}

    private final AetherDatabase database;
    private final ZoneId defaultZone;

    private final ConcurrentHashMap<PointKey, PendingPoints> pendingPoints = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<LeaderboardKey, ProgressStorage.LeaderboardSnapshot> leaderboards = new ConcurrentHashMap<>();
    private final AtomicLong pointsVersion = new AtomicLong();
    private volatile long lastRefreshedPointsVersion = -1L;

    PeriodLeaderboardStore(AetherDatabase database, ZoneId defaultZone) {
        this.database = database;
        this.defaultZone = defaultZone;
    }

    void addPeriodPoints(ProgressStorage.Owner owner, String displayName, long points, long nowMillis) {
        if (points <= 0L) return;
        Objects.requireNonNull(owner, "owner");
        String safeName = ProgressStorageCodecs.sanitizeDisplayName(displayName, owner);
        for (ProgressStorage.Period period : ProgressStorage.Period.values()) {
            String periodKey = period.key(defaultZone, nowMillis);
            var key = new PointKey(periodKey, owner);
            pendingPoints.merge(key, new PendingPoints(safeName, points, nowMillis),
                    (oldVal, inc) -> new PendingPoints(
                            inc.displayName(),
                            ProgressStorageCodecs.clampAdd(oldVal.delta(), inc.delta()),
                            Math.max(oldVal.updatedAt(), inc.updatedAt())
                    ));
        }
        pointsVersion.incrementAndGet();
    }

    List<ProgressStorage.Ranking> top(ProgressStorage.Period period, ScopeType scopeType, int limit, long nowMillis) {
        if (limit <= 0) return List.of();
        var key = new LeaderboardKey(period.key(defaultZone, nowMillis), scopeType);
        var snapshot = leaderboards.getOrDefault(key, ProgressStorage.LeaderboardSnapshot.EMPTY);
        List<ProgressStorage.Ranking> list = snapshot.top();
        return list.size() <= limit ? list : list.subList(0, limit);
    }

    int rank(ProgressStorage.Period period, ScopeType scopeType, Object ownerKey, long nowMillis) {
        if (ownerKey == null) return 0;
        Object normalized = ScopedStateStore.normalizeScopeKey(scopeType, ownerKey);
        var key = new LeaderboardKey(period.key(defaultZone, nowMillis), scopeType);
        var snapshot = leaderboards.getOrDefault(key, ProgressStorage.LeaderboardSnapshot.EMPTY);
        return snapshot.ranks().getOrDefault(normalized, 0);
    }

    void removePendingForOwner(ProgressStorage.Owner owner) {
        pendingPoints.keySet().removeIf(pk -> pk.owner().equals(owner));
    }

    void markVersionChanged() {
        pointsVersion.incrementAndGet();
    }

    boolean needsRefresh() {
        return pointsVersion.get() != lastRefreshedPointsVersion;
    }

    Map<PointKey, PendingPoints> drainPendingPoints() {
        if (pendingPoints.isEmpty()) return Map.of();
        var drained = new HashMap<PointKey, PendingPoints>();
        for (PointKey key : pendingPoints.keySet()) {
            PendingPoints val = pendingPoints.remove(key);
            if (val != null) drained.put(key, val);
        }
        return drained;
    }

    void restorePoints(Map<PointKey, PendingPoints> failed) {
        failed.forEach((key, val) -> pendingPoints.merge(key, val, (existing, restored) ->
                new PendingPoints(existing.displayName(),
                        ProgressStorageCodecs.clampAdd(existing.delta(), restored.delta()),
                        Math.max(existing.updatedAt(), restored.updatedAt()))));
    }

    void writePeriodPoints(SqlWriteSession session, Map<PointKey, PendingPoints> batch) throws SQLException {
        if (batch.isEmpty()) return;
        var repo = session.repo(PeriodPointsRowTable.INSTANCE);
        List<PeriodPointsRow> upserts = new ArrayList<>(batch.size());
        for (var entry : batch.entrySet()) {
            PointKey key = entry.getKey();
            PendingPoints val = entry.getValue();
            String type = key.owner().type().name();
            String ownerId = key.owner().serializedId();
            var existing = repo.findById(new PeriodPointsRowTable.Key(key.periodKey(), type, ownerId));
            long nextPoints = existing.map(r -> ProgressStorageCodecs.clampAdd(r.points(), val.delta())).orElse(val.delta());
            upserts.add(new PeriodPointsRow(key.periodKey(), type, ownerId, val.displayName(), nextPoints, val.updatedAt()));
        }
        repo.upsertBatch(upserts);
    }

    void refreshLeaderboardsBlocking(long nowMillis) throws SQLException {
        long ver = pointsVersion.get();
        List<String> keys = List.of(
                ProgressStorage.Period.ALL.key(defaultZone, nowMillis),
                ProgressStorage.Period.WEEK.key(defaultZone, nowMillis),
                ProgressStorage.Period.MONTH.key(defaultZone, nowMillis)
        );
        List<ScopeType> scopes = List.of(ScopeType.PLAYER, ScopeType.ISLAND, ScopeType.TEAM);
        for (String periodKey : keys) {
            for (ScopeType scope : scopes) {
                var snapshot = loadLeaderboardBlocking(periodKey, scope, LEADERBOARD_LIMIT);
                leaderboards.put(new LeaderboardKey(periodKey, scope), snapshot);
            }
        }
        lastRefreshedPointsVersion = ver;
    }

    private ProgressStorage.LeaderboardSnapshot loadLeaderboardBlocking(String periodKey, ScopeType scopeType, int limit) throws SQLException {
        return database.read(session -> {
            var top = new ArrayList<ProgressStorage.Ranking>(Math.min(limit, 32));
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
                    top.add(new ProgressStorage.Ranking(scopeType, key, row.getString(2), row.getLong(3)));
                }
            });
            return new ProgressStorage.LeaderboardSnapshot(top, ranks);
        });
    }
}
