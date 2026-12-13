package com.aether.quests.engine.schema;

import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Table;

@Table("qst_history")
public record QuestHistoryRow(
        @Id @Column(value = "owner_type", length = 16) String ownerType,
        @Id @Column(value = "owner_id", length = 64) String ownerId,
        @Id @Column(value = "quest_id", length = 128) String questId,
        @Column("completion_count") int completionCount,
        @Column("last_completed_at") long lastCompletedAt,
        @Column("cooldown_until") long cooldownUntil,
        @Column(value = "last_status", length = 16) String lastStatus
) {}
