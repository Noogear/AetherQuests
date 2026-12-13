package com.aether.quests.api.event;

import com.aether.quests.api.QuestService;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

public final class QuestCompleteEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final @Nullable Player player;
    private final QuestService.Definition definition;
    private final ScopeType ownerType;
    private final Object ownerKey;
    private final int completionCount;
    private final int points;

    public QuestCompleteEvent(@Nullable Player player, QuestService.Definition definition,
                              ScopeType ownerType, Object ownerKey, int completionCount, int points) {
        this(player, definition, ownerType, ownerKey, completionCount, points, false);
    }

    public QuestCompleteEvent(@Nullable Player player, QuestService.Definition definition,
                              ScopeType ownerType, Object ownerKey, int completionCount,
                              int points, boolean isAsync) {
        super(isAsync);
        this.player = player;
        this.definition = Objects.requireNonNull(definition, "definition");
        this.ownerType = Objects.requireNonNull(ownerType, "ownerType");
        this.ownerKey = Objects.requireNonNull(ownerKey, "ownerKey");
        this.completionCount = completionCount;
        this.points = points;
    }

    public @Nullable Player player() { return player; }
    public QuestService.Definition definition() { return definition; }
    public ScopeType ownerType() { return ownerType; }
    public Object ownerKey() { return ownerKey; }
    public int completionCount() { return completionCount; }
    public int points() { return points; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
