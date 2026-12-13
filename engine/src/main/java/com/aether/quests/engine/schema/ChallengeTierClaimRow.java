package com.aether.quests.engine.schema;

import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Table;
import org.jetbrains.annotations.Nullable;

@Table("chl_tier_claims")
public record ChallengeTierClaimRow(
        @Id @Column(value = "owner_type", length = 16) String ownerType,
        @Id @Column(value = "owner_id", length = 64) String ownerId,
        @Id @Column(value = "tier_id", length = 128) String tierId,
        @Column("claimed_at") long claimedAt,
        @Column(value = "claimed_by", length = 36) @Nullable String claimedBy
) {}
