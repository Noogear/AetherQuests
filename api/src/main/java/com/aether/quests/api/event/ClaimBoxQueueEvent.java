package com.aether.quests.api.event;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Objects;
import java.util.UUID;

public final class ClaimBoxQueueEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID recipientId;
    private final String entryId;
    private final String sourceType;
    private final String sourceId;

    public ClaimBoxQueueEvent(UUID recipientId, String entryId, String sourceType, String sourceId) {
        this(recipientId, entryId, sourceType, sourceId, false);
    }

    public ClaimBoxQueueEvent(UUID recipientId, String entryId, String sourceType, String sourceId, boolean isAsync) {
        super(isAsync);
        this.recipientId = Objects.requireNonNull(recipientId, "recipientId");
        this.entryId = Objects.requireNonNull(entryId, "entryId");
        this.sourceType = sourceType == null ? "" : sourceType;
        this.sourceId = sourceId == null ? "" : sourceId;
    }

    public UUID recipientId() { return recipientId; }
    public String entryId() { return entryId; }
    public String sourceType() { return sourceType; }
    public String sourceId() { return sourceId; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
