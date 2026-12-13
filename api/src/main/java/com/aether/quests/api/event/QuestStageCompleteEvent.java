package com.aether.quests.api.event;

import com.aether.quests.api.QuestService;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

public final class QuestStageCompleteEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final @Nullable Player player;
    private final QuestService.Definition definition;
    private final int stageIndex;
    private final ScopeType ownerType;
    private final Object ownerKey;

    public QuestStageCompleteEvent(@Nullable Player player, QuestService.Definition definition,
                                   int stageIndex, ScopeType ownerType, Object ownerKey) {
        this(player, definition, stageIndex, ownerType, ownerKey, false);
    }

    public QuestStageCompleteEvent(@Nullable Player player, QuestService.Definition definition,
                                   int stageIndex, ScopeType ownerType, Object ownerKey, boolean isAsync) {
        super(isAsync);
        this.player = player;
        this.definition = Objects.requireNonNull(definition, "definition");
        this.stageIndex = stageIndex;
        this.ownerType = Objects.requireNonNull(ownerType, "ownerType");
        this.ownerKey = Objects.requireNonNull(ownerKey, "ownerKey");
    }

    public @Nullable Player player() { return player; }
    public QuestService.Definition definition() { return definition; }
    public int stageIndex() { return stageIndex; }
    public ScopeType ownerType() { return ownerType; }
    public Object ownerKey() { return ownerKey; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
