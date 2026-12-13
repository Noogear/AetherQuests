package com.aether.quests.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.Objects;

public final class ClaimBoxClaimEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final String entryId;
    private final String sourceType;
    private final String sourceId;

    public ClaimBoxClaimEvent(Player player, String entryId, String sourceType, String sourceId) {
        this(player, entryId, sourceType, sourceId, false);
    }

    public ClaimBoxClaimEvent(Player player, String entryId, String sourceType, String sourceId, boolean isAsync) {
        super(isAsync);
        this.player = Objects.requireNonNull(player, "player");
        this.entryId = Objects.requireNonNull(entryId, "entryId");
        this.sourceType = sourceType == null ? "" : sourceType;
        this.sourceId = sourceId == null ? "" : sourceId;
    }

    public Player player() { return player; }
    public String entryId() { return entryId; }
    public String sourceType() { return sourceType; }
    public String sourceId() { return sourceId; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
