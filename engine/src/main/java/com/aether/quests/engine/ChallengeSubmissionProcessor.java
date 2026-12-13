package com.aether.quests.engine;

import com.aether.advancement.objective.InteractiveTriggerChannel;
import com.aether.advancement.objective.ObjectiveMatcher;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.item.InventoryOps;
import com.aether.item.ItemMatcher;
import com.aether.quests.api.ChallengeService.Definition;
import com.aether.quests.engine.ChallengeCatalogCompiler.Catalog;
import com.aether.quests.engine.ProgressStorage.ChallengeState;
import com.aether.quests.engine.ProgressStorage.Owner;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Interactive atomic batch and incremental objective settlement processor extracted from {@link ChallengeEngine}.
 */
final class ChallengeSubmissionProcessor {

    record IncrementalOutcome(boolean progressed, boolean completed, List<Double> newCriteria) {}

    @FunctionalInterface
    interface RewardPreparer {
        ProgressModes.PreparedRewards prepare(Player player, Definition def, Owner owner, int priorCompletions, long now);
    }

    private final ProgressModes modes;
    private final ProgressStorage storage;

    ChallengeSubmissionProcessor(ProgressModes modes, ProgressStorage storage) {
        this.modes = modes;
        this.storage = storage;
    }

    int submitAtomicBatchLocked(
            Catalog snap,
            Player player,
            Definition def,
            Owner owner,
            ChallengeState initialState,
            int desiredIterations,
            boolean exactRequired,
            long now,
            List<ProgressModes.PreparedRewards> preparedOut,
            RewardPreparer rewardPreparer
    ) {
        var inventory = player.getInventory();
        ItemStack[] workingInv = cloneContents(inventory.getStorageContents());
        boolean invTouched = false;

        int startExpPts = player.calculateTotalExperiencePoints();
        int expPts = startExpPts;
        int startExpLvl = player.getLevel();
        int expLvl = startExpLvl;

        var totalCurrencyChecks = new ArrayList<EconomyHelper.CurrencyCheck>();
        var allBlocksToRemove = new ArrayList<Block>();
        var allEntitiesToRemove = new ArrayList<Entity>();
        var claimedBlocks = new HashSet<Block>();
        var claimedEntities = new HashSet<Entity>();
        var nonRemovingScanCache = new HashMap<ObjectiveSpec, Boolean>();

        int completed = 0;
        for (int iter = 0; iter < desiredIterations; iter++) {
            ItemStack[] iterInv = cloneContents(workingInv);
            int iterExpPts = expPts;
            int iterExpLvl = expLvl;
            var iterCurrency = new ArrayList<EconomyHelper.CurrencyCheck>();
            var iterBlocks = new ArrayList<Block>();
            var iterEntities = new ArrayList<Entity>();
            var iterClaimedBlocks = new HashSet<>(claimedBlocks);
            var iterClaimedEntities = new HashSet<>(claimedEntities);

            boolean iterOk = true;
            boolean anyInteractive = false;
            List<Double> progress = iter == 0 ? initialState.criteria() : List.of();

            for (int idx = 0; idx < def.objectives().size(); idx++) {
                ObjectiveSpec obj = def.objectives().get(idx);
                double current = idx < progress.size() ? progress.get(idx) : 0.0;
                double remainingNeeded = Math.max(0.0, obj.target() - current);
                String trigger = obj.triggerId();
                String objId = def.id() + "/" + idx;

                switch (trigger) {
                    case InteractiveTriggerChannel.CHECKMARK -> {
                        var sig = InteractiveTriggerChannel.checkmark(player, objId);
                        if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                            iterOk = false;
                        }
                        anyInteractive = true;
                    }
                    case InteractiveTriggerChannel.SUBMIT_ITEM -> {
                        int needed = (int) Math.ceil(remainingNeeded);
                        if (needed > 0) {
                            Object rawItem = obj.params().get("item");
                            var matcher = ItemMatcher.parseObject(rawItem);
                            if (!matcher.isValid()) {
                                iterOk = false;
                                break;
                            }
                            var sig = InteractiveTriggerChannel.submit(player, objId, String.valueOf(rawItem), needed);
                            if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                                iterOk = false;
                                break;
                            }
                            boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                            if (!takeFromArray(iterInv, matcher, needed, consume)) {
                                iterOk = false;
                                break;
                            }
                            if (consume) invTouched = true;
                        }
                        anyInteractive = true;
                    }
                    case InteractiveTriggerChannel.SUBMIT_CURRENCY -> {
                        if (remainingNeeded > 0.0) {
                            String currency = obj.params().get("currency") instanceof String s && !s.isBlank() ? s : null;
                            var sig = InteractiveTriggerChannel.submitCurrency(player, objId, currency, remainingNeeded);
                            if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                                iterOk = false;
                                break;
                            }
                            boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                            var check = new EconomyHelper.CurrencyCheck(currency, BigDecimal.valueOf(remainingNeeded));
                            var cumulative = new ArrayList<EconomyHelper.CurrencyCheck>(
                                    totalCurrencyChecks.size() + iterCurrency.size() + 1);
                            cumulative.addAll(totalCurrencyChecks);
                            cumulative.addAll(iterCurrency);
                            cumulative.add(check);
                            if (!EconomyHelper.hasAll(modes.host, player, cumulative)) {
                                iterOk = false;
                                break;
                            }
                            if (consume) iterCurrency.add(check);
                        }
                        anyInteractive = true;
                    }
                    case InteractiveTriggerChannel.SUBMIT_EXP -> {
                        int needed = (int) Math.ceil(remainingNeeded);
                        if (needed > 0) {
                            boolean levels = isLevelExpMode(obj.params());
                            boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                            var sig = InteractiveTriggerChannel.submitExp(player, objId, needed);
                            if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                                iterOk = false;
                                break;
                            }
                            if (levels) {
                                if (iterExpLvl < needed) {
                                    iterOk = false;
                                    break;
                                }
                                if (consume) iterExpLvl -= needed;
                            } else {
                                if (iterExpPts < needed) {
                                    iterOk = false;
                                    break;
                                }
                                if (consume) iterExpPts -= needed;
                            }
                        }
                        anyInteractive = true;
                    }
                    case InteractiveTriggerChannel.NEARBY_SCAN -> {
                        var sig = InteractiveTriggerChannel.nearbyScan(player, objId);
                        if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                            iterOk = false;
                            break;
                        }
                        NearbyBlockScanner scanner = snap.scanners().get(obj);
                        if (scanner == null) scanner = new NearbyBlockScanner(obj);
                        if (scanner.consumesWorld()) {
                            var match = scanner.scan(player, iterClaimedBlocks, iterClaimedEntities);
                            if (!match.matched()) {
                                iterOk = false;
                                break;
                            }
                            iterBlocks.addAll(match.blocksToRemove());
                            iterEntities.addAll(match.entitiesToRemove());
                            iterClaimedBlocks.addAll(match.blocksToRemove());
                            iterClaimedEntities.addAll(match.entitiesToRemove());
                        } else {
                            final NearbyBlockScanner s = scanner;
                            boolean ok = nonRemovingScanCache.computeIfAbsent(obj, _ -> s.matches(player));
                            if (!ok) {
                                iterOk = false;
                                break;
                            }
                        }
                        anyInteractive = true;
                    }
                    default -> {
                        if (current < obj.target()) iterOk = false;
                    }
                }
                if (!iterOk) break;
            }

            if (!iterOk || !anyInteractive) {
                if (exactRequired) return 0;
                break;
            }
            workingInv = iterInv;
            expPts = iterExpPts;
            expLvl = iterExpLvl;
            totalCurrencyChecks.addAll(iterCurrency);
            allBlocksToRemove.addAll(iterBlocks);
            allEntitiesToRemove.addAll(iterEntities);
            claimedBlocks = iterClaimedBlocks;
            claimedEntities = iterClaimedEntities;
            completed++;
        }

        if (completed == 0 || (exactRequired && completed != desiredIterations)) {
            return 0;
        }

        // Pre-prepare ALL rewards before deducting anything!
        var batchPrepared = new ArrayList<ProgressModes.PreparedRewards>(completed);
        try {
            for (int i = 0; i < completed; i++) {
                batchPrepared.add(rewardPreparer.prepare(player, def, owner, initialState.completionCount() + i, now));
            }
        } catch (RuntimeException invalid) {
            modes.host.getSLF4JLogger().warn("Invalid reward configuration for challenge {}", def.id(), invalid);
            return 0;
        }

        // Commit economy deduction FIRST so failures leave inventory/exp/world completely untouched
        if (!totalCurrencyChecks.isEmpty()) {
            UUID txId = UUID.nameUUIDFromBytes(
                    ("chl-pay/" + owner.type() + "/" + owner.serializedId() + "/" + def.id()
                            + "/" + initialState.version() + "/" + completed).getBytes(StandardCharsets.UTF_8));
            if (!EconomyHelper.deductAll(modes.host, player, totalCurrencyChecks, txId, "challenge:" + def.id())) {
                return 0;
            }
        }
        if (invTouched) {
            inventory.setStorageContents(workingInv);
        }
        if (expPts != startExpPts) {
            player.setExperienceLevelAndProgress(expPts);
        }
        if (expLvl != startExpLvl) {
            player.setLevel(expLvl);
        }
        for (Block block : allBlocksToRemove) {
            block.setType(Material.AIR, false);
        }
        for (Entity entity : allEntitiesToRemove) {
            if (!(entity instanceof Player) && entity.isValid() && !entity.isDead()) {
                entity.remove();
            }
        }

        ChallengeState updated = new ChallengeState(
                initialState.completionCount() + completed,
                now,
                now + def.cooldownMillis(),
                List.of(),
                initialState.version() + 1
        );
        storage.putChallenge(owner, def.id(), updated);
        preparedOut.addAll(batchPrepared);
        return completed;
    }

    IncrementalOutcome submitIncrementalLocked(
            Catalog snap, Player player, Definition def, Owner owner, ChallengeState state, long now
    ) {
        var criteria = new ArrayList<Double>(def.objectives().size());
        for (int i = 0; i < def.objectives().size(); i++) {
            criteria.add(i < state.criteria().size() ? state.criteria().get(i) : 0.0);
        }
        boolean progressed = false;
        var inventory = player.getInventory();

        for (int idx = 0; idx < def.objectives().size(); idx++) {
            ObjectiveSpec obj = def.objectives().get(idx);
            double current = criteria.get(idx);
            double remaining = obj.target() - current;
            if (remaining <= 0.0) continue;
            String objId = def.id() + "/" + idx;
            switch (obj.triggerId()) {
                case InteractiveTriggerChannel.CHECKMARK -> {
                    var sig = InteractiveTriggerChannel.checkmark(player, objId);
                    if (ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) {
                        criteria.set(idx, obj.target());
                        progressed = true;
                    }
                }
                case InteractiveTriggerChannel.SUBMIT_ITEM -> {
                    Object rawItem = obj.params().get("item");
                    var matcher = ItemMatcher.parseObject(rawItem);
                    if (!matcher.isValid()) continue;
                    boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                    int needed = (int) Math.ceil(remaining);
                    int avail = InventoryOps.count(inventory, matcher, needed);
                    if (avail <= 0 || (!consume && avail < needed)) continue;
                    var sig = InteractiveTriggerChannel.submit(player, objId, String.valueOf(rawItem), avail);
                    if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) continue;
                    if (!consume || InventoryOps.take(inventory, matcher, avail)) {
                        criteria.set(idx, Math.min(obj.target(), current + avail));
                        progressed = true;
                    }
                }
                case InteractiveTriggerChannel.SUBMIT_EXP -> {
                    boolean levels = isLevelExpMode(obj.params());
                    boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                    int needed = (int) Math.ceil(remaining);
                    int avail = levels ? player.getLevel() : player.calculateTotalExperiencePoints();
                    int take = Math.min(avail, needed);
                    if (take <= 0 || (!consume && avail < needed)) continue;
                    var sig = InteractiveTriggerChannel.submitExp(player, objId, take);
                    if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) continue;
                    if (consume) {
                        if (levels) player.setLevel(avail - take);
                        else player.setExperienceLevelAndProgress(avail - take);
                    }
                    criteria.set(idx, Math.min(obj.target(), current + take));
                    progressed = true;
                }
                case InteractiveTriggerChannel.SUBMIT_CURRENCY -> {
                    String currency = obj.params().get("currency") instanceof String s && !s.isBlank() ? s : null;
                    boolean consume = !Boolean.FALSE.equals(obj.params().get("consume"));
                    var check = new EconomyHelper.CurrencyCheck(currency, BigDecimal.valueOf(remaining));
                    if (!EconomyHelper.hasAll(modes.host, player, List.of(check))) continue;
                    var sig = InteractiveTriggerChannel.submitCurrency(player, objId, currency, remaining);
                    if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) continue;
                    UUID txId = UUID.nameUUIDFromBytes(
                            ("chl-inc/" + owner.type() + "/" + owner.serializedId() + "/" + objId + "/" + now)
                                    .getBytes(StandardCharsets.UTF_8));
                    if (!consume || EconomyHelper.deductAll(modes.host, player, List.of(check), txId, "challenge:" + def.id())) {
                        criteria.set(idx, obj.target());
                        progressed = true;
                    }
                }
                case InteractiveTriggerChannel.NEARBY_SCAN -> {
                    var sig = InteractiveTriggerChannel.nearbyScan(player, objId);
                    if (!ObjectiveMatcher.matches(obj, sig, modes.actions.enrich(sig))) continue;
                    NearbyBlockScanner scanner = snap.scanners().get(obj);
                    if (scanner == null) scanner = new NearbyBlockScanner(obj);
                    if (scanner.matchesAndApply(player)) {
                        criteria.set(idx, obj.target());
                        progressed = true;
                    }
                }
                default -> {}
            }
        }

        if (!progressed) return new IncrementalOutcome(false, false, state.criteria());
        boolean done = ProgressModes.satisfied(def.objectives(), criteria) == def.objectives().size();
        if (!done) {
            storage.putChallenge(owner, def.id(), state.withCriteria(criteria));
        }
        return new IncrementalOutcome(true, done, criteria);
    }

    static boolean hasConsumingObjective(Definition def) {
        for (ObjectiveSpec obj : def.objectives()) {
            switch (obj.triggerId()) {
                case InteractiveTriggerChannel.SUBMIT_ITEM,
                     InteractiveTriggerChannel.SUBMIT_CURRENCY,
                     InteractiveTriggerChannel.SUBMIT_EXP -> {
                    if (!Boolean.FALSE.equals(obj.params().get("consume"))) return true;
                }
                case InteractiveTriggerChannel.NEARBY_SCAN -> {
                    if (Boolean.TRUE.equals(obj.params().get("remove-blocks"))
                            || Boolean.TRUE.equals(obj.params().get("remove-entities"))) {
                        return true;
                    }
                }
                default -> {}
            }
        }
        return false;
    }

    private static boolean isLevelExpMode(Map<String, Object> params) {
        if (Boolean.TRUE.equals(params.get("levels"))) return true;
        Object mode = params.get("mode");
        if (mode == null) mode = params.get("unit");
        if (mode == null) return false;
        String s = mode.toString().trim().toLowerCase(Locale.ROOT);
        return "level".equals(s) || "levels".equals(s);
    }

    private static ItemStack[] cloneContents(ItemStack[] source) {
        ItemStack[] copy = new ItemStack[source.length];
        for (int i = 0; i < source.length; i++) {
            copy[i] = source[i] == null ? null : source[i].clone();
        }
        return copy;
    }

    private static boolean takeFromArray(ItemStack[] storage, ItemMatcher matcher, int needed, boolean consume) {
        int remaining = needed;
        for (int slot = 0; slot < storage.length; slot++) {
            ItemStack item = storage[slot];
            if (!matcher.matches(item)) continue;
            int take = Math.min(remaining, item.getAmount());
            if (consume) {
                storage[slot] = take == item.getAmount() ? null : item.asQuantity(item.getAmount() - take);
            }
            remaining -= take;
            if (remaining == 0) return true;
        }
        return false;
    }
}
