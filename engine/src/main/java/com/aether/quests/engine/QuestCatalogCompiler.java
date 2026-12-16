package com.aether.quests.engine;

import com.aether.objective.ValidationDiagnostic;
import com.aether.objective.InteractiveTriggerChannel;
import com.aether.objective.NearbyBlockScanner;
import com.aether.objective.ObjectiveDispatchIndex;
import com.aether.objective.ObjectiveRuntimeBinding;
import com.aether.objective.ObjectiveSpec;
import com.aether.objective.ObjectiveValidator;
import com.aether.quests.api.QuestService.Category;
import com.aether.quests.api.QuestService.Definition;
import com.aether.quests.api.QuestService.Pack;
import com.aether.quests.api.QuestService.Pool;
import com.aether.quests.api.QuestService.PoolEntry;
import com.aether.quests.api.QuestService.Stage;
import com.aether.quests.api.ValidationReport;
import com.aether.trigger.builtin.SpatialRegionChannel;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pack validator and catalog compiler extracted from {@link QuestEngine},
 * backed by unified {@link ObjectiveValidator} and {@link ObjectiveDispatchIndex}.
 */
final class QuestCatalogCompiler {

    record ObjRef(Definition definition, int stageIndex, int objectiveIndex) {
        String objectiveId() {
            return objectiveId(definition.id(), stageIndex, objectiveIndex);
        }

        static String objectiveId(String questId, int stageIndex, int objectiveIndex) {
            return "qst:" + questId + "/" + stageIndex + "/" + objectiveIndex;
        }
    }

    record Catalog(
            Map<String, Category> categoriesById,
            Map<String, Definition> defsById,
            Map<String, Pool> poolsById,
            List<Definition> autoStartDefs,
            Map<String, ObjectiveDispatchIndex<ObjRef>> dispatchByTrigger,
            List<ObjRef> statefulRefs,
            List<ObjectiveRuntimeBinding.SpatialRegistration> spatialRegistrations,
            Map<ObjectiveSpec, NearbyBlockScanner> scanners
    ) {
        static final Catalog EMPTY = new Catalog(
                Map.of(), Map.of(), Map.of(), List.of(), Map.of(), List.of(), List.of(), Map.of());
    }

    private final ProgressModes modes;

    QuestCatalogCompiler(ProgressModes modes) {
        this.modes = modes;
    }

    ValidationReport validatePack(Pack pack, Set<String> knownCategories, Set<String> knownQuests) {
        Objects.requireNonNull(pack, "pack");
        Set<String> extCats = knownCategories == null ? Set.of() : knownCategories;
        Set<String> extQuests = knownQuests == null ? Set.of() : knownQuests;
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        var catIds = new HashSet<String>(extCats);
        var questIds = new HashSet<String>(extQuests);
        var seenCats = new HashSet<String>();
        var seenQuests = new HashSet<String>();
        var seenPools = new HashSet<String>();
        var poolQuestOwners = new HashMap<String, String>();

        for (Category cat : pack.categories()) {
            if (!seenCats.add(cat.id())) {
                errors.add(ValidationDiagnostic.error("quests", "category:" + cat.id(),
                        "Duplicate quest category ID: " + cat.id()));
            }
            catIds.add(cat.id());
        }
        for (Definition def : pack.quests()) {
            String path = "quest:" + def.id();
            if (!seenQuests.add(def.id())) {
                errors.add(ValidationDiagnostic.error("quests", path, "Duplicate quest ID: " + def.id()));
            }
            questIds.add(def.id());
            if (!def.category().isEmpty() && !catIds.contains(def.category())) {
                errors.add(ValidationDiagnostic.error("quests", path,
                        "Unknown quest category reference: " + def.category()));
            }
            validateStages(path, def, errors, null);
        }
        for (Pool pool : pack.pools()) {
            validatePool(pool, questIds, seenPools, poolQuestOwners, errors, warnings);
        }
        return new ValidationReport(errors, warnings);
    }

    Catalog compileAll(Collection<Pack> allPacks) {
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        var categories = new LinkedHashMap<String, Category>();
        var defs = new LinkedHashMap<String, Definition>();
        var pools = new LinkedHashMap<String, Pool>();
        var poolQuestOwners = new HashMap<String, String>();

        for (Pack pack : allPacks) {
            for (Category cat : pack.categories()) {
                if (categories.putIfAbsent(cat.id(), cat) != null) {
                    errors.add(ValidationDiagnostic.error("quests", "category:" + cat.id(),
                            "Duplicate quest category ID: " + cat.id()));
                }
            }
            for (Definition def : pack.quests()) {
                if (defs.putIfAbsent(def.id(), def) != null) {
                    errors.add(ValidationDiagnostic.error("quests", "quest:" + def.id(),
                            "Duplicate quest ID: " + def.id()));
                }
            }
            for (Pool pool : pack.pools()) {
                if (pools.putIfAbsent(pool.id(), pool) != null) {
                    errors.add(ValidationDiagnostic.error("quests", "pool:" + pool.id(),
                            "Duplicate quest pool ID: " + pool.id()));
                }
            }
        }

        var refsByTrigger = new HashMap<String, List<ObjRef>>();
        var statefulRefs = new ArrayList<ObjRef>();
        var spatialRegs = new ArrayList<ObjectiveRuntimeBinding.SpatialRegistration>();
        var scanners = new HashMap<ObjectiveSpec, NearbyBlockScanner>();
        var autoStarts = new ArrayList<Definition>();

        for (Definition def : defs.values()) {
            String path = "quest:" + def.id();
            if (!def.category().isEmpty() && !categories.containsKey(def.category())) {
                errors.add(ValidationDiagnostic.error("quests", path,
                        "Unknown quest category reference: " + def.category()));
            }
            validateStages(path, def, errors, scanners);
            if (def.autoStart()) autoStarts.add(def);
            for (int s = 0; s < def.stages().size(); s++) {
                Stage stage = def.stages().get(s);
                for (int o = 0; o < stage.objectives().size(); o++) {
                    ObjectiveSpec obj = stage.objectives().get(o);
                    String trigger = obj.triggerId();
                    if (!InteractiveTriggerChannel.isInteractive(trigger)) {
                        var ref = new ObjRef(def, s, o);
                        refsByTrigger.computeIfAbsent(trigger, _ -> new ArrayList<>()).add(ref);
                        if (obj.stateful()) {
                            statefulRefs.add(ref);
                        }
                        if (SpatialRegionChannel.isSpatial(trigger)) {
                            spatialRegs.add(new ObjectiveRuntimeBinding.SpatialRegistration(
                                    ref.objectiveId(), trigger, obj.params()));
                        }
                    }
                }
            }
        }

        var seenPools = new HashSet<String>();
        for (Pool pool : pools.values()) {
            validatePool(pool, defs.keySet(), seenPools, poolQuestOwners, errors, warnings);
        }

        var report = new ValidationReport(errors, warnings);
        if (!report.ok()) {
            throw new IllegalArgumentException("Quest pack validation failed:\n" + report.formatSummary());
        }
        report.warnings().forEach(w -> modes.host.getSLF4JLogger().warn("{}", w));

        var dispatch = new HashMap<String, ObjectiveDispatchIndex<ObjRef>>(refsByTrigger.size());
        refsByTrigger.forEach((trigger, refs) -> dispatch.put(trigger, ObjectiveDispatchIndex.build(
                ObjRef.class, refs,
                ref -> ref.definition().stages().get(ref.stageIndex()).objectives().get(ref.objectiveIndex()))));

        return new Catalog(
                Map.copyOf(categories),
                Map.copyOf(defs),
                Map.copyOf(pools),
                List.copyOf(autoStarts),
                Map.copyOf(dispatch),
                List.copyOf(statefulRefs),
                List.copyOf(spatialRegs),
                Map.copyOf(scanners)
        );
    }

    private void validatePool(
            Pool pool,
            Set<String> validQuestIds,
            Set<String> seenPools,
            Map<String, String> poolQuestOwners,
            List<ValidationDiagnostic> errors,
            List<String> warnings
    ) {
        String path = "pool:" + pool.id();
        if (!seenPools.add(pool.id())) {
            errors.add(ValidationDiagnostic.error("quests", path, "Duplicate quest pool ID: " + pool.id()));
        }
        try {
            RotationWindow.parse(pool.schedule(), modes.config.zoneId())
                    .nextResetAfter(modes.clock.millis());
        } catch (RuntimeException invalid) {
            errors.add(ValidationDiagnostic.error("quests", path,
                    "Invalid pool schedule '" + pool.schedule() + "': " + invalid.getMessage()));
        }
        if (pool.drawCount() > pool.entries().size()) {
            warnings.add("Pool '" + pool.id() + "' drawCount (" + pool.drawCount()
                    + ") exceeds entry count (" + pool.entries().size() + "); draws will be capped.");
        }
        for (PoolEntry entry : pool.entries()) {
            if (!validQuestIds.contains(entry.questId())) {
                errors.add(ValidationDiagnostic.error("quests", path,
                        "Unknown quest referenced in pool: " + entry.questId()));
            }
            String prevPool = poolQuestOwners.putIfAbsent(entry.questId(), pool.id());
            if (prevPool != null && !prevPool.equals(pool.id())) {
                errors.add(ValidationDiagnostic.error("quests", path,
                        "Quest '" + entry.questId() + "' belongs to multiple pools: " + prevPool + " and " + pool.id()));
            }
        }
    }

    private void validateStages(
            String path,
            Definition def,
            List<ValidationDiagnostic> errors,
            @Nullable Map<ObjectiveSpec, NearbyBlockScanner> scannersOut
    ) {
        for (int s = 0; s < def.stages().size(); s++) {
            Stage stage = def.stages().get(s);
            for (int o = 0; o < stage.objectives().size(); o++) {
                ObjectiveSpec obj = stage.objectives().get(o);
                String objPath = path + ".stages[" + s + "].objectives[" + o + "]";
                ObjectiveValidator.validate("quests", objPath, obj, modes.bus::isRegistered, errors, scannersOut);
            }
        }
    }
}
