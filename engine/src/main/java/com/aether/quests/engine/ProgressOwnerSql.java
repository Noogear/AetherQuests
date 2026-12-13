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
import com.aether.quests.engine.schema.ActiveQuestRow;
import com.aether.quests.engine.schema.ActiveQuestRowTable;
import com.aether.quests.engine.schema.ChallengeProgressRow;
import com.aether.quests.engine.schema.ChallengeProgressRowTable;
import com.aether.quests.engine.schema.ChallengeTierClaimRow;
import com.aether.quests.engine.schema.ChallengeTierClaimRowTable;
import com.aether.quests.engine.schema.PoolAssignmentRow;
import com.aether.quests.engine.schema.PoolAssignmentRowTable;
import com.aether.quests.engine.schema.QuestHistoryRow;
import com.aether.quests.engine.schema.QuestHistoryRowTable;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * APT {@code TableRepo}-driven SQL read, write-behind batch flush, and scope delete operations
 * for owner progress tables (zero hand-written dialect SQL).
 */
final class ProgressOwnerSql {

    record LoadedOwner(
            Map<String, ChallengeState> challenges,
            Map<String, TierClaimState> tierClaims,
            Map<String, ActiveQuestState> activeQuests,
            Map<String, QuestHistoryState> questHistory,
            Map<PoolCycleKey, PoolAssignmentState> poolAssignments
    ) {}

    ProgressOwnerSql() {
    }

    LoadedOwner readOwner(SqlReadSession session, Owner owner) throws SQLException {
        String type = owner.type().name();
        String id = owner.serializedId();
        var loadedChl = new HashMap<String, ChallengeState>();
        var loadedTiers = new HashMap<String, TierClaimState>();
        var loadedActive = new HashMap<String, ActiveQuestState>();
        var loadedHistory = new HashMap<String, QuestHistoryState>();
        var loadedPools = new HashMap<PoolCycleKey, PoolAssignmentState>();

        for (ChallengeProgressRow row : session.sql("""
                SELECT owner_type,owner_id,challenge_id,completion_count,last_completed_at,cooldown_until,criteria_json,version
                FROM {{chl_progress}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).list(ChallengeProgressRowTable.INSTANCE)) {
            loadedChl.put(row.challengeId(), new ChallengeState(
                    row.completionCount(), row.lastCompletedAt(), row.cooldownUntil(),
                    ProgressStorageCodecs.decodeDoubles(row.criteriaJson()), row.version()));
        }
        for (ChallengeTierClaimRow row : session.sql("""
                SELECT owner_type,owner_id,tier_id,claimed_at,claimed_by
                FROM {{chl_tier_claims}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).list(ChallengeTierClaimRowTable.INSTANCE)) {
            String by = row.claimedBy();
            loadedTiers.put(row.tierId(), new TierClaimState(
                    row.claimedAt(), by == null || by.isBlank() ? null : UUID.fromString(by)));
        }
        for (ActiveQuestRow row : session.sql("""
                SELECT owner_type,owner_id,quest_id,pool_instance_id,stage_index,criteria_json,started_at,expires_at,version
                FROM {{qst_active}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).list(ActiveQuestRowTable.INSTANCE)) {
            loadedActive.put(row.questId(), new ActiveQuestState(
                    row.poolInstanceId(), row.stageIndex(), ProgressStorageCodecs.decodeDoubles(row.criteriaJson()),
                    row.startedAt(), row.expiresAt(), row.version()));
        }
        for (QuestHistoryRow row : session.sql("""
                SELECT owner_type,owner_id,quest_id,completion_count,last_completed_at,cooldown_until,last_status
                FROM {{qst_history}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).list(QuestHistoryRowTable.INSTANCE)) {
            loadedHistory.put(row.questId(), new QuestHistoryState(
                    row.completionCount(), row.lastCompletedAt(), row.cooldownUntil(),
                    ProgressStorageCodecs.parseStatus(row.lastStatus())));
        }
        for (PoolAssignmentRow row : session.sql("""
                SELECT pool_id,cycle_key,owner_type,owner_id,quest_ids_json,generated_at
                FROM {{qst_pool_assignment}} WHERE owner_type=:type AND owner_id=:owner
                """).bind("type", type).bind("owner", id).list(PoolAssignmentRowTable.INSTANCE)) {
            loadedPools.put(new PoolCycleKey(row.poolId(), row.cycleKey()),
                    ProgressStorageCodecs.decodePoolJson(row.questIdsJson(), row.generatedAt()));
        }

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
            session.repo(ChallengeProgressRowTable.INSTANCE)
                    .deleteById(new ChallengeProgressRowTable.Key(type, id, challengeId));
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
            session.repo(ActiveQuestRowTable.INSTANCE)
                    .deleteById(new ActiveQuestRowTable.Key(type, id, questId));
            session.repo(QuestHistoryRowTable.INSTANCE)
                    .deleteById(new QuestHistoryRowTable.Key(type, id, questId));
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
        List<ChallengeProgressRow> upserts = new ArrayList<>();
        List<ChallengeProgressRowTable.Key> deletes = new ArrayList<>();
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<ChallengeState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
            if (b != null && stamped.seq() <= b.challengeResetSeq) continue;
            String type = key.owner().type().name();
            String ownerId = key.owner().serializedId();
            ChallengeState val = stamped.value();
            if (val == null) {
                deletes.add(new ChallengeProgressRowTable.Key(type, ownerId, key.id()));
            } else {
                upserts.add(new ChallengeProgressRow(type, ownerId, key.id(),
                        val.completionCount(), val.lastCompletedAt(), val.cooldownUntil(),
                        ProgressStorageCodecs.encodeDoubles(val.criteria()), val.version()));
            }
        }
        var repo = session.repo(ChallengeProgressRowTable.INSTANCE);
        if (!deletes.isEmpty()) repo.deleteBatchByIds(deletes);
        if (!upserts.isEmpty()) repo.upsertBatch(upserts);
    }

    void writeTierClaims(SqlWriteSession session, Map<EntryKey, Stamped<TierClaimState>> batch,
                         Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        List<ChallengeTierClaimRow> inserts = new ArrayList<>();
        List<ChallengeTierClaimRowTable.Key> deletes = new ArrayList<>();
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<TierClaimState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
            if (b != null && stamped.seq() <= b.challengeResetSeq) continue;
            String type = key.owner().type().name();
            String ownerId = key.owner().serializedId();
            TierClaimState val = stamped.value();
            if (val == null) {
                deletes.add(new ChallengeTierClaimRowTable.Key(type, ownerId, key.id()));
            } else {
                inserts.add(new ChallengeTierClaimRow(type, ownerId, key.id(),
                        val.claimedAt(), val.claimedBy() == null ? null : val.claimedBy().toString()));
            }
        }
        var repo = session.repo(ChallengeTierClaimRowTable.INSTANCE);
        if (!deletes.isEmpty()) repo.deleteBatchByIds(deletes);
        if (!inserts.isEmpty()) repo.insertIgnoreBatch(inserts);
    }

    void writeActiveQuests(SqlWriteSession session, Map<EntryKey, Stamped<ActiveQuestState>> batch,
                           Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        List<ActiveQuestRow> upserts = new ArrayList<>();
        List<ActiveQuestRowTable.Key> deletes = new ArrayList<>();
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<ActiveQuestState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
            if (b != null && stamped.seq() <= b.questResetSeq) continue;
            String type = key.owner().type().name();
            String ownerId = key.owner().serializedId();
            ActiveQuestState val = stamped.value();
            if (val == null) {
                deletes.add(new ActiveQuestRowTable.Key(type, ownerId, key.id()));
            } else {
                upserts.add(new ActiveQuestRow(type, ownerId, key.id(),
                        val.poolInstanceId(), val.stageIndex(),
                        ProgressStorageCodecs.encodeDoubles(val.criteria()),
                        val.startedAt(), val.expiresAt(), val.version()));
            }
        }
        var repo = session.repo(ActiveQuestRowTable.INSTANCE);
        if (!deletes.isEmpty()) repo.deleteBatchByIds(deletes);
        if (!upserts.isEmpty()) repo.upsertBatch(upserts);
    }

    void writeQuestHistory(SqlWriteSession session, Map<EntryKey, Stamped<QuestHistoryState>> batch,
                           Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        List<QuestHistoryRow> upserts = new ArrayList<>();
        List<QuestHistoryRowTable.Key> deletes = new ArrayList<>();
        for (var entry : batch.entrySet()) {
            EntryKey key = entry.getKey();
            Stamped<QuestHistoryState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
            if (b != null && stamped.seq() <= b.questResetSeq) continue;
            String type = key.owner().type().name();
            String ownerId = key.owner().serializedId();
            QuestHistoryState val = stamped.value();
            if (val == null) {
                deletes.add(new QuestHistoryRowTable.Key(type, ownerId, key.id()));
            } else {
                upserts.add(new QuestHistoryRow(type, ownerId, key.id(),
                        val.completionCount(), val.lastCompletedAt(), val.cooldownUntil(), val.lastStatus().name()));
            }
        }
        var repo = session.repo(QuestHistoryRowTable.INSTANCE);
        if (!deletes.isEmpty()) repo.deleteBatchByIds(deletes);
        if (!upserts.isEmpty()) repo.upsertBatch(upserts);
    }

    void writePoolAssignments(SqlWriteSession session, Map<PoolWriteKey, Stamped<PoolAssignmentState>> batch,
                              Function<Owner, @Nullable OwnerBucket> bucketLookup) throws SQLException {
        List<PoolAssignmentRow> upserts = new ArrayList<>();
        List<PoolAssignmentRowTable.Key> deletes = new ArrayList<>();
        for (var entry : batch.entrySet()) {
            PoolWriteKey key = entry.getKey();
            Stamped<PoolAssignmentState> stamped = entry.getValue();
            OwnerBucket b = bucketLookup.apply(key.owner());
            if (b != null && stamped.seq() <= b.questResetSeq) continue;
            String type = key.owner().type().name();
            String ownerId = key.owner().serializedId();
            PoolAssignmentState val = stamped.value();
            if (val == null) {
                deletes.add(new PoolAssignmentRowTable.Key(key.poolId(), key.cycleKey(), type, ownerId));
            } else {
                upserts.add(new PoolAssignmentRow(key.poolId(), key.cycleKey(), type, ownerId,
                        ProgressStorageCodecs.encodePoolJson(val), val.generatedAt()));
            }
        }
        var repo = session.repo(PoolAssignmentRowTable.INSTANCE);
        if (!deletes.isEmpty()) repo.deleteBatchByIds(deletes);
        if (!upserts.isEmpty()) repo.upsertBatch(upserts);
    }
}
