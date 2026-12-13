package com.aether.quests.engine;

import com.aether.database.AetherDatabase;
import com.aether.database.SchemaMigration;
import com.aether.database.SchemaMigrator;
import com.aether.database.SqlDialect;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * DDL migrations and dialect-aware upsert SQL statements for {@link ProgressStorage}.
 */
final class ProgressStorageSchema {

    record SqlStatements(
            String tierInsertIgnore,
            String chlUpsert,
            String qstActiveUpsert,
            String qstHistoryUpsert,
            String poolUpsert,
            String pointsUpsert
    ) {}

    private ProgressStorageSchema() {}

    static SqlStatements statementsFor(SqlDialect dialect) {
        boolean mysql = dialect == SqlDialect.MYSQL || dialect == SqlDialect.MARIADB;
        String tierInsertIgnore = mysql ? "INSERT IGNORE" : "INSERT OR IGNORE";
        String chlUpsert = """
                INSERT INTO {{chl_progress}}
                    (owner_type,owner_id,challenge_id,completion_count,last_completed_at,cooldown_until,criteria_json,version)
                VALUES (:type,:owner,:id,:count,:lastCompleted,:cooldown,:criteria,:version)
                """ + upsertClause(mysql, "owner_type,owner_id,challenge_id",
                "completion_count", "last_completed_at", "cooldown_until", "criteria_json", "version");
        String qstActiveUpsert = """
                INSERT INTO {{qst_active}}
                    (owner_type,owner_id,quest_id,pool_instance_id,stage_index,criteria_json,started_at,expires_at,version)
                VALUES (:type,:owner,:id,:poolInstance,:stage,:criteria,:started,:expires,:version)
                """ + upsertClause(mysql, "owner_type,owner_id,quest_id",
                "pool_instance_id", "stage_index", "criteria_json", "started_at", "expires_at", "version");
        String qstHistoryUpsert = """
                INSERT INTO {{qst_history}}
                    (owner_type,owner_id,quest_id,completion_count,last_completed_at,cooldown_until,last_status)
                VALUES (:type,:owner,:id,:count,:lastCompleted,:cooldown,:status)
                """ + upsertClause(mysql, "owner_type,owner_id,quest_id",
                "completion_count", "last_completed_at", "cooldown_until", "last_status");
        String poolUpsert = """
                INSERT INTO {{qst_pool_assignment}}
                    (pool_id,cycle_key,owner_type,owner_id,quest_ids_json,generated_at)
                VALUES (:pool,:cycle,:type,:owner,:quests,:generated)
                """ + upsertClause(mysql, "pool_id,cycle_key,owner_type,owner_id",
                "quest_ids_json", "generated_at");
        String pointsUpsert = mysql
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
        return new SqlStatements(tierInsertIgnore, chlUpsert, qstActiveUpsert, qstHistoryUpsert, poolUpsert, pointsUpsert);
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

    static void migrate(AetherDatabase database) throws SQLException {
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
}
