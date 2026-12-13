package com.aether.quests.engine.schema;

import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Table;
import com.aether.database.annotation.TextSize;

@Table("qst_pool_assignment")
public record PoolAssignmentRow(
        @Id @Column(value = "pool_id", length = 96) String poolId,
        @Id @Column(value = "cycle_key", length = 64) String cycleKey,
        @Id @Column(value = "owner_type", length = 16) String ownerType,
        @Id @Column(value = "owner_id", length = 64) String ownerId,
        @Column(value = "quest_ids_json", text = TextSize.NORMAL) String questIdsJson,
        @Column("generated_at") long generatedAt
) {}
