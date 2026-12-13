package com.aether.quests.engine;

import com.aether.quests.api.NearbyScanPolicy;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class NearbyBlockScannerTest {

    private record Pos(int x, int y, int z) {}

    private static final class MockBlock {
        final Pos pos;
        final AtomicReference<Material> type;
        final boolean waterlogged;
        final Block proxy;

        MockBlock(World world, Pos pos, Material initial, boolean waterlogged) {
            this.pos = pos;
            this.type = new AtomicReference<>(initial);
            this.waterlogged = waterlogged;
            BlockData data = waterlogged
                    ? (Waterlogged) Proxy.newProxyInstance(Waterlogged.class.getClassLoader(),
                            new Class<?>[]{Waterlogged.class},
                            (_, m, _) -> "isWaterlogged".equals(m.getName()) ? Boolean.TRUE : null)
                    : (BlockData) Proxy.newProxyInstance(BlockData.class.getClassLoader(),
                            new Class<?>[]{BlockData.class}, (_, _, _) -> null);
            this.proxy = (Block) Proxy.newProxyInstance(
                    Block.class.getClassLoader(), new Class<?>[]{Block.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getType" -> type.get();
                        case "setType" -> {
                            type.set((Material) args[0]);
                            yield null;
                        }
                        case "getBlockData" -> data;
                        case "getX" -> pos.x();
                        case "getY" -> pos.y();
                        case "getZ" -> pos.z();
                        case "getWorld" -> world;
                        case "getLocation" -> new Location(world, pos.x(), pos.y(), pos.z());
                        case "hashCode" -> pos.hashCode();
                        case "equals" -> args[0] == p;
                        default -> null;
                    });
        }
    }

    private static final class MockEntity {
        final EntityType type;
        final Location loc;
        final AtomicBoolean removed = new AtomicBoolean();
        final Entity proxy;

        MockEntity(EntityType type, Location loc) {
            this.type = type;
            this.loc = loc;
            this.proxy = (Entity) Proxy.newProxyInstance(
                    Entity.class.getClassLoader(), new Class<?>[]{Entity.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getType" -> type;
                        case "getLocation" -> loc;
                        case "isDead" -> removed.get();
                        case "isValid" -> !removed.get();
                        case "remove" -> {
                            removed.set(true);
                            yield null;
                        }
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> args[0] == p;
                        default -> null;
                    });
        }
    }

    private static final class MockWorld {
        final Map<Pos, MockBlock> blocks = new HashMap<>();
        final List<Entity> entities = new ArrayList<>();
        final AtomicReference<String> biomeKey = new AtomicReference<>("minecraft:plains");
        final World proxy;

        MockWorld() {
            this.proxy = (World) Proxy.newProxyInstance(
                    World.class.getClassLoader(), new Class<?>[]{World.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getName" -> "skyworld";
                        case "getMinHeight" -> 0;
                        case "getMaxHeight" -> 16;
                        case "isChunkLoaded" -> true;
                        case "getBlockAt" -> {
                            Pos pos = new Pos((int) args[0], (int) args[1], (int) args[2]);
                            yield blocks.computeIfAbsent(pos, k -> new MockBlock((World) p, k, Material.AIR, false)).proxy;
                        }
                        case "getNearbyEntities" -> List.copyOf(entities);
                        default -> null;
                    });
        }

        MockBlock setBlock(int x, int y, int z, Material mat) {
            return setBlock(x, y, z, mat, false);
        }

        MockBlock setBlock(int x, int y, int z, Material mat, boolean waterlogged) {
            var b = new MockBlock(proxy, new Pos(x, y, z), mat, waterlogged);
            blocks.put(b.pos, b);
            return b;
        }

        MockEntity spawn(EntityType type, double x, double y, double z) {
            var e = new MockEntity(type, new Location(proxy, x, y, z));
            entities.add(e.proxy);
            return e;
        }
    }

    private static final NearbyBlockScanner.TagLookup TEST_TAGS = new NearbyBlockScanner.TagLookup() {
        @Override
        public Set<Material> blockTag(String tagSpec) {
            return switch (tagSpec) {
                case "#minecraft:planks", "#planks" -> Set.of(Material.OAK_PLANKS, Material.BIRCH_PLANKS);
                default -> Set.of();
            };
        }

        @Override
        public Set<String> fluidTagKeys(String tagSpec) {
            return switch (tagSpec) {
                case "#minecraft:water", "#water" -> Set.of("minecraft:water", "minecraft:flowing_water");
                case "#minecraft:lava", "#lava" -> Set.of("minecraft:lava", "minecraft:flowing_lava");
                default -> Set.of();
            };
        }

        @Override
        public Set<EntityType> entityTag(String tagSpec) {
            return switch (tagSpec) {
                case "#minecraft:undead", "#undead" -> Set.of(EntityType.ZOMBIE, EntityType.SKELETON);
                default -> Set.of();
            };
        }
    };

    @Test
    void preventsDoubleCountingAcrossOverlappingBlocksAndEntities() {
        var world = new MockWorld();
        var player = new TestKit.MockPlayer(UUID.randomUUID(), "Scanner", 9);
        player.location.set(new Location(world.proxy, 2, 4, 2));

        // Only ONE oak plank: must NOT satisfy BOTH minecraft:oak_planks: 1 AND #minecraft:planks: 1
        world.setBlock(2, 4, 2, Material.OAK_PLANKS);
        var blockScanner = new NearbyBlockScanner(Map.of(
                "radius", 2,
                "blocks", Map.of("minecraft:oak_planks", 1),
                "material-tags", Map.of("#minecraft:planks", 1)
        ), TEST_TAGS, () -> null, (_, _) -> world.biomeKey.get());
        assertFalse(blockScanner.matches(player.proxy));

        // Add a second plank (birch) -> now both requirements are satisfied by distinct blocks!
        world.setBlock(3, 4, 2, Material.BIRCH_PLANKS);
        assertTrue(blockScanner.matches(player.proxy));

        // Only ONE zombie: must NOT satisfy BOTH minecraft:zombie: 1 AND #minecraft:undead: 1
        world.spawn(EntityType.ZOMBIE, 2, 4, 2);
        var entityScanner = new NearbyBlockScanner(Map.of(
                "radius", 2,
                "entities", Map.of("minecraft:zombie", 1),
                "entity-tags", Map.of("#minecraft:undead", 1)
        ), TEST_TAGS, () -> null, (_, _) -> world.biomeKey.get());
        assertFalse(entityScanner.matches(player.proxy));

        world.spawn(EntityType.SKELETON, 2, 4, 2);
        assertTrue(entityScanner.matches(player.proxy));
    }

    @Test
    void fluidTagsBiomesAndAtomicRemovalOnlyOnFullPass() {
        var world = new MockWorld();
        var player = new TestKit.MockPlayer(UUID.randomUUID(), "Hydro", 9);
        player.location.set(new Location(world.proxy, 2, 4, 2));
        world.biomeKey.set("minecraft:desert");

        var composter = world.setBlock(2, 4, 2, Material.COMPOSTER);
        var waterlogged = world.setBlock(3, 4, 2, Material.OAK_STAIRS, true);
        var cow1 = world.spawn(EntityType.COW, 2, 4, 2);
        var cow2 = world.spawn(EntityType.COW, 2, 4, 2);
        // Also add a Player entity to ensure remove-entities NEVER removes a player
        world.entities.add(player.proxy);

        // Wrong biome -> fails AND removes ZERO blocks/entities
        var wrongBiomeScanner = new NearbyBlockScanner(Map.of(
                "radius", 2,
                "blocks", Map.of("minecraft:composter", 1),
                "fluid-tags", Map.of("#minecraft:water", 1),
                "entities", Map.of("minecraft:cow", 1),
                "biomes", List.of("minecraft:taiga"),
                "remove-blocks", true,
                "remove-entities", true
        ), TEST_TAGS, () -> null, (_, _) -> world.biomeKey.get());
        assertFalse(wrongBiomeScanner.matchesAndApply(player.proxy));
        assertEquals(Material.COMPOSTER, composter.type.get());
        assertFalse(cow1.removed.get());
        assertFalse(cow2.removed.get());

        // Right biome -> passes AND removes exact matched count (1 composter, 1 waterlogged block, 1 of 2 cows!)
        var fullScanner = new NearbyBlockScanner(Map.of(
                "radius", 2,
                "blocks", Map.of("minecraft:composter", 1),
                "fluid-tags", Map.of("#minecraft:water", 1),
                "entities", Map.of("minecraft:cow", 1),
                "biomes", List.of("desert"),
                "remove-blocks", true,
                "remove-entities", true
        ), TEST_TAGS, () -> null, (_, _) -> world.biomeKey.get());
        assertTrue(fullScanner.matchesAndApply(player.proxy));
        assertEquals(Material.AIR, composter.type.get());
        assertEquals(Material.AIR, waterlogged.type.get());
        assertEquals(1, (cow1.removed.get() ? 1 : 0) + (cow2.removed.get() ? 1 : 0));
    }

    @Test
    void ownIslandOnlyFailsClosedAndEnforcesBlockAndEntityPolicies() {
        var world = new MockWorld();
        var player = new TestKit.MockPlayer(UUID.randomUUID(), "Islander", 9);
        player.location.set(new Location(world.proxy, 2, 4, 2));
        world.setBlock(2, 4, 2, Material.DIAMOND_BLOCK);
        world.spawn(EntityType.SHEEP, 2, 4, 2);

        // Fail closed when NearbyScanPolicy is null
        var noPolicy = new NearbyBlockScanner(Map.of(
                "radius", 2,
                "blocks", Map.of("minecraft:diamond_block", 1),
                "own-island-only", true
        ), TEST_TAGS, () -> null, (_, _) -> world.biomeKey.get());
        assertFalse(noPolicy.matches(player.proxy));

        // Policy allows block at x<=2, denies entity at x>1
        NearbyScanPolicy policy = new NearbyScanPolicy() {
            @Override public boolean allowBlock(Player p, Block block) { return block.getX() <= 2; }
            @Override public boolean allowEntity(Player p, Entity entity) { return entity.getLocation().getBlockX() <= 1; }
        };
        var withPolicy = new NearbyBlockScanner(Map.of(
                "radius", 2,
                "blocks", Map.of("minecraft:diamond_block", 1),
                "entities", Map.of("minecraft:sheep", 1),
                "own-island-only", true
        ), TEST_TAGS, () -> policy, (_, _) -> world.biomeKey.get());
        assertFalse(withPolicy.matches(player.proxy)); // entity at x=2 rejected by allowEntity!

        world.spawn(EntityType.SHEEP, 1, 4, 2); // entity at x=1 allowed!
        assertTrue(withPolicy.matches(player.proxy));
    }
}
