package com.aether.quests.engine.schema;

import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Index;
import com.aether.database.annotation.Table;

@Table("prg_period_points")
@Index(name = "idx_prg_period_points_rank", columns = {"period_key", "owner_type", "points", "owner_id"})
public record PeriodPointsRow(
        @Id @Column(value = "period_key", length = 24) String periodKey,
        @Id @Column(value = "owner_type", length = 16) String ownerType,
        @Id @Column(value = "owner_id", length = 64) String ownerId,
        @Column(value = "display_name", length = 96) String displayName,
        @Column("points") long points,
        @Column("updated_at") long updatedAt
) {}
