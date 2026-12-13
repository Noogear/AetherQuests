package com.aether.quests.engine;

import com.aether.database.SqlReadSession;
import com.aether.database.SqlWriteSession;
import com.aether.quests.engine.ProgressStorage.ActiveQuestState;
import com.aether.quests.engine.ProgressStorage.ChallengeState;
import com.aether.quests.engine.ProgressStorage.EntryKey;
import com.aether.quests.engine.ProgressStorage.Owner;
import com.aether.quests.engine.ProgressStorage.OwnerBucket;
import com.aether.quests.engine.ProgressStorage.PoolAssignmentState;
import com.aether.quests.engine.ProgressStorage.PoolCycleKey;
import com.aether.quests.engine.ProgressStorage.PoolWriteKey;
import com.aether.quests.engine.ProgressStorage.QuestHistoryState;
import com.aether.quests.engine.ProgressStorage.Stamped;
import com.aether.quests.engine.ProgressStorage.TierClaimState;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * SQL read, write-behind flush, and scope delete operations for owner progress tables,
 * extracted from {@link ProgressStorage}.
 */
final class ProgressOwnerSql {

    record LoadedOwner(
            Map<String, ChallengeState> challenges,
            Map<String, TierClaimState> tierClaims,
            Map<String, ActiveQuestState> activeQuests,
            Map<String, QuestHistoryState> questHistory,
            Map<PoolCycleKey, PoolAssignmentState> poolAssignments
    ) {}

    private final ProgressStorageSchema.SqlStatements sql;

    ProgressOwnerSql(ProgressStorageSchema.SqlStatements sql) {
        this.sql = sql;
    }

    LoadedOwner readOwner(SqlReadSession session, Owner owner) throws SQLException {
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
                        ProgressStorageCodecs.decodeDoubles(row.getString(5)), row.getLong(6))));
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
                new ActiveQuestState(row.getString(2), row.getInt(3),
                        ProgressStorageCodecs.decodeDoubles(row.getString(4)),
                        row.getLong(5), row.getLong(6), row.getLong(7))));
        session.sql("""
                SELECT quest_id,completion_count,last_completed_at,cooldown_until,last_status
                FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).forEach(row -> loadedHistory.put(
                row.getString(1),
                new QuestHistoryState(row.getInt(2), row.getLong(3), row.getLong(4),
                        ProgressStorageCodecs.parseStatus(row.getString(5)))));
        session.sql("""
                SELECT pool_id,cycle_key,quest_ids_json,generated_at
                FROM {{qst_pool_assignment}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).forEach(row -> {
            var decoded = ProgressStorageCodecs.decodePoolJson(row.getString(3), row.getLong(4));
            loadedPools.put(new PoolCycleKey(row.getString(1), row.getString(2)), decoded);
        });

        return new LoadedOwner(loadedChl, loadedTiers, loadedActive, loadedHistory, loadedPools);
    }

    void deleteChallengeScope(SqlWriteSession session, Owner owner, @Nullable String challengeId) throws SQLException {
        String type = owner.type().name();
        String id = owner.serializedId();
        if (challengeId == null) {
            session.exec("DELETE FROM {{chl_progress}} WHERE owner_type=:type AND owner_id=:owner")
                    .bind("type", type).bind("owner", id).execute();
            session.exec("DELETE FROM {{chl_tier_claims}} WHERE owner_type=:type AND owner_id=:owner")
                    .bind("type", type).bind("owner", id).execute();
        } else {
            session.exec("DELETE FROM {{chl_progress}} WHERE owner_type=:type AND owner_id=:owner AND challenge_id=:id")
                    .bind("type", type).bind("owner", id).bind("id", challengeId).execute();
        }
    }

    void deleteQuestScope(SqlWriteSession session, Owner owner, @Nullable String questId) throws SQLException {
        String type = owner.type().name();
        String id = owner.serializedId();
        if (questId == null) {
            session.exec("DELETE FROM {{qst_active}} WHERE owner_type=:type AND owner_id=:owner")
                    .bind("type", type).bind("owner", id).execute();
            session.exec("DELETE FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner")
                    .bind("type", type).bind("owner", id).execute();
            session.exec("DELETE FROM {{qst_pool_assignment}} WHERE owner_type=:type AND owner_id=:owner")
                    .bind("type", type).bind("owner", id).execute();
        } else {
            session.exec("DELETE FROM {{qst_active}} WHERE owner_type=:type AND owner_id=:owner AND quest_id=:id")
                    .bind("type", type).bind("owner", id).bind("id", questId).execute();
            session.exec("DELETE FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner AND quest_id=:id")
                    .bind("type", type).bind("owner", id).bind("id", questId).execute();
        }
    }

    void deleteAllForOwner(SqlWriteSession session, Owner owner) throws SQLException {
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
    }

    void writeChallenges(SqlWriteSession session, Map<EntryKey, Stamped<ChallengeState>> batch,
                         Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<ChallengeState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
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
                        .bind("criteria", ProgressStorageCodecs.encodeDoubles(val.criteria()))
                        .bind("version", val.version())
                        .execute();
            }
        }
    }

    void writeTierClaims(SqlWriteSession session, Map<EntryKey, Stamped<TierClaimState>> batch,
                         Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<TierClaimState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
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

    void writeActiveQuests(SqlWriteSession session, Map<EntryKey, Stamped<ActiveQuestState>> batch,
                           Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<ActiveQuestState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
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
                        .bind("criteria", ProgressStorageCodecs.encodeDoubles(val.criteria()))
                        .bind("started", val.startedAt())
                        .bind("expires", val.expiresAt())
                        .bind("version", val.version())
                        .execute();
            }
        }
    }

    void writeQuestHistory(SqlWriteSession session, Map<EntryKey, Stamped<QuestHistoryState>> batch,
                           Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<QuestHistoryState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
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

    void writePoolAssignments(SqlWriteSession session, Map<PoolWriteKey, Stamped<PoolAssignmentState>> batch,
                              Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        for (var entry : batch.entrySet()) {
            PoolWriteKey key = entry.getKey();
            Stamped<PoolAssignmentState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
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
                        .bind("quests", ProgressStorageCodecs.encodePoolJson(val))
                        .bind("generated", val.generatedAt())
                        .execute();
            }
        }
    }
}
