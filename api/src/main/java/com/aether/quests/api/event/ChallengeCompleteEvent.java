package com.aether.quests.api.event;

import com.aether.quests.api.ChallengeService;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

public final class ChallengeCompleteEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final @Nullable Player player;
    private final ChallengeService.Definition definition;
    private final ScopeType ownerType;
    private final Object ownerKey;
    private final int completionCount;
    private final boolean firstTime;
    private final int points;

    public ChallengeCompleteEvent(@Nullable Player player, ChallengeService.Definition definition,
                                  ScopeType ownerType, Object ownerKey, int completionCount,
                                  boolean firstTime, int points) {
        this(player, definition, ownerType, ownerKey, completionCount, firstTime, points, false);
    }

    public ChallengeCompleteEvent(@Nullable Player player, ChallengeService.Definition definition,
                                  ScopeType ownerType, Object ownerKey, int completionCount,
                                  boolean firstTime, int points, boolean isAsync) {
        super(isAsync);
        this.player = player;
        this.definition = Objects.requireNonNull(definition, "definition");
        this.ownerType = Objects.requireNonNull(ownerType, "ownerType");
        this.ownerKey = Objects.requireNonNull(ownerKey, "ownerKey");
        this.completionCount = completionCount;
        this.firstTime = firstTime;
        this.points = points;
    }

    public @Nullable Player player() { return player; }
    public ChallengeService.Definition definition() { return definition; }
    public ScopeType ownerType() { return ownerType; }
    public Object ownerKey() { return ownerKey; }
    public int completionCount() { return completionCount; }
    public boolean firstTime() { return firstTime; }
    public int points() { return points; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
