package com.aether.quests.engine;

import com.aether.database.AetherDatabase;
import com.aether.database.SchemaMigration;
import com.aether.database.SchemaMigrator;
import com.aether.quests.engine.schema.ActiveQuestRowTable;
import com.aether.quests.engine.schema.ChallengeProgressRowTable;
import com.aether.quests.engine.schema.ChallengeTierClaimRowTable;
import com.aether.quests.engine.schema.ClaimBoxRowTable;
import com.aether.quests.engine.schema.PeriodPointsRowTable;
import com.aether.quests.engine.schema.PoolAssignmentRowTable;
import com.aether.quests.engine.schema.QuestHistoryRowTable;

import java.sql.SQLException;
import java.util.List;

/**
 * Declarative APT-driven DDL migrations for {@link ProgressStorage} (zero hand-written DDL or dialect SQL).
 */
final class ProgressStorageSchema {

    private ProgressStorageSchema() {}

    static void migrate(AetherDatabase database) throws SQLException {
        SchemaMigrator.migrate(database, "aether_quests_progress", List.of(
                SchemaMigration.of(1, tx -> tx.ensureTables(
                        ChallengeProgressRowTable.INSTANCE,
                        ChallengeTierClaimRowTable.INSTANCE,
                        ActiveQuestRowTable.INSTANCE,
                        QuestHistoryRowTable.INSTANCE,
                        PoolAssignmentRowTable.INSTANCE,
                        ClaimBoxRowTable.INSTANCE,
                        PeriodPointsRowTable.INSTANCE
                ))
        ));
    }
}
