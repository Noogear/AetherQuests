package com.aether.quests.engine;

import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.item.RegistryKeys;
import com.aether.runtime.PaperMaterials;
import com.aether.trigger.bus.TriggerSignal;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Inverted primary-key (Material / EntityType) dispatch index for O(1) zero-allocation candidate lookup.
 */
final class ObjectiveDispatchIndex<T> {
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

    private final T[] empty;
    private final T[] all;
    private final @Nullable EnumMap<Material, T[]> byMaterial;
    private final T[] wildcardMaterials;
    private final @Nullable EnumMap<EntityType, T[]> byEntity;
    private final T[] wildcardEntities;

    private ObjectiveDispatchIndex(
            T[] empty,
            T[] all,
            @Nullable EnumMap<Material, T[]> byMaterial,
            T[] wildcardMaterials,
            @Nullable EnumMap<EntityType, T[]> byEntity,
            T[] wildcardEntities
    ) {
        this.empty = empty;
        this.all = all;
        this.byMaterial = byMaterial;
        this.wildcardMaterials = wildcardMaterials;
        this.byEntity = byEntity;
        this.wildcardEntities = wildcardEntities;
    }

    @SuppressWarnings("unchecked")
    static <T> ObjectiveDispatchIndex<T> empty(Class<T> type) {
        T[] empty = (T[]) Array.newInstance(type, 0);
        return new ObjectiveDispatchIndex<>(empty, empty, null, empty, null, empty);
    }

    @SuppressWarnings("unchecked")
    static <T> ObjectiveDispatchIndex<T> build(Class<T> type, List<T> entries, Function<T, ObjectiveSpec> specExtractor) {
        T[] empty = (T[]) Array.newInstance(type, 0);
        if (entries == null || entries.isEmpty()) {
            return new ObjectiveDispatchIndex<>(empty, empty, null, empty, null, empty);
        }
        T[] all = entries.toArray((T[]) Array.newInstance(type, entries.size()));
        EnumSet<Material> mentionedMaterials = EnumSet.noneOf(Material.class);
        EnumSet<EntityType> mentionedEntities = EnumSet.noneOf(EntityType.class);
        boolean anyMat = false;
        boolean anyEnt = false;

        for (T ref : all) {
            ObjectiveSpec spec = specExtractor.apply(ref);
            Set<Material> mats = spec.primaryMaterials();
            if (mats != null) {
                anyMat = true;
                mentionedMaterials.addAll(mats);
            }
            Set<EntityType> ents = spec.primaryEntities();
            if (ents != null) {
                anyEnt = true;
                mentionedEntities.addAll(ents);
            }
        }

        EnumMap<Material, T[]> matIndex = null;
        T[] matWild = empty;
        if (anyMat) {
            matIndex = new EnumMap<>(Material.class);
            var wild = new ArrayList<T>();
            for (T ref : all) {
                if (specExtractor.apply(ref).primaryMaterials() == null) wild.add(ref);
            }
            matWild = wild.isEmpty() ? empty : wild.toArray((T[]) Array.newInstance(type, wild.size()));
            for (Material mat : mentionedMaterials) {
                var bucket = new ArrayList<T>();
                for (T ref : all) {
                    Set<Material> mats = specExtractor.apply(ref).primaryMaterials();
                    if (mats == null || mats.contains(mat)) bucket.add(ref);
                }
                matIndex.put(mat, bucket.toArray((T[]) Array.newInstance(type, bucket.size())));
            }
        }

        EnumMap<EntityType, T[]> entIndex = null;
        T[] entWild = empty;
        if (anyEnt) {
            entIndex = new EnumMap<>(EntityType.class);
            var wild = new ArrayList<T>();
            for (T ref : all) {
                if (specExtractor.apply(ref).primaryEntities() == null) wild.add(ref);
            }
            entWild = wild.isEmpty() ? empty : wild.toArray((T[]) Array.newInstance(type, wild.size()));
            for (EntityType ent : mentionedEntities) {
                var bucket = new ArrayList<T>();
                for (T ref : all) {
                    Set<EntityType> ents = specExtractor.apply(ref).primaryEntities();
                    if (ents == null || ents.contains(ent)) bucket.add(ref);
                }
                entIndex.put(ent, bucket.toArray((T[]) Array.newInstance(type, bucket.size())));
            }
        }

        return new ObjectiveDispatchIndex<>(empty, all, matIndex, matWild, entIndex, entWild);
    }

    T[] candidates(TriggerSignal signal) {
        if (all.length == 0) return empty;
        if (byMaterial != null) {
            Material mat = extractMaterial(signal);
            if (mat != null) {
                T[] hit = byMaterial.get(mat);
                return hit != null ? hit : wildcardMaterials;
            }
        }
        if (byEntity != null) {
            EntityType ent = extractEntity(signal);
            if (ent != null) {
                T[] hit = byEntity.get(ent);
                return hit != null ? hit : wildcardEntities;
            }
        }
        return all;
    }

    T[] all() {
        return all;
    }

    boolean isEmpty() {
        return all.length == 0;
    }

    private static @Nullable Material extractMaterial(TriggerSignal signal) {
        Object rawBlock = signal.rawVariable("block");
        if (rawBlock instanceof Material m) return m;
        Material attachedBlock = signal.attachment(TriggerSignal.BLOCK);
        if (attachedBlock != null) return attachedBlock;
        ItemStack attachedItem = signal.attachment(TriggerSignal.ITEM);
        if (attachedItem != null) return attachedItem.getType();
        Object rawItem = signal.rawVariable("item");
        if (rawItem instanceof Material m) return m;
        if (rawBlock instanceof String s) return PaperMaterials.find(s);
        if (rawItem instanceof String s) return PaperMaterials.find(s);
        return null;
    }

    private static @Nullable EntityType extractEntity(TriggerSignal signal) {
        Object raw = signal.rawVariable("entity");
        if (raw instanceof EntityType e) return e;
        EntityType attached = signal.attachment(TriggerSignal.ENTITY);
        if (attached != null) return attached;
        if (raw instanceof String s) return EntityLookup.BY_KEY.get(s.toLowerCase(Locale.ROOT));
        return null;
    }
}
