package com.aether.quests.engine.schema;

import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Table;
import com.aether.database.annotation.TextSize;

@Table("chl_progress")
public record ChallengeProgressRow(
        @Id @Column(value = "owner_type", length = 16) String ownerType,
        @Id @Column(value = "owner_id", length = 64) String ownerId,
        @Id @Column(value = "challenge_id", length = 128) String challengeId,
        @Column("completion_count") int completionCount,
        @Column("last_completed_at") long lastCompletedAt,
        @Column("cooldown_until") long cooldownUntil,
        @Column(value = "criteria_json", text = TextSize.NORMAL) String criteriaJson,
        @Column("version") long version
) {}
