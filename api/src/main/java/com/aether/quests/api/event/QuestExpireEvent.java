package com.aether.quests.api.event;

import com.aether.quests.api.QuestService;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

public final class QuestExpireEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final @Nullable UUID playerId;
    private final QuestService.Definition definition;
    private final ScopeType ownerType;
    private final Object ownerKey;

    public QuestExpireEvent(@Nullable UUID playerId, QuestService.Definition definition,
                            ScopeType ownerType, Object ownerKey) {
        this(playerId, definition, ownerType, ownerKey, false);
    }

    public QuestExpireEvent(@Nullable UUID playerId, QuestService.Definition definition,
                            ScopeType ownerType, Object ownerKey, boolean isAsync) {
        super(isAsync);
        this.playerId = playerId;
        this.definition = Objects.requireNonNull(definition, "definition");
        this.ownerType = Objects.requireNonNull(ownerType, "ownerType");
        this.ownerKey = Objects.requireNonNull(ownerKey, "ownerKey");
    }

    public @Nullable UUID playerId() { return playerId; }
    public QuestService.Definition definition() { return definition; }
    public ScopeType ownerType() { return ownerType; }
    public Object ownerKey() { return ownerKey; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
