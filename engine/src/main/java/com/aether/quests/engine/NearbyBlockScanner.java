package com.aether.quests.engine;

import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.item.CompiledItemMatcher;
import com.aether.item.ItemMatcher;
import com.aether.item.RegistryKeys;
import com.aether.quests.api.NearbyScanPolicy;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.tag.TagKey;
import org.bukkit.Bukkit;
import org.bukkit.Fluid;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Folia-safe on-demand nearby block, fluid, entity, and biome scanner.
 *
 * <p>Supports {@code radius} (1..16), {@code blocks}, {@code material-tags}, {@code fluid-tags},
 * {@code entities}, {@code entity-tags}, {@code biomes}, {@code own-island-only} (fail-closed),
 * {@code remove-blocks}, and {@code remove-entities}. Guarantees no block or entity is double-counted
 * across overlapping requirements and no world mutations occur until all requirements pass.</p>
 */
public final class NearbyBlockScanner {
    interface TagLookup {
        Set<Material> blockTag(String tagSpec);
        Set<String> fluidTagKeys(String tagSpec);
        Set<EntityType> entityTag(String tagSpec);

        TagLookup PAPER = new PaperTagLookup();
    }

    private static final class EntityLookup {
        static final Map<String, EntityType> BY_KEY = build();

        private static Map<String, EntityType> build() {
            var map = new HashMap<String, EntityType>();
            for (EntityType type : EntityType.values()) {
                map.put(RegistryKeys.entityType(type), type);
                map.put(type.name().toLowerCase(Locale.ROOT), type);
            }
            return Map.copyOf(map);
        }
    }

    private static final class PaperTagLookup implements TagLookup {
        @Override
        public Set<Material> blockTag(String tagSpec) {
            String normalized = tagSpec.startsWith("#") ? tagSpec : "#" + tagSpec;
            var matcher = CompiledItemMatcher.compile(List.of(normalized));
            Set<Material> resolved = matcher.resolveFiniteMaterials();
            if (resolved != null && !resolved.isEmpty()) return resolved;
            if (Bukkit.getServer() == null) return Set.of();
            NamespacedKey key = NamespacedKey.fromString(normalized.substring(1).toLowerCase(Locale.ROOT));
            if (key == null) return Set.of();
            var blocks = RegistryAccess.registryAccess().getRegistry(RegistryKey.BLOCK);
            var tagKey = TagKey.create(RegistryKey.BLOCK, key);
            if (!blocks.hasTag(tagKey)) return Set.of();
            var set = EnumSet.noneOf(Material.class);
            for (var entry : blocks.getTag(tagKey)) {
                var blockType = blocks.get(entry);
                if (blockType != null && blockType.asMaterial() != null) set.add(blockType.asMaterial());
            }
            return set.isEmpty() ? Set.of() : Set.copyOf(set);
        }

        @Override
        public Set<String> fluidTagKeys(String tagSpec) {
            Set<Fluid> resolved = ItemMatcher.collectTaggedFluids(tagSpec);
            if (!resolved.isEmpty()) {
                var keys = new LinkedHashSet<String>(resolved.size());
                for (Fluid fluid : resolved) {
                    keys.add(RegistryKeys.keyed(fluid));
                }
                return Set.copyOf(keys);
            }
            if (Bukkit.getServer() != null) return Set.of();
            String cleaned = tagSpec.trim().toLowerCase(Locale.ROOT);
            if (cleaned.startsWith("#")) cleaned = cleaned.substring(1);
            return switch (cleaned) {
                case "water", "minecraft:water" -> Set.of("minecraft:water", "minecraft:flowing_water");
                case "lava", "minecraft:lava" -> Set.of("minecraft:lava", "minecraft:flowing_lava");
                default -> Set.of();
            };
        }

        @Override
        public Set<EntityType> entityTag(String tagSpec) {
            if (Bukkit.getServer() == null) return Set.of();
            String cleaned = tagSpec.trim().toLowerCase(Locale.ROOT);
            if (cleaned.startsWith("#")) cleaned = cleaned.substring(1);
            NamespacedKey key = NamespacedKey.fromString(cleaned);
            if (key == null) return Set.of();
            var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENTITY_TYPE);
            var tagKey = TagKey.create(RegistryKey.ENTITY_TYPE, key);
            if (!registry.hasTag(tagKey)) return Set.of();
            var set = EnumSet.noneOf(EntityType.class);
            for (var entry : registry.getTag(tagKey)) {
                EntityType type = registry.get(entry);
                if (type != null) set.add(type);
            }
            return set.isEmpty() ? Set.of() : Set.copyOf(set);
        }
    }

    public record ScanMatch(boolean matched, List<Block> blocksToRemove, List<Entity> entitiesToRemove) {
        public static final ScanMatch FAILED = new ScanMatch(false, List.of(), List.of());

        public ScanMatch {
            blocksToRemove = blocksToRemove == null ? List.of() : List.copyOf(blocksToRemove);
            entitiesToRemove = entitiesToRemove == null ? List.of() : List.copyOf(entitiesToRemove);
        }

        /** Applies recorded removals atomically. Only safe to call when {@link #matched()} is true. */
        public void applyRemovals() {
            if (!matched) return;
            for (Block block : blocksToRemove) {
                block.setType(Material.AIR, false);
            }
            for (Entity entity : entitiesToRemove) {
                if (!(entity instanceof Player) && entity.isValid() && !entity.isDead()) {
                    entity.remove();
                }
            }
        }
    }

    private record BlockRequirement(Predicate<Material> matcher, int count) {}
    private record FluidRequirement(Set<String> fluidKeys, int count) {}
    private record EntityRequirement(Set<EntityType> types, int count) {}

    private static final Set<Material> WATER_BLOCKS = EnumSet.of(
            Material.WATER, Material.KELP, Material.KELP_PLANT,
            Material.SEAGRASS, Material.TALL_SEAGRASS, Material.BUBBLE_COLUMN
    );

    private final int radius;
    private final boolean ownIslandOnly;
    private final boolean removeBlocks;
    private final boolean removeEntities;
    private final List<BlockRequirement> blockRequirements;
    private final List<FluidRequirement> fluidRequirements;
    private final List<EntityRequirement> entityRequirements;
    private final Set<String> biomes;
    private final Supplier<@Nullable NearbyScanPolicy> policySupplier;
    private final BiFunction<World, Location, @Nullable String> biomeKeyResolver;

    private static final BiFunction<World, Location, @Nullable String> PAPER_BIOME_RESOLVER = (world, loc) -> {
        Biome biome = world.getBiome(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
        return biome == null ? null : RegistryKeys.biome(biome);
    };

    public NearbyBlockScanner(ObjectiveSpec spec) {
        this(spec.params(), TagLookup.PAPER, NearbyScanPolicy::find, PAPER_BIOME_RESOLVER);
    }

    public NearbyBlockScanner(Map<String, ?> params) {
        this(params, TagLookup.PAPER, NearbyScanPolicy::find, PAPER_BIOME_RESOLVER);
    }

    NearbyBlockScanner(Map<String, ?> params, TagLookup tags, Supplier<@Nullable NearbyScanPolicy> policySupplier,
                       BiFunction<World, Location, @Nullable String> biomeKeyResolver) {
        Objects.requireNonNull(params, "params");
        Objects.requireNonNull(tags, "tags");
        this.policySupplier = Objects.requireNonNull(policySupplier, "policySupplier");
        this.biomeKeyResolver = Objects.requireNonNull(biomeKeyResolver, "biomeKeyResolver");

        Object rawRadius = params.get("radius");
        this.radius = rawRadius == null ? 8 : parseInt(rawRadius, "radius");
        if (radius < 1 || radius > 16) {
            throw new IllegalArgumentException("Nearby scan radius must be in [1, 16]: " + radius);
        }
        this.ownIslandOnly = Boolean.TRUE.equals(params.get("own-island-only"));
        this.removeBlocks = Boolean.TRUE.equals(params.get("remove-blocks"));
        this.removeEntities = Boolean.TRUE.equals(params.get("remove-entities"));

        this.blockRequirements = parseBlocks(params.get("blocks"), params.get("material-tags"), tags);
        this.fluidRequirements = parseFluids(params.get("fluid-tags"), tags);
        this.entityRequirements = parseEntities(params.get("entities"), params.get("entity-tags"), tags);
        this.biomes = parseBiomes(params.get("biomes"));

        if (blockRequirements.isEmpty() && fluidRequirements.isEmpty()
                && entityRequirements.isEmpty() && biomes.isEmpty()) {
            throw new IllegalArgumentException(
                    "Nearby scan requires at least one of blocks, material-tags, fluid-tags, entities, entity-tags, or biomes");
        }
    }

    public static boolean scanParams(Player player, Map<String, Object> params) {
        return new NearbyBlockScanner(params).matchesAndApply(player);
    }

    public boolean consumesWorld() {
        return removeBlocks || removeEntities;
    }

    public boolean matches(Player player) {
        return scan(player, Set.of(), Set.of()).matched();
    }

    public boolean matchesAndApply(Player player) {
        ScanMatch result = scan(player, Set.of(), Set.of());
        if (!result.matched()) return false;
        result.applyRemovals();
        return true;
    }

    public ScanMatch scan(Player player) {
        return scan(player, Set.of(), Set.of());
    }

    public ScanMatch scan(Player player, Set<Block> excludedBlocks, Set<Entity> excludedEntities) {
        Objects.requireNonNull(player, "player");
        Location origin = player.getLocation();
        World world = origin == null ? null : origin.getWorld();
        if (world == null) return ScanMatch.FAILED;

        NearbyScanPolicy policy = ownIslandOnly ? policySupplier.get() : null;
        if (ownIslandOnly && policy == null) return ScanMatch.FAILED;

        // 1. Check biome requirement (at player origin)
        if (!biomes.isEmpty()) {
            if (policy != null && !policy.allowLocation(player, origin)) {
                return ScanMatch.FAILED;
            }
            String biomeKey = biomeKeyResolver.apply(world, origin);
            if (biomeKey == null || !biomes.contains(biomeKey.toLowerCase(Locale.ROOT))) {
                return ScanMatch.FAILED;
            }
        }

        // 2. Scan blocks & fluid-tags (single pass, no double-counting)
        List<Block> matchedBlocks = removeBlocks ? new ArrayList<>() : List.of();
        if (!blockRequirements.isEmpty() || !fluidRequirements.isEmpty()) {
            if (!scanBlocksAndFluids(player, world, origin, policy, excludedBlocks, matchedBlocks)) {
                return ScanMatch.FAILED;
            }
        }

        // 3. Scan entities (non-player only, no double-counting)
        List<Entity> matchedEntities = removeEntities ? new ArrayList<>() : List.of();
        if (!entityRequirements.isEmpty()) {
            if (!scanEntities(player, world, origin, policy, excludedEntities, matchedEntities)) {
                return ScanMatch.FAILED;
            }
        }

        return new ScanMatch(true, matchedBlocks, matchedEntities);
    }

    private boolean scanBlocksAndFluids(
            Player player,
            World world,
            Location origin,
            @Nullable NearbyScanPolicy policy,
            Set<Block> excludedBlocks,
            List<Block> matchedBlocks
    ) {
        int[] remBlocks = new int[blockRequirements.size()];
        int neededBlocks = remBlocks.length;
        for (int i = 0; i < remBlocks.length; i++) remBlocks[i] = blockRequirements.get(i).count();

        int[] remFluids = new int[fluidRequirements.size()];
        int neededFluids = remFluids.length;
        for (int i = 0; i < remFluids.length; i++) remFluids[i] = fluidRequirements.get(i).count();

        int lowX = origin.getBlockX() - radius;
        int highX = origin.getBlockX() + radius;
        int lowZ = origin.getBlockZ() - radius;
        int highZ = origin.getBlockZ() + radius;
        int lowY = Math.max(world.getMinHeight(), origin.getBlockY() - radius);
        int highY = Math.min(world.getMaxHeight() - 1, origin.getBlockY() + radius);
        boolean checkRegion = Bukkit.getServer() != null;

        for (int cx = lowX >> 4; cx <= highX >> 4; cx++) {
            for (int cz = lowZ >> 4; cz <= highZ >> 4; cz++) {
                if (checkRegion && !Bukkit.isOwnedByCurrentRegion(world, cx, cz)) continue;
                if (!world.isChunkLoaded(cx, cz)) continue;
                int startX = Math.max(lowX, cx << 4);
                int endX = Math.min(highX, (cx << 4) + 15);
                int startZ = Math.max(lowZ, cz << 4);
                int endZ = Math.min(highZ, (cz << 4) + 15);
                for (int x = startX; x <= endX; x++) {
                    for (int z = startZ; z <= endZ; z++) {
                        for (int y = lowY; y <= highY; y++) {
                            Block block = world.getBlockAt(x, y, z);
                            if (excludedBlocks != null && excludedBlocks.contains(block)) continue;
                            Material material = block.getType();

                            boolean consumed = false;
                            if (neededBlocks > 0) {
                                for (int i = 0; i < remBlocks.length; i++) {
                                    if (remBlocks[i] == 0) continue;
                                    if (!blockRequirements.get(i).matcher().test(material)) continue;
                                    if (policy != null && !policy.allowBlock(player, block)) break;
                                    if (removeBlocks) matchedBlocks.add(block);
                                    if (--remBlocks[i] == 0) neededBlocks--;
                                    consumed = true;
                                    break; // Never double-count one block across overlapping block requirements
                                }
                            }
                            if (!consumed && neededFluids > 0) {
                                String fluidKey = resolveBlockFluidKey(block, material);
                                if (fluidKey != null) {
                                    for (int i = 0; i < remFluids.length; i++) {
                                        if (remFluids[i] == 0) continue;
                                        if (!fluidRequirements.get(i).fluidKeys().contains(fluidKey)) continue;
                                        if (policy != null && !policy.allowBlock(player, block)) break;
                                        if (removeBlocks) matchedBlocks.add(block);
                                        if (--remFluids[i] == 0) neededFluids--;
                                        break; // Never double-count one fluid block
                                    }
                                }
                            }
                            if (neededBlocks == 0 && neededFluids == 0) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return neededBlocks == 0 && neededFluids == 0;
    }

    private boolean scanEntities(
            Player player,
            World world,
            Location origin,
            @Nullable NearbyScanPolicy policy,
            Set<Entity> excludedEntities,
            List<Entity> matchedEntities
    ) {
        int[] remEntities = new int[entityRequirements.size()];
        int needed = remEntities.length;
        for (int i = 0; i < remEntities.length; i++) remEntities[i] = entityRequirements.get(i).count();

        Collection<Entity> nearby = world.getNearbyEntities(origin, radius, radius, radius);
        if (nearby == null || nearby.isEmpty()) return false;
        boolean checkRegion = Bukkit.getServer() != null;

        for (Entity entity : nearby) {
            if (entity == null || entity instanceof Player || entity.isDead() || !entity.isValid()) continue;
            if (excludedEntities != null && excludedEntities.contains(entity)) continue;
            if (checkRegion && !Bukkit.isOwnedByCurrentRegion(entity)) continue;
            EntityType type = entity.getType();
            if (type == null) continue;
            for (int i = 0; i < remEntities.length; i++) {
                if (remEntities[i] == 0) continue;
                if (!entityRequirements.get(i).types().contains(type)) continue;
                if (policy != null && !policy.allowEntity(player, entity)) break;
                if (removeEntities) matchedEntities.add(entity);
                if (--remEntities[i] == 0 && --needed == 0) {
                    return true;
                }
                break; // Never double-count one entity across overlapping entity requirements
            }
        }
        return needed == 0;
    }

    static @Nullable String resolveBlockFluidKey(Block block, Material material) {
        if (material == Material.WATER) {
            BlockData data = block.getBlockData();
            if (data instanceof Levelled levelled && levelled.getLevel() > 0) {
                return "minecraft:flowing_water";
            }
            return "minecraft:water";
        }
        if (material == Material.LAVA) {
            BlockData data = block.getBlockData();
            if (data instanceof Levelled levelled && levelled.getLevel() > 0) {
                return "minecraft:flowing_lava";
            }
            return "minecraft:lava";
        }
        if (WATER_BLOCKS.contains(material)) {
            return "minecraft:water";
        }
        BlockData data = block.getBlockData();
        if (data instanceof Waterlogged waterlogged && waterlogged.isWaterlogged()) {
            return "minecraft:water";
        }
        return null;
    }

    private static List<BlockRequirement> parseBlocks(@Nullable Object rawBlocks, @Nullable Object rawTags, TagLookup tags) {
        var combined = new LinkedHashMap<String, Integer>();
        collectCounts(rawBlocks, false, combined, "blocks");
        collectCounts(rawTags, true, combined, "material-tags");
        if (combined.isEmpty()) return List.of();

        var compiled = new ArrayList<BlockRequirement>(combined.size());
        for (var entry : combined.entrySet()) {
            String key = entry.getKey();
            int count = entry.getValue();
            if (key.startsWith("#")) {
                Set<Material> resolved = tags.blockTag(key);
                if (!resolved.isEmpty()) {
                    EnumSet<Material> set = EnumSet.copyOf(resolved);
                    compiled.add(new BlockRequirement(set::contains, count));
                } else {
                    var matcher = CompiledItemMatcher.compile(List.of(key));
                    if (matcher.isEmpty() || !matcher.hasFiniteMaterialSet()) {
                        throw new IllegalArgumentException("Invalid nearby scan block tag: " + key);
                    }
                    compiled.add(new BlockRequirement(matcher::matches, count));
                }
            } else {
                var matcher = CompiledItemMatcher.compile(List.of(key));
                if (matcher.isEmpty() || !matcher.hasFiniteMaterialSet()) {
                    throw new IllegalArgumentException("Invalid nearby scan block: " + key);
                }
                compiled.add(new BlockRequirement(matcher::matches, count));
            }
        }
        return List.copyOf(compiled);
    }

    private static List<FluidRequirement> parseFluids(@Nullable Object rawFluidTags, TagLookup tags) {
        var counts = new LinkedHashMap<String, Integer>();
        collectCounts(rawFluidTags, true, counts, "fluid-tags");
        if (counts.isEmpty()) return List.of();
        var compiled = new ArrayList<FluidRequirement>(counts.size());
        for (var entry : counts.entrySet()) {
            Set<String> fluidKeys = tags.fluidTagKeys(entry.getKey());
            if (fluidKeys.isEmpty()) {
                throw new IllegalArgumentException("Unknown or empty nearby scan fluid tag: " + entry.getKey());
            }
            compiled.add(new FluidRequirement(Set.copyOf(fluidKeys), entry.getValue()));
        }
        return List.copyOf(compiled);
    }

    private static List<EntityRequirement> parseEntities(@Nullable Object rawEntities, @Nullable Object rawTags, TagLookup tags) {
        var combined = new LinkedHashMap<String, Integer>();
        collectCounts(rawEntities, false, combined, "entities");
        collectCounts(rawTags, true, combined, "entity-tags");
        if (combined.isEmpty()) return List.of();

        var compiled = new ArrayList<EntityRequirement>(combined.size());
        for (var entry : combined.entrySet()) {
            String key = entry.getKey();
            int count = entry.getValue();
            if (key.startsWith("#")) {
                Set<EntityType> resolved = tags.entityTag(key);
                if (resolved.isEmpty()) {
                    throw new IllegalArgumentException("Unknown or empty nearby scan entity tag: " + key);
                }
                compiled.add(new EntityRequirement(EnumSet.copyOf(resolved), count));
            } else {
                EntityType type = resolveEntityType(key);
                if (type == null || type == EntityType.PLAYER) {
                    throw new IllegalArgumentException("Invalid nearby scan entity type: " + key);
                }
                compiled.add(new EntityRequirement(EnumSet.of(type), count));
            }
        }
        return List.copyOf(compiled);
    }

    private static @Nullable EntityType resolveEntityType(String raw) {
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        EntityType direct = EntityLookup.BY_KEY.get(lower);
        if (direct != null) return direct;
        if (!lower.contains(":")) {
            return EntityLookup.BY_KEY.get("minecraft:" + lower);
        }
        return null;
    }

    private static Set<String> parseBiomes(@Nullable Object rawBiomes) {
        if (rawBiomes == null) return Set.of();
        Collection<?> items = rawBiomes instanceof Collection<?> c ? c : List.of(rawBiomes);
        if (items.isEmpty()) return Set.of();
        var set = new LinkedHashSet<String>(items.size());
        for (Object item : items) {
            if (item == null) continue;
            String s = item.toString().trim().toLowerCase(Locale.ROOT);
            if (s.isEmpty()) continue;
            if (!s.contains(":")) s = "minecraft:" + s;
            if (NamespacedKey.fromString(s) == null) {
                throw new IllegalArgumentException("Invalid nearby scan biome: " + item);
            }
            set.add(s);
        }
        return Set.copyOf(set);
    }

    private static void collectCounts(@Nullable Object raw, boolean forceTagPrefix,
                                      Map<String, Integer> out, String label) {
        if (raw == null) return;
        if (raw instanceof ConfigurationSection section) raw = section.getValues(false);
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Nearby scan '" + label + "' must be a map of id -> count");
        }
        for (var entry : map.entrySet()) {
            String key = String.valueOf(entry.getKey()).trim();
            if (key.isEmpty()) throw new IllegalArgumentException("Empty key in nearby scan " + label);
            if (forceTagPrefix && !key.startsWith("#")) key = "#" + key;
            int count = parseInt(entry.getValue(), label + "." + key);
            if (count < 1) {
                throw new IllegalArgumentException("Nearby scan count must be >= 1 for " + key);
            }
            out.merge(key, count, Math::addExact);
        }
    }

    private static int parseInt(Object raw, String label) {
        if (raw instanceof Number num) return num.intValue();
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid integer for nearby scan " + label + ": " + raw, invalid);
        }
    }
}
