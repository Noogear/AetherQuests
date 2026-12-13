package com.aether.quests.engine;

import com.aether.advancement.config.ValidationDiagnostic;
import com.aether.advancement.objective.InteractiveTriggerChannel;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.item.ItemMatcher;
import com.aether.quests.api.ChallengeService.Definition;
import com.aether.quests.api.ChallengeService.Pack;
import com.aether.quests.api.ChallengeService.Tier;
import com.aether.quests.api.ValidationReport;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pack validator and catalog compiler extracted from {@link ChallengeEngine}.
 */
final class ChallengeCatalogCompiler {

    record ObjRef(Definition definition, int index) {}

    record Catalog(
            List<Tier> orderedTiers,
            Map<String, Tier> tiersById,
            Map<String, Definition> defsById,
            Map<String, List<Definition>> defsByTier,
            Map<String, ObjectiveDispatchIndex<ObjRef>> dispatchByTrigger,
            Map<ObjectiveSpec, NearbyBlockScanner> scanners
    ) {
        static final Catalog EMPTY = new Catalog(List.of(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
    }

    private final ProgressModes modes;

    ChallengeCatalogCompiler(ProgressModes modes) {
        this.modes = modes;
    }

    ValidationReport validatePack(Pack pack, Set<String> knownTiers) {
        Objects.requireNonNull(pack, "pack");
        Set<String> externalTiers = knownTiers == null ? Set.of() : knownTiers;
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        var seenTiers = new HashMap<String, Tier>();
        var seenDefs = new HashSet<String>();

        for (Tier tier : pack.tiers()) {
            if (seenTiers.putIfAbsent(tier.id(), tier) != null) {
                errors.add(ValidationDiagnostic.error("challenges", "tier:" + tier.id(),
                        "Duplicate challenge tier ID: " + tier.id()));
            }
        }
        for (Definition def : pack.challenges()) {
            String path = "challenge:" + def.id();
            if (!seenDefs.add(def.id())) {
                errors.add(ValidationDiagnostic.error("challenges", path,
                        "Duplicate challenge ID: " + def.id()));
            }
            if (!def.tierId().isEmpty()) {
                Tier tier = seenTiers.get(def.tierId());
                if (tier == null && !externalTiers.contains(def.tierId())) {
                    errors.add(ValidationDiagnostic.error("challenges", path,
                            "Unknown challenge tier reference: " + def.tierId()));
                } else if (tier != null && tier.scope() != def.scope()) {
                    errors.add(ValidationDiagnostic.error("challenges", path,
                            "Challenge scope " + def.scope() + " mismatches tier " + tier.id() + " scope " + tier.scope()));
                }
            }
            for (int i = 0; i < def.objectives().size(); i++) {
                validateObjective(path + ".objectives[" + i + "]", def.objectives().get(i), errors, warnings);
            }
            if (def.repeatable() && def.cooldownMillis() == 0 && !ChallengeSubmissionProcessor.hasConsumingObjective(def)) {
                warnings.add("Challenge '" + def.id() + "' is repeatable without consuming objectives or cooldown; batch submissions will be capped to 1.");
            }
        }
        return new ValidationReport(errors, warnings);
    }

    Catalog compileAll(Collection<Pack> allPacks) {
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();
        var tiersById = new LinkedHashMap<String, Tier>();
        var defsById = new LinkedHashMap<String, Definition>();
        var defsByTier = new HashMap<String, List<Definition>>();
        var refsByTrigger = new HashMap<String, List<ObjRef>>();
        var scanners = new HashMap<ObjectiveSpec, NearbyBlockScanner>();

        for (Pack pack : allPacks) {
            for (Tier tier : pack.tiers()) {
                if (tiersById.putIfAbsent(tier.id(), tier) != null) {
                    errors.add(ValidationDiagnostic.error("challenges", "tier:" + tier.id(),
                            "Duplicate challenge tier ID: " + tier.id()));
                }
            }
        }
        for (Pack pack : allPacks) {
            for (Definition def : pack.challenges()) {
                String path = "challenge:" + def.id();
                if (defsById.putIfAbsent(def.id(), def) != null) {
                    errors.add(ValidationDiagnostic.error("challenges", path,
                            "Duplicate challenge ID: " + def.id()));
                    continue;
                }
                if (!def.tierId().isEmpty()) {
                    Tier tier = tiersById.get(def.tierId());
                    if (tier == null) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "Unknown challenge tier reference: " + def.tierId()));
                    } else if (tier.scope() != def.scope()) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "Challenge scope " + def.scope() + " mismatches tier " + tier.id() + " scope " + tier.scope()));
                    }
                    defsByTier.computeIfAbsent(def.tierId(), _ -> new ArrayList<>()).add(def);
                }
                for (int i = 0; i < def.objectives().size(); i++) {
                    ObjectiveSpec obj = def.objectives().get(i);
                    validateObjective(path + ".objectives[" + i + "]", obj, errors, warnings);
                    if (InteractiveTriggerChannel.NEARBY_SCAN.equals(obj.triggerId())) {
                        try {
                            scanners.putIfAbsent(obj, new NearbyBlockScanner(obj));
                        } catch (IllegalArgumentException ignored) {
                            // Already recorded in errors
                        }
                    } else if (!obj.triggerId().startsWith("interactive:")) {
                        refsByTrigger.computeIfAbsent(obj.triggerId(), _ -> new ArrayList<>())
                                .add(new ObjRef(def, i));
                    }
                }
            }
        }
        var report = new ValidationReport(errors, warnings);
        if (!report.ok()) {
            throw new IllegalArgumentException("Challenge pack validation failed:\n" + report.formatSummary());
        }
        report.warnings().forEach(w -> modes.host.getSLF4JLogger().warn("{}", w));

        var orderedTiers = tiersById.values().stream()
                .sorted(Comparator.comparingInt(Tier::order).thenComparing(Tier::id))
                .toList();
        var frozenByTier = new HashMap<String, List<Definition>>(defsByTier.size());
        defsByTier.forEach((k, v) -> frozenByTier.put(k, List.copyOf(v)));
        var dispatch = new HashMap<String, ObjectiveDispatchIndex<ObjRef>>(refsByTrigger.size());
        refsByTrigger.forEach((trigger, refs) ->
                dispatch.put(trigger, ObjectiveDispatchIndex.build(ObjRef.class, refs,
                        ref -> ref.definition().objectives().get(ref.index()))));

        return new Catalog(
                orderedTiers,
                Map.copyOf(tiersById),
                Map.copyOf(defsById),
                Map.copyOf(frozenByTier),
                Map.copyOf(dispatch),
                Map.copyOf(scanners)
        );
    }

    private void validateObjective(String path, ObjectiveSpec objective,
                                   List<ValidationDiagnostic> errors, List<String> warnings) {
        String trigger = objective.triggerId();
        if (trigger.startsWith("interactive:")) {
            switch (trigger) {
                case InteractiveTriggerChannel.CHECKMARK -> {}
                case InteractiveTriggerChannel.SUBMIT_ITEM -> {
                    Object rawItem = objective.params().get("item");
                    if (rawItem == null || !ItemMatcher.parseObject(rawItem).isValid()) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "interactive:submit_item requires a valid 'item' matcher, got: " + rawItem));
                    }
                }
                case InteractiveTriggerChannel.SUBMIT_CURRENCY -> {
                    Object rawCurrency = objective.params().get("currency");
                    if (rawCurrency != null && rawCurrency.toString().isBlank()) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "interactive:submit_currency 'currency' must not be blank"));
                    }
                }
                case InteractiveTriggerChannel.SUBMIT_EXP -> {
                    if (objective.target() < 1.0) {
                        errors.add(ValidationDiagnostic.error("challenges", path,
                                "interactive:submit_exp target must be >= 1"));
                    }
                }
                case InteractiveTriggerChannel.NEARBY_SCAN -> {
                    try {
                        new NearbyBlockScanner(objective);
                    } catch (IllegalArgumentException invalid) {
                        errors.add(ValidationDiagnostic.error("challenges", path, invalid.getMessage()));
                    }
                }
                default -> errors.add(ValidationDiagnostic.error("challenges", path,
                        "Unsupported interactive challenge channel: " + trigger));
            }
        } else if (!modes.bus.isRegistered(trigger)) {
            errors.add(ValidationDiagnostic.error("challenges", path,
                    "Unknown trigger channel: " + trigger));
        }
    }
}
