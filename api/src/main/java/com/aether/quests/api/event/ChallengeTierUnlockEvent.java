package com.aether.quests.api.event;

import com.aether.quests.api.ChallengeService;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

public final class ChallengeTierUnlockEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final @Nullable Player player;
    private final ChallengeService.Tier tier;
    private final ScopeType ownerType;
    private final Object ownerKey;

    public ChallengeTierUnlockEvent(@Nullable Player player, ChallengeService.Tier tier,
                                    ScopeType ownerType, Object ownerKey) {
        this(player, tier, ownerType, ownerKey, false);
    }

    public ChallengeTierUnlockEvent(@Nullable Player player, ChallengeService.Tier tier,
                                    ScopeType ownerType, Object ownerKey, boolean isAsync) {
        super(isAsync);
        this.player = player;
        this.tier = Objects.requireNonNull(tier, "tier");
        this.ownerType = Objects.requireNonNull(ownerType, "ownerType");
        this.ownerKey = Objects.requireNonNull(ownerKey, "ownerKey");
    }

    public @Nullable Player player() { return player; }
    public ChallengeService.Tier tier() { return tier; }
    public ScopeType ownerType() { return ownerType; }
    public Object ownerKey() { return ownerKey; }

    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
