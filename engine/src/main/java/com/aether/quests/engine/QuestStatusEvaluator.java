package com.aether.quests.engine;

import com.aether.action.ConditionExpr;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.quests.api.QuestService.Category;
import com.aether.quests.api.QuestService.Definition;
import com.aether.quests.api.QuestService.Pool;
import com.aether.quests.api.QuestService.Stage;
import com.aether.quests.api.QuestService.Status;
import com.aether.quests.api.QuestService.View;
import com.aether.quests.engine.ProgressStorage.ActiveQuestState;
import com.aether.quests.engine.ProgressStorage.Owner;
import com.aether.quests.engine.ProgressStorage.QuestHistoryState;
import com.aether.quests.engine.QuestCatalogCompiler.Catalog;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Quest status evaluation, view projection, and category/global limit calculation extracted from {@link QuestEngine}.
 */
final class QuestStatusEvaluator {

    private final ProgressModes modes;
    private final ProgressStorage storage;
    private final RotationScheduler rotations;
    private final int defaultLimit;
    private final Predicate<Category> categoryEnabled;
    private final Predicate<Pool> poolEnabled;
    private final BiPredicate<Catalog, Definition> questEnabledIn;
    private final Predicate<String> questIdEnabled;

    QuestStatusEvaluator(
            ProgressModes modes,
            ProgressStorage storage,
            RotationScheduler rotations,
            int defaultLimit,
            Predicate<Category> categoryEnabled,
            Predicate<Pool> poolEnabled,
            BiPredicate<Catalog, Definition> questEnabledIn,
            Predicate<String> questIdEnabled
    ) {
        this.modes = modes;
        this.storage = storage;
        this.rotations = rotations;
        this.defaultLimit = defaultLimit;
        this.categoryEnabled = categoryEnabled;
        this.poolEnabled = poolEnabled;
        this.questEnabledIn = questEnabledIn;
        this.questIdEnabled = questIdEnabled;
    }

    View buildView(Catalog snap, Definition def, UUID playerId, @Nullable Player online, long now) {
        Owner owner = modes.owner(playerId, def.scope());
        if (owner == null) {
            return new View(def, Status.LOCKED, -1, 0, 0L, 0L, 0L, 0.0, def.stages().getFirst().totalTarget(), List.of());
        }
        String validInstanceId = "";
        boolean allowedByPool = true;
        Pool pool = rotations.poolForQuest(def.id());
        if (pool != null) {
            var sel = rotations.selectionForQuest(owner, def.id(), now, questIdEnabled, poolEnabled.test(pool));
            if (sel == null || !sel.quests().contains(def.id())) {
                allowedByPool = false;
            } else {
                validInstanceId = sel.poolInstanceId();
            }
        }
        ActiveQuestState active = storage.getActiveQuest(owner, def.id());
        QuestHistoryState history = storage.getQuestHistory(owner, def.id());
        Status status = allowedByPool
                ? evaluateStatus(snap, def, owner, active, history, online, now, validInstanceId)
                : Status.LOCKED;

        if (status == Status.ACTIVE && active != null && active.stageIndex() >= 0 && active.stageIndex() < def.stages().size()) {
            Stage stage = def.stages().get(active.stageIndex());
            return new View(def, Status.ACTIVE, active.stageIndex(), history.completionCount(),
                    active.startedAt(), active.expiresAt(), history.cooldownUntil(),
                    sumCriteria(stage.objectives(), active.criteria()), stage.totalTarget(), active.criteria());
        }
        double target = def.stages().getFirst().totalTarget();
        double current = status == Status.COMPLETED ? target : 0.0;
        return new View(def, status, -1, history.completionCount(), 0L, 0L,
                history.cooldownUntil(), current, target, List.of());
    }

    Status evaluateStatus(Catalog snap, Definition def, Owner owner,
                          @Nullable ActiveQuestState active, QuestHistoryState history,
                          @Nullable Player player, long now, String expectedPoolInstanceId) {
        if (active != null && (expectedPoolInstanceId.isEmpty() || expectedPoolInstanceId.equals(active.poolInstanceId()))) {
            if (active.expiresAt() > 0L && active.expiresAt() <= now) {
                return Status.EXPIRED;
            }
            return Status.ACTIVE;
        }
        if (!def.repeatable()) {
            if (history.completionCount() > 0 || history.lastStatus() == Status.COMPLETED) return Status.COMPLETED;
            if (history.lastStatus() == Status.EXPIRED) return Status.EXPIRED;
            if (history.lastStatus() == Status.FAILED) return Status.FAILED;
        }
        if (history.cooldownUntil() > now) {
            return Status.COOLDOWN;
        }
        if (!questEnabledIn.test(snap, def)) {
            return Status.LOCKED;
        }
        if (def.timeWindow() != null && !def.timeWindow().isOpen(Instant.ofEpochMilli(now))) {
            return Status.LOCKED;
        }
        if (!def.category().isEmpty()) {
            Category cat = snap.categoriesById().get(def.category());
            if (cat == null || !categoryEnabled.test(cat)) return Status.LOCKED;
            if (cat.permission() != null && (player == null || !player.hasPermission(cat.permission()))) return Status.LOCKED;
            if (cat.requirements() != ConditionExpr.ALWAYS_TRUE
                    && (player == null || !cat.requirements().test(modes.context(player, cat.id(), owner)))) {
                return Status.LOCKED;
            }
        }
        if (def.requirements() != ConditionExpr.ALWAYS_TRUE) {
            if (player == null || !def.requirements().test(modes.context(player, def.id(), owner))) return Status.LOCKED;
        }
        return Status.AVAILABLE;
    }

    boolean hasLimitCapacity(Catalog snap, Player player, Definition def, long now) {
        UUID playerId = player.getUniqueId();
        int globalLimit = resolveEffectiveGlobalLimit(snap, player);
        int activeTotal = countActiveLimited(snap, playerId, null, now);
        if (activeTotal >= globalLimit) return false;
        if (!def.category().isEmpty()) {
            Category cat = snap.categoriesById().get(def.category());
            if (cat != null && (cat.questLimit() > 0 || !cat.permissionLimits().isEmpty())) {
                int catLimit = resolveCategoryLimit(cat, player);
                if (catLimit > 0 && countActiveLimited(snap, playerId, cat.id(), now) >= catLimit) {
                    return false;
                }
            }
        }
        return true;
    }

    int resolveQuestLimit(Catalog snap, @Nullable Player player, @Nullable String categoryId) {
        if (categoryId != null && !categoryId.isBlank()) {
            Category cat = snap.categoriesById().get(categoryId);
            if (cat != null) {
                int catLimit = resolveCategoryLimit(cat, player);
                return catLimit > 0 ? catLimit : resolveEffectiveGlobalLimit(snap, player);
            }
        }
        return resolveEffectiveGlobalLimit(snap, player);
    }

    int resolveEffectiveGlobalLimit(Catalog snap, @Nullable Player player) {
        int limit = defaultLimit;
        if (player != null) {
            for (Category cat : snap.categoriesById().values()) {
                int permLimit = highestPermissionLimit(cat, player);
                if (permLimit > limit) limit = permLimit;
            }
        }
        return limit;
    }

    int countActiveLimited(Catalog snap, UUID playerId, @Nullable String categoryFilter, long now) {
        int count = 0;
        for (Definition def : snap.defsById().values()) {
            if (!def.countsTowardsLimit()) continue;
            if (categoryFilter != null && !categoryFilter.equals(def.category())) continue;
            Owner owner = modes.owner(playerId, def.scope());
            if (owner == null) continue;
            ActiveQuestState active = storage.getActiveQuest(owner, def.id());
            if (active != null && (active.expiresAt() == 0L || active.expiresAt() > now)) {
                count++;
            }
        }
        return count;
    }

    static boolean stageSatisfied(Stage stage, List<Double> criteria) {
        int needed = switch (stage.mode()) {
            case ALL -> stage.objectives().size();
            case ANY -> 1;
            case MIN -> stage.minObjectives();
        };
        return ProgressModes.satisfied(stage.objectives(), criteria) >= needed;
    }

    static double sumCriteria(List<ObjectiveSpec> objectives, List<Double> criteria) {
        double sum = 0.0;
        for (int i = 0; i < objectives.size(); i++) {
            double v = i < criteria.size() ? criteria.get(i) : 0.0;
            sum += Math.min(v, objectives.get(i).target());
        }
        return sum;
    }

    private int resolveCategoryLimit(Category cat, @Nullable Player player) {
        int base = cat.questLimit();
        int permLimit = player == null ? 0 : highestPermissionLimit(cat, player);
        if (permLimit > 0) return Math.max(base, permLimit);
        return base;
    }

    private static int highestPermissionLimit(Category cat, Player player) {
        int best = 0;
        for (var entry : cat.permissionLimits().entrySet()) {
            if (player.hasPermission(entry.getKey()) && entry.getValue() > best) {
                best = entry.getValue();
            }
        }
        return best;
    }
}
