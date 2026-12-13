package com.aether.quests.api;

import com.aether.action.ConditionExpr;
import com.aether.action.ReactionPlan;
import com.aether.advancement.model.MemberLeavePolicy;
import com.aether.advancement.model.TeamDisbandPolicy;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.runtime.hub.AetherServiceHub;
import com.aether.text.placeholder.registry.CompiledExpansion;
import com.aether.text.placeholder.registry.PlaceholderModuleBuilder;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public interface ChallengeService {
    String ID_PATTERN = "[a-z0-9_.:/-]{1,96}";

    record Tier(
            String id,
            String owner,
            int order,
            int waiver,
            ScopeType scope,
            ConditionExpr requirements,
            ReactionPlan tierRewards,
            @Nullable String title,
            @Nullable String description,
            @Nullable String icon,
            @Nullable String lockedIcon,
            boolean enabled
    ) {
        public Tier {
            if (id == null || !id.matches(ID_PATTERN) || waiver < 0) {
                throw new IllegalArgumentException("Invalid challenge tier: " + id);
            }
            Objects.requireNonNull(scope, "scope");
            owner = owner == null ? "" : owner.trim().toLowerCase(Locale.ROOT);
            requirements = requirements == null ? ConditionExpr.ALWAYS_TRUE : requirements;
            tierRewards = tierRewards == null ? ReactionPlan.EMPTY : tierRewards;
        }
    }

    record Definition(
            String id,
            String owner,
            String tierId,
            ScopeType scope,
            List<ObjectiveSpec> objectives,
            boolean atomicSubmit,
            boolean repeatable,
            int maxTimes,
            long cooldownMillis,
            int points,
            ReactionPlan firstRewards,
            ReactionPlan repeatRewards,
            ReactionPlan onComplete,
            ReactionPlan onDeny,
            ReactionPlan onCooldown,
            ReactionPlan onMaxTimes,
            ConditionExpr requirements,
            double minOnlineRatio,
            MemberLeavePolicy leavePolicy,
            TeamDisbandPolicy disbandPolicy,
            @Nullable String title,
            @Nullable String description,
            @Nullable String icon,
            boolean enabled
    ) {
        public Definition {
            if (id == null || !id.matches(ID_PATTERN)) {
                throw new IllegalArgumentException("Invalid challenge ID: " + id);
            }
            Objects.requireNonNull(scope, "scope");
            objectives = objectives == null ? List.of() : List.copyOf(objectives);
            if (objectives.isEmpty() || objectives.size() > 64) {
                throw new IllegalArgumentException("Invalid challenge objective count for " + id);
            }
            if (maxTimes < 0 || cooldownMillis < 0 || points < 0) {
                throw new IllegalArgumentException("Invalid challenge limits/points for " + id);
            }
            if (!Double.isFinite(minOnlineRatio) || minOnlineRatio < 0.0 || minOnlineRatio > 1.0) {
                throw new IllegalArgumentException("minOnlineRatio must be in [0, 1] for " + id);
            }
            owner = owner == null ? "" : owner.trim().toLowerCase(Locale.ROOT);
            tierId = tierId == null ? "" : tierId.trim();
            firstRewards = firstRewards == null ? ReactionPlan.EMPTY : firstRewards;
            repeatRewards = repeatRewards == null ? ReactionPlan.EMPTY : repeatRewards;
            onComplete = onComplete == null ? ReactionPlan.EMPTY : onComplete;
            onDeny = onDeny == null ? ReactionPlan.EMPTY : onDeny;
            onCooldown = onCooldown == null ? ReactionPlan.EMPTY : onCooldown;
            onMaxTimes = onMaxTimes == null ? ReactionPlan.EMPTY : onMaxTimes;
            requirements = requirements == null ? ConditionExpr.ALWAYS_TRUE : requirements;
            leavePolicy = leavePolicy == null ? MemberLeavePolicy.KEEP : leavePolicy;
            disbandPolicy = disbandPolicy == null ? TeamDisbandPolicy.RESET : disbandPolicy;
        }

        public double totalTarget() {
            double sum = 0.0;
            for (ObjectiveSpec spec : objectives) {
                sum += spec.target();
            }
            return sum;
        }
    }

    record Pack(List<Tier> tiers, List<Definition> challenges) {
        public Pack {
            tiers = tiers == null ? List.of() : List.copyOf(tiers);
            challenges = challenges == null ? List.of() : List.copyOf(challenges);
        }
    }

    record TierView(Tier tier, int completed, int total, boolean unlocked, int waiverLeft) {}

    record View(
            Definition definition,
            int completions,
            long cooldownUntil,
            boolean unlocked,
            boolean canSubmit,
            double current,
            double target,
            List<Double> objectiveProgress
    ) {
        public View {
            objectiveProgress = objectiveProgress == null ? List.of() : List.copyOf(objectiveProgress);
        }
    }

    record SubmitOutcome(boolean success, int completedTimes, int overflowCount, String reason) {
        public static final String REASON_OK = "OK";
        public static final String REASON_LOCKED = "LOCKED";
        public static final String REASON_DISABLED = "DISABLED";
        public static final String REASON_DENIED = "DENIED";
        public static final String REASON_COOLDOWN = "COOLDOWN";
        public static final String REASON_MAX_TIMES = "MAX_TIMES";
        public static final String REASON_INSUFFICIENT = "INSUFFICIENT";
        public static final String REASON_ONLINE_RATIO = "ONLINE_RATIO";
        public static final String REASON_CONTRIBUTE_DENIED = "CONTRIBUTE_DENIED";
        public static final String REASON_INVALID = "INVALID";

        public SubmitOutcome {
            reason = reason == null ? REASON_INVALID : reason;
        }

        public static SubmitOutcome ok(int completedTimes, int overflowCount) {
            return new SubmitOutcome(true, completedTimes, overflowCount, REASON_OK);
        }

        public static SubmitOutcome fail(String reason) {
            return new SubmitOutcome(false, 0, 0, reason);
        }
    }

    static @Nullable ChallengeService find(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        ChallengeService service = AetherServiceHub.forPlugin(owner).findEngine(ChallengeService.class);
        if (service != null) return service;
        return owner.getServer() == null ? null : owner.getServer().getServicesManager().load(ChallengeService.class);
    }

    AutoCloseable registerPack(Plugin owner, String sourceId, Pack pack);

    ValidationReport validatePack(Pack pack, Set<String> knownTiers);

    List<Tier> tiers();

    List<Definition> definitions();

    @Nullable Definition definition(String id);

    @Nullable Tier tier(String id);

    @Nullable TierView tierView(UUID playerId, String tierId);

    @Nullable View view(UUID playerId, String challengeId);

    List<View> views(UUID playerId);

    SubmitOutcome submit(Player player, String challengeId, int times);

    boolean complete(UUID playerId, String challengeId);

    boolean revoke(UUID playerId, String challengeId);

    boolean setProgress(UUID playerId, String challengeId, @Nullable Integer objectiveIndex, double amount, boolean relative);

    void setEnabledOverride(String id, @Nullable Boolean enabled);

    boolean isEnabled(Definition definition);

    boolean isTierEnabled(Tier tier);

    CompletableFuture<Void> resetScope(ScopeType scope, Object scopeKey, @Nullable String challengeId);

    CompiledExpansion.Module bindPlaceholders(String ownerId, PlaceholderModuleBuilder builder);
}
