package com.aether.quests.api;

import com.aether.objective.ObjectiveGroup;

import com.aether.action.ConditionExpr;
import com.aether.action.ReactionPlan;
import com.aether.advancement.model.AdvancementNodeDef;
import com.aether.objective.ObjectiveSpec;
import com.aether.objective.SubmitOutcome;
import com.aether.runtime.hub.AetherServiceHub;
import com.aether.runtime.hub.AetherServices;
import com.aether.text.placeholder.registry.CompiledExpansion;
import com.aether.text.placeholder.registry.PlaceholderModuleBuilder;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public interface QuestService {
    String ID_PATTERN = "[a-z0-9_.:/-]{1,96}";

    enum Status {
        LOCKED,
        AVAILABLE,
        ACTIVE,
        COMPLETED,
        FAILED,
        EXPIRED,
        COOLDOWN
    }

    record Category(
            String id,
            String owner,
            @Nullable String permission,
            int questLimit,
            Map<String, Integer> permissionLimits,
            ConditionExpr requirements,
            @Nullable String title,
            @Nullable String description,
            @Nullable String icon,
            boolean enabled
    ) {
        public Category {
            if (id == null || !id.matches(ID_PATTERN) || questLimit < 0) {
                throw new IllegalArgumentException("Invalid quest category: " + id);
            }
            owner = owner == null ? "" : owner.trim().toLowerCase(Locale.ROOT);
            permission = permission == null || permission.isBlank() ? null : permission.trim();
            permissionLimits = permissionLimits == null ? Map.of() : Map.copyOf(permissionLimits);
            for (var entry : permissionLimits.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null || entry.getValue() < 0) {
                    throw new IllegalArgumentException("Invalid permission limit in category " + id);
                }
            }
            requirements = requirements == null ? ConditionExpr.ALWAYS_TRUE : requirements;
        }
    }

    record Stage(
            String id,
            List<ObjectiveSpec> objectives,
            com.aether.objective.ObjectiveGroup mode,
            int minObjectives,
            boolean atomicSubmit,
            ReactionPlan onComplete,
            @Nullable String title,
            @Nullable String description
    ) {
        public Stage(
                String id,
                List<ObjectiveSpec> objectives,
                com.aether.objective.ObjectiveGroup mode,
                int minObjectives,
                ReactionPlan onComplete,
                @Nullable String title,
                @Nullable String description
        ) {
            this(id, objectives, mode, minObjectives, false, onComplete, title, description);
        }

        public Stage {
            id = id == null ? "" : id.trim();
            objectives = objectives == null ? List.of() : List.copyOf(objectives);
            mode = mode == null ? com.aether.objective.ObjectiveGroup.ALL : mode;
            if (objectives.isEmpty() || objectives.size() > 64) {
                throw new IllegalArgumentException("Invalid quest stage objective count");
            }
            if (mode == com.aether.objective.ObjectiveGroup.MIN && (minObjectives < 1 || minObjectives > objectives.size())) {
                throw new IllegalArgumentException("Invalid minObjectives for MIN stage: " + minObjectives);
            }
            onComplete = onComplete == null ? ReactionPlan.EMPTY : onComplete;
        }

        public double totalTarget() {
            double sum = 0.0;
            for (ObjectiveSpec spec : objectives) {
                sum += spec.target();
            }
            return sum;
        }
    }

    record TimeWindow(@Nullable Instant from, @Nullable Instant until) {
        public TimeWindow {
            if (from != null && until != null && !from.isBefore(until)) {
                throw new IllegalArgumentException("TimeWindow from must be strictly before until");
            }
        }

        public boolean isOpen(Instant now) {
            Objects.requireNonNull(now, "now");
            return (from == null || !now.isBefore(from)) && (until == null || now.isBefore(until));
        }

        public long closesAtMillis() {
            return until == null ? Long.MAX_VALUE : until.toEpochMilli();
        }
    }

    record Definition(
            String id,
            String owner,
            String category,
            ScopeType scope,
            List<Stage> stages,
            boolean autoStart,
            boolean cancellable,
            boolean countsTowardsLimit,
            long timeLimitMillis,
            @Nullable TimeWindow timeWindow,
            boolean repeatable,
            long cooldownMillis,
            int points,
            ConditionExpr requirements,
            ReactionPlan startActions,
            ReactionPlan cancelActions,
            ReactionPlan expiryActions,
            ReactionPlan rewards,
            ReactionPlan onDeny,
            @Nullable String title,
            @Nullable String description,
            @Nullable String icon,
            boolean enabled
    ) {
        public Definition {
            if (id == null || !id.matches(ID_PATTERN)) {
                throw new IllegalArgumentException("Invalid quest ID: " + id);
            }
            Objects.requireNonNull(scope, "scope");
            stages = stages == null ? List.of() : List.copyOf(stages);
            if (stages.isEmpty() || timeLimitMillis < 0 || cooldownMillis < 0 || points < 0) {
                throw new IllegalArgumentException("Invalid quest definition: " + id);
            }
            owner = owner == null ? "" : owner.trim().toLowerCase(Locale.ROOT);
            category = category == null ? "" : category.trim();
            requirements = requirements == null ? ConditionExpr.ALWAYS_TRUE : requirements;
            startActions = startActions == null ? ReactionPlan.EMPTY : startActions;
            cancelActions = cancelActions == null ? ReactionPlan.EMPTY : cancelActions;
            expiryActions = expiryActions == null ? ReactionPlan.EMPTY : expiryActions;
            rewards = rewards == null ? ReactionPlan.EMPTY : rewards;
            onDeny = onDeny == null ? ReactionPlan.EMPTY : onDeny;
        }
    }

    record PoolEntry(String questId, double weight) {
        public PoolEntry {
            if (questId == null || questId.isBlank() || !Double.isFinite(weight) || weight <= 0.0) {
                throw new IllegalArgumentException("Invalid pool entry: " + questId + " (" + weight + ")");
            }
            questId = questId.trim();
        }
    }

    record Pool(
            String id,
            String owner,
            ScopeType scope,
            String schedule,
            int drawCount,
            boolean noRepeatLast,
            List<PoolEntry> entries,
            boolean enabled
    ) {
        public Pool {
            if (id == null || !id.matches(ID_PATTERN) || schedule == null || schedule.isBlank() || drawCount < 1) {
                throw new IllegalArgumentException("Invalid quest pool: " + id);
            }
            Objects.requireNonNull(scope, "scope");
            owner = owner == null ? "" : owner.trim().toLowerCase(Locale.ROOT);
            schedule = schedule.trim();
            entries = entries == null ? List.of() : List.copyOf(entries);
            if (entries.isEmpty()) {
                throw new IllegalArgumentException("Quest pool must have at least one entry: " + id);
            }
        }
    }

    record Pack(List<Category> categories, List<Definition> quests, List<Pool> pools) {
        public Pack {
            categories = categories == null ? List.of() : List.copyOf(categories);
            quests = quests == null ? List.of() : List.copyOf(quests);
            pools = pools == null ? List.of() : List.copyOf(pools);
        }
    }

    record View(
            Definition definition,
            Status status,
            int stageIndex,
            int completions,
            long startedAt,
            long expiresAt,
            long cooldownUntil,
            double current,
            double target,
            List<Double> stageObjectiveProgress
    ) {
        public View {
            stageObjectiveProgress = stageObjectiveProgress == null ? List.of() : List.copyOf(stageObjectiveProgress);
        }
    }

    static @Nullable QuestService find(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        QuestService service = AetherServiceHub.forPlugin(owner).findEngine(QuestService.class);
        if (service != null) return service;
        return AetherServices.find(QuestService.class);
    }

    AutoCloseable registerPack(Plugin owner, String sourceId, Pack pack);

    ValidationReport validatePack(Pack pack, Set<String> knownCategories, Set<String> knownQuests);

    List<Category> categories();

    List<Definition> definitions();

    List<Pool> pools();

    @Nullable Definition definition(String id);

    @Nullable Category category(String id);

    @Nullable Pool pool(String id);

    @Nullable View view(UUID playerId, String questId);

    List<View> views(UUID playerId);

    int activeCount(UUID playerId);

    int questLimit(UUID playerId, @Nullable String categoryId);

    int completedCount(UUID playerId);

    boolean start(Player player, String questId);

    boolean cancel(Player player, String questId);

    SubmitOutcome submit(Player player, String questId);

    SubmitOutcome submit(Player player, String questId, @Nullable Integer objectiveIndex);

    boolean complete(UUID playerId, String questId);

    boolean revoke(UUID playerId, String questId);

    boolean fail(UUID playerId, String questId);

    boolean setProgress(UUID playerId, String questId, @Nullable Integer objectiveIndex, double amount, boolean relative);

    void setEnabledOverride(String id, @Nullable Boolean enabled);

    boolean isEnabled(Definition definition);

    CompletableFuture<Void> resetScope(ScopeType scope, Object scopeKey, @Nullable String questId);

    List<String> poolAssignment(String poolId, UUID playerId);

    boolean rerollPool(String poolId, @Nullable Object scopeKey);

    long poolResetInMillis(String poolId, UUID playerId);

    CompiledExpansion.Module bindPlaceholders(String ownerId, PlaceholderModuleBuilder builder);
}
