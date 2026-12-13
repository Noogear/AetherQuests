package com.aether.quests.api.event;

import com.aether.quests.api.QuestService;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

public final class QuestCancelEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final @Nullable Player player;
    private final QuestService.Definition definition;
    private final ScopeType ownerType;
    private final Object ownerKey;

    public QuestCancelEvent(@Nullable Player player, QuestService.Definition definition,
                            ScopeType ownerType, Object ownerKey) {
        this(player, definition, ownerType, ownerKey, false);
    }

    public QuestCancelEvent(@Nullable Player player, QuestService.Definition definition,
                            ScopeType ownerType, Object ownerKey, boolean isAsync) {
        super(isAsync);
        this.player = player;
        this.definition = Objects.requireNonNull(definition, "definition");
        this.ownerType = Objects.requireNonNull(ownerType, "ownerType");
        this.ownerKey = Objects.requireNonNull(ownerKey, "ownerKey");
    }

    public @Nullable Player player() { return player; }
    public QuestService.Definition definition() { return definition; }
    public ScopeType ownerType() { return ownerType; }
    public Object ownerKey() { return ownerKey; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
