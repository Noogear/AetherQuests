package com.aether.quests.engine.schema;

import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Table;
import com.aether.database.annotation.TextSize;

@Table("qst_active")
public record ActiveQuestRow(
        @Id @Column(value = "owner_type", length = 16) String ownerType,
        @Id @Column(value = "owner_id", length = 64) String ownerId,
        @Id @Column(value = "quest_id", length = 128) String questId,
        @Column(value = "pool_instance_id", length = 192) String poolInstanceId,
        @Column("stage_index") int stageIndex,
        @Column(value = "criteria_json", text = TextSize.NORMAL) String criteriaJson,
        @Column("started_at") long startedAt,
        @Column("expires_at") long expiresAt,
        @Column("version") long version
) {}
