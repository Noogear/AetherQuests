package com.aether.quests.engine.schema;

import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Index;
import com.aether.database.annotation.Table;
import com.aether.database.annotation.TextSize;

@Table("prg_claim_box")
@Index(name = "idx_prg_claim_box_recipient", columns = {"recipient_uuid", "claimed_at"})
public record ClaimBoxRow(
        @Id @Column(value = "entry_id", length = 36) String entryId,
        @Column(value = "owner_type", length = 16) String ownerType,
        @Column(value = "owner_id", length = 64) String ownerId,
        @Column(value = "recipient_uuid", length = 36) String recipientUuid,
        @Column(value = "source_type", length = 24) String sourceType,
        @Column(value = "source_id", length = 128) String sourceId,
        @Column(value = "title_json", text = TextSize.NORMAL) String titleJson,
        @Column(value = "display_json", text = TextSize.NORMAL) String displayJson,
        @Column(value = "payload_json", text = TextSize.NORMAL) String payloadJson,
        @Column("created_at") long createdAt,
        @Column("claimed_at") long claimedAt
) {}
