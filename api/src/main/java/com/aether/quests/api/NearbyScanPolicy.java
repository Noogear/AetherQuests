package com.aether.quests.api;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

@FunctionalInterface
public interface NearbyScanPolicy {
    boolean allowBlock(Player player, Block block);

    default boolean allowEntity(Player player, Entity entity) {
        return allowLocation(player, entity.getLocation());
    }

    default boolean allowLocation(Player player, Location location) {
        return true;
    }

    static AutoCloseable register(Plugin owner, NearbyScanPolicy policy) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(policy, "policy");
        var services = owner.getServer().getServicesManager();
        services.register(NearbyScanPolicy.class, policy, owner, ServicePriority.Normal);
        return () -> services.unregister(NearbyScanPolicy.class, policy);
    }

    static @Nullable NearbyScanPolicy find() {
        return Bukkit.getServer() == null ? null : Bukkit.getServicesManager().load(NearbyScanPolicy.class);
    }
}
