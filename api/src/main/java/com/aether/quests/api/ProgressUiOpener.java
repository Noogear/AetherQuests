package com.aether.quests.api;

import com.aether.runtime.hub.AetherServiceHub;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

public interface ProgressUiOpener {
    String VIEW_OVERVIEW = "overview";
    String VIEW_ACHIEVEMENTS = "achievements";
    String VIEW_CHALLENGES = "challenges";
    String VIEW_QUESTS = "quests";
    String VIEW_DAILY = "daily";
    String VIEW_CLAIM_BOX = "claim_box";
    String VIEW_LEADERBOARD = "leaderboard";

    void open(Player player, String view, @Nullable String group);

    default void open(Player player, String view) {
        open(player, view, null);
    }

    void openForOwner(Player player, String view, String ownerId);

    static @Nullable ProgressUiOpener find(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        ProgressUiOpener opener = AetherServiceHub.forPlugin(owner).findEngine(ProgressUiOpener.class);
        if (opener != null) return opener;
        return owner.getServer() == null ? null : owner.getServer().getServicesManager().load(ProgressUiOpener.class);
    }
}
