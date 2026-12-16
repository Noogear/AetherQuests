package com.aether.quests.plugin;

import com.aether.objective.ObjectiveGroup;

import com.aether.action.ActionRegistry;
import com.aether.action.ConditionExpr;
import com.aether.action.ReactionPlan;
import com.aether.action.ReactionSpec;
import com.aether.trigger.filter.AntiAbusePolicy;
import org.bukkit.GameMode;
import java.util.EnumSet;
import java.util.Set;
import com.aether.advancement.config.DeclarativeAdvancementLoader;
import com.aether.action.GroupDefinitions;
import com.aether.objective.ValidationDiagnostic;
import com.aether.advancement.model.AdvancementNodeDef;
import com.aether.advancement.model.AdvancementNodeDef.ClaimMode;
import com.aether.advancement.model.MemberLeavePolicy;
import com.aether.advancement.model.PointMilestoneDef;
import com.aether.advancement.model.TeamDisbandPolicy;
import com.aether.objective.ObjectiveSpec;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.QuestService;
import com.aether.quests.engine.ProgressFeedbackHud;
import com.aether.quests.engine.ProgressModes;
import com.aether.trigger.action.TriggerActionLibrary;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.configuration.ConfigurationSection;
import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigNode;
import com.aether.config.yaml.YamlFormat;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public final class ProgressDefinitions {
    public static final String LOCAL_OWNER = "aetherquests";
    private static final List<String> DEFAULT_ALIASES = List.of("adv", "achievements", "challenges", "quests");
    private static final DateTimeFormatter LOCAL_DATETIME_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter LOCAL_DATETIME_MINUTES = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public record PluginConfig(
            String locale,
            List<String> aliases,
            boolean advancementsEnabled,
            boolean challengesEnabled,
            boolean questsEnabled,
            DeclarativeAdvancementLoader.Settings advancementSettings,
            ProgressModes.Config modesConfig,
            GroupDefinitions groups,
            Set<GameMode> ignoredGameModes
    ) {
        public static final PluginConfig DEFAULT = new PluginConfig(
                "zh_CN",
                DEFAULT_ALIASES,
                true,
                true,
                true,
                DeclarativeAdvancementLoader.Settings.DEFAULT,
                ProgressModes.Config.DEFAULT,
                GroupDefinitions.EMPTY,
                AntiAbusePolicy.DEFAULT_IGNORED_GAME_MODES
        );

        public PluginConfig {
            locale = locale == null || locale.isBlank() ? "zh_CN" : locale.trim();
            aliases = aliases == null ? DEFAULT_ALIASES : List.copyOf(aliases);
            advancementSettings = advancementSettings == null
                    ? DeclarativeAdvancementLoader.Settings.DEFAULT : advancementSettings;
            modesConfig = modesConfig == null ? ProgressModes.Config.DEFAULT : modesConfig;
            groups = groups == null ? GroupDefinitions.EMPTY : groups;
            ignoredGameModes = ignoredGameModes == null
                    ? AntiAbusePolicy.DEFAULT_IGNORED_GAME_MODES : Set.copyOf(ignoredGameModes);
        }
    }

    public record ConfigLoadResult(PluginConfig config, List<ValidationDiagnostic> errors) {
        public ConfigLoadResult {
            config = Objects.requireNonNull(config, "config");
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    public record LoadedDefinitions(
            ChallengeService.Pack challenges,
            QuestService.Pack quests,
            List<ValidationDiagnostic> errors
    ) {
        public LoadedDefinitions {
            challenges = Objects.requireNonNull(challenges, "challenges");
            quests = Objects.requireNonNull(quests, "quests");
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    public record ChallengeLoadResult(ChallengeService.Pack pack, List<ValidationDiagnostic> errors) {
        public ChallengeLoadResult {
            pack = Objects.requireNonNull(pack, "pack");
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    public record QuestLoadResult(QuestService.Pack pack, List<ValidationDiagnostic> errors) {
        public QuestLoadResult {
            pack = Objects.requireNonNull(pack, "pack");
            errors = errors == null ? List.of() : List.copyOf(errors);
        }

        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    private final ActionRegistry actions;
    private final com.aether.objective.ObjectiveParser objectives;

    public ProgressDefinitions(ActionRegistry actions, com.aether.objective.ObjectiveParser objectives) {
        this.actions = Objects.requireNonNull(actions, "actions");
        this.objectives = Objects.requireNonNull(objectives, "objectives");
    }

    public ConfigLoadResult readConfig(Path configFile) {
        if (configFile == null || Files.notExists(configFile)) {
            return new ConfigLoadResult(PluginConfig.DEFAULT, List.of());
        }
        var errors = new ArrayList<ValidationDiagnostic>();
        Map<String, Object> root;
        try (var reader = Files.newBufferedReader(configFile, StandardCharsets.UTF_8)) {
            root = parseYamlMap("config.yml", reader);
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", "", "YAML syntax error: " + error.getMessage()));
            return new ConfigLoadResult(PluginConfig.DEFAULT, errors);
        }

        GroupDefinitions groups = GroupDefinitions.EMPTY;
        try {
            groups = GroupDefinitions.parse(root.get("condition-groups"), root.get("reward-groups"));
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", "condition-groups/reward-groups", error.getMessage()));
        }

        String locale = text(root, "locale", "zh_CN");

        List<String> aliases = DEFAULT_ALIASES;
        try {
            Map<String, Object> cmdSec = optionalMap(root.get("command"));
            Object rawAliases = cmdSec.containsKey("aliases") ? cmdSec.get("aliases") : root.get("aliases");
            if (rawAliases != null) {
                var parsed = new ArrayList<String>();
                for (Object item : list(rawAliases)) {
                    String alias = String.valueOf(item).trim().toLowerCase(Locale.ROOT);
                    if (!alias.isEmpty()) parsed.add(alias);
                }
                aliases = parsed;
            }
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", "command.aliases", error.getMessage()));
        }

        Map<String, Object> rewardsSec = safeMap(root.get("rewards"), "rewards", errors);
        Map<String, Object> advSec = safeMap(root.get("advancements"), "advancements", errors);
        Map<String, Object> chlSec = safeMap(root.get("challenges"), "challenges", errors);
        Map<String, Object> qstSec = safeMap(root.get("quests"), "quests", errors);
        Map<String, Object> hudSec = safeMap(root.get("hud"), "hud", errors);
        Map<String, Object> lbSec = safeMap(root.get("leaderboard"), "leaderboard", errors);

        ClaimMode claimMode = ClaimMode.AUTO;
        try {
            Object rawClaimMode = rewardsSec.containsKey("default-claim-mode")
                    ? rewardsSec.get("default-claim-mode") : root.get("claim-mode");
            claimMode = enumValue(ClaimMode.class, rawClaimMode, ClaimMode.AUTO);
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", "rewards.default-claim-mode", error.getMessage()));
        }

        String overflowChannel = rewardsSec.containsKey("overflow-channel")
                ? text(rewardsSec, "overflow-channel", "claim_box")
                : text(root, "overflow-channel", "claim_box");

        boolean advEnabled = safeBool(advSec, "enabled", true, "advancements.enabled", errors);
        boolean hideVanilla = advSec.containsKey("hide-vanilla-tabs")
                ? safeBool(advSec, "hide-vanilla-tabs", false, "advancements.hide-vanilla-tabs", errors)
                : safeBool(root, "hide-vanilla-tabs", false, "hide-vanilla-tabs", errors);
        String silhouetteIcon = advSec.containsKey("silhouette-icon")
                ? text(advSec, "silhouette-icon", "GRAY_DYE")
                : text(root, "silhouette-icon", "GRAY_DYE");

        var milestones = new ArrayList<PointMilestoneDef>();
        Object rawMilestones = advSec.containsKey("point-milestones")
                ? advSec.get("point-milestones") : root.get("milestones");
        if (rawMilestones != null) {
            try {
                List<?> list = list(rawMilestones);
                for (int i = 0; i < list.size(); i++) {
                    try {
                        Map<String, Object> entry = map(list.get(i));
                        int pts = integer(entry, "points", 0);
                        String title = text(entry, "title", "");
                        ClaimMode mMode = enumValue(ClaimMode.class, entry.get("claim-mode"), claimMode);
                        String mOverflow = text(entry, "overflow-channel", overflowChannel);
                        ReactionPlan mRewards = compileReactions(entry.get("rewards"), groups);
                        milestones.add(new PointMilestoneDef(pts, title, mMode, mOverflow, mRewards));
                    } catch (Exception entryErr) {
                        errors.add(ValidationDiagnostic.error("config.yml",
                                "advancements.point-milestones[" + i + "]", entryErr.getMessage()));
                    }
                }
            } catch (Exception listErr) {
                errors.add(ValidationDiagnostic.error("config.yml", "advancements.point-milestones", listErr.getMessage()));
            }
        }

        boolean chlEnabled = safeBool(chlSec, "enabled", true, "challenges.enabled", errors);
        int maxBatch = safeInt(chlSec, "max-batch", 64, 1, "challenges.max-batch", errors);

        boolean qstEnabled = safeBool(qstSec, "enabled", true, "quests.enabled", errors);
        int questLimit = qstSec.containsKey("quest-limit")
                ? safeInt(qstSec, "quest-limit", 5, 1, "quests.quest-limit", errors)
                : safeInt(root, "quest-limit", 5, 1, "quest-limit", errors);

        ProgressFeedbackHud.Mode hudMode = ProgressFeedbackHud.Mode.ACTIONBAR;
        try {
            if (hudSec.containsKey("mode")) {
                hudMode = enumValue(ProgressFeedbackHud.Mode.class, hudSec.get("mode"), ProgressFeedbackHud.Mode.ACTIONBAR);
            }
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", "hud.mode", error.getMessage()));
        }
        long hudThrottleMs = 400L;
        try {
            if (hudSec.containsKey("throttle-ms")) {
                hudThrottleMs = longVal(hudSec, "throttle-ms", 400L);
                if (hudThrottleMs < 0L) throw new IllegalArgumentException("hud.throttle-ms must be >= 0");
            }
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", "hud.throttle-ms", error.getMessage()));
        }

        ZoneId zoneId = ZoneId.systemDefault();
        try {
            String rawZone = text(lbSec, "timezone", "system").trim();
            if (!rawZone.isEmpty() && !"system".equalsIgnoreCase(rawZone)) {
                zoneId = ZoneId.of(rawZone);
            }
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", "leaderboard.timezone", error.getMessage()));
        }
        int defaultPointsIfZero = safeInt(lbSec, "default-points-if-zero", 0, 0,
                "leaderboard.default-points-if-zero", errors);

        Set<GameMode> ignoredGameModes = AntiAbusePolicy.DEFAULT_IGNORED_GAME_MODES;
        try {
            Map<String, Object> abuseSec = safeMap(root.get("anti-abuse"), "anti-abuse", errors);
            if (abuseSec.containsKey("ignore-game-modes")) {
                var parsed = EnumSet.noneOf(GameMode.class);
                for (Object item : list(abuseSec.get("ignore-game-modes"))) {
                    parsed.add(GameMode.valueOf(String.valueOf(item).trim().toUpperCase(Locale.ROOT)));
                }
                ignoredGameModes = Set.copyOf(parsed);
            }
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", "anti-abuse.ignore-game-modes", error.getMessage()));
        }

        var advSettings = new DeclarativeAdvancementLoader.Settings(
                hideVanilla, claimMode, overflowChannel, silhouetteIcon, milestones);
        var modesConfig = new ProgressModes.Config(
                questLimit, maxBatch, zoneId, hudThrottleMs, hudMode, defaultPointsIfZero);
        var pluginConfig = new PluginConfig(
                locale, aliases, advEnabled, chlEnabled, qstEnabled, advSettings, modesConfig, groups, ignoredGameModes);
        return new ConfigLoadResult(pluginConfig, errors);
    }

    public LoadedDefinitions read(Path root, @Nullable GroupDefinitions groups) {
        return read(root, LOCAL_OWNER, groups, ZoneId.systemDefault());
    }

    public LoadedDefinitions read(Path root, String owner, @Nullable GroupDefinitions groups, ZoneId zone) {
        GroupDefinitions effectiveGroups = groups == null ? GroupDefinitions.EMPTY : groups;
        ZoneId effectiveZone = zone == null ? ZoneId.systemDefault() : zone;
        ChallengeLoadResult challenges = readChallenges(root, owner, effectiveGroups);
        QuestLoadResult quests = readQuests(root, owner, effectiveGroups, effectiveZone);
        var allErrors = new ArrayList<ValidationDiagnostic>(challenges.errors().size() + quests.errors().size());
        allErrors.addAll(challenges.errors());
        allErrors.addAll(quests.errors());
        return new LoadedDefinitions(challenges.pack(), quests.pack(), allErrors);
    }

    public ChallengeLoadResult readChallenges(Path root, String owner, @Nullable GroupDefinitions groups) {
        GroupDefinitions effectiveGroups = groups == null ? GroupDefinitions.EMPTY : groups;
        var errors = new ArrayList<ValidationDiagnostic>();
        List<ChallengeService.Tier> tiers = readDirectory(root, root.resolve("challenges/tiers"),
                node -> tier(node, owner, effectiveGroups), errors);
        List<ChallengeService.Definition> items = readDirectory(root, root.resolve("challenges/items"),
                node -> challenge(node, owner, effectiveGroups), errors);
        return new ChallengeLoadResult(new ChallengeService.Pack(tiers, items), errors);
    }

    public QuestLoadResult readQuests(Path root, String owner, @Nullable GroupDefinitions groups, ZoneId zone) {
        GroupDefinitions effectiveGroups = groups == null ? GroupDefinitions.EMPTY : groups;
        ZoneId effectiveZone = zone == null ? ZoneId.systemDefault() : zone;
        var errors = new ArrayList<ValidationDiagnostic>();
        List<QuestService.Category> categories = readDirectory(root, root.resolve("quests/categories"),
                node -> category(node, owner, effectiveGroups), errors);
        List<QuestService.Definition> defs = readDirectory(root, root.resolve("quests/definitions"),
                node -> quest(node, owner, effectiveGroups, effectiveZone), errors);
        List<QuestService.Pool> pools = readDirectory(root, root.resolve("quests/pools"),
                node -> pool(node, owner), errors);
        return new QuestLoadResult(new QuestService.Pack(categories, defs, pools), errors);
    }

    private ChallengeService.Tier tier(Map<String, Object> node, String defaultOwner, GroupDefinitions groups) {
        String id = required(node, "id");
        String owner = text(node, "owner", defaultOwner);
        int order = integer(node, "order", 0);
        int waiver = integer(node, "waiver", 0);
        ScopeType scope = enumValue(ScopeType.class, node.get("scope"), ScopeType.PLAYER);

        Object req = node.get("requirements");
        Object unlockReq = node.get("unlock-requirements");
        ConditionExpr requirements = combineConditions(req, unlockReq, groups);

        ReactionPlan tierRewards = compileReactions(node.get("tier-rewards"), groups);
        String title = nullableText(node, "title");
        String description = nullableText(node, "description");
        String icon = nullableText(node, "icon");
        String lockedIcon = nullableText(node, "locked-icon");
        boolean enabled = flag(node, "enabled", true);

        return new ChallengeService.Tier(id, owner, order, waiver, scope, requirements, tierRewards,
                title, description, icon, lockedIcon, enabled);
    }

    private ChallengeService.Definition challenge(Map<String, Object> node, String defaultOwner, GroupDefinitions groups) {
        String id = required(node, "id");
        String owner = text(node, "owner", defaultOwner);
        String tierId = text(node, "tier", "");
        ScopeType scope = enumValue(ScopeType.class, node.get("scope"), ScopeType.PLAYER);
        List<ObjectiveSpec> specs = readObjectives(node, groups);
        boolean atomicSubmit = flag(node, "atomic-submit", false);
        boolean repeatable = flag(node, "repeatable", false);
        int maxTimes = integer(node, "max-times", 0);
        long cooldownMillis = duration(node, "cooldown");
        int points = integer(node, "points", 0);

        Object rawFirstRewards = node.containsKey("first-rewards") ? node.get("first-rewards") : node.get("rewards");
        ReactionPlan firstRewards = compileReactions(rawFirstRewards, groups);
        ReactionPlan repeatRewards = compileReactions(node.get("repeat-rewards"), groups);
        ReactionPlan onComplete = compileReactions(node.get("on-complete"), groups);
        ReactionPlan onDeny = compileReactions(node.get("on-deny"), groups);
        ReactionPlan onCooldown = compileReactions(node.get("on-cooldown"), groups);
        ReactionPlan onMaxTimes = compileReactions(node.get("on-max-times"), groups);

        ConditionExpr requirements = compileCondition(node.get("requirements"), groups);
        double minOnlineRatio = decimal(node, "min-online-ratio", 0.0);
        MemberLeavePolicy leavePolicy = enumValue(MemberLeavePolicy.class, node.get("leave-policy"), MemberLeavePolicy.KEEP);
        TeamDisbandPolicy disbandPolicy = enumValue(TeamDisbandPolicy.class, node.get("disband-policy"), TeamDisbandPolicy.RESET);

        String title = nullableText(node, "title");
        String description = nullableText(node, "description");
        String icon = nullableText(node, "icon");
        boolean enabled = flag(node, "enabled", true);

        return new ChallengeService.Definition(
                id, owner, tierId, scope, specs, atomicSubmit, repeatable, maxTimes, cooldownMillis, points,
                firstRewards, repeatRewards, onComplete, onDeny, onCooldown, onMaxTimes,
                requirements, minOnlineRatio, leavePolicy, disbandPolicy,
                title, description, icon, enabled
        );
    }

    private QuestService.Category category(Map<String, Object> node, String defaultOwner, GroupDefinitions groups) {
        String id = required(node, "id");
        String owner = text(node, "owner", defaultOwner);
        String permission = nullableText(node, "permission");
        int questLimit = integer(node, "quest-limit", 0);
        Map<String, Integer> permLimits = new LinkedHashMap<>();
        if (node.get("permission-limits") != null) {
            Map<String, Object> rawLimits = leafMap(node.get("permission-limits"));
            for (var entry : rawLimits.entrySet()) {
                int val = parseInteger(entry.getValue(), "permission-limits." + entry.getKey());
                permLimits.put(entry.getKey(), val);
            }
        }
        ConditionExpr requirements = compileCondition(node.get("requirements"), groups);
        String title = nullableText(node, "title");
        String description = nullableText(node, "description");
        String icon = nullableText(node, "icon");
        boolean enabled = flag(node, "enabled", true);

        return new QuestService.Category(id, owner, permission, questLimit, permLimits, requirements,
                title, description, icon, enabled);
    }

    private QuestService.Definition quest(Map<String, Object> node, String defaultOwner,
                                          GroupDefinitions groups, ZoneId zone) {
        String id = required(node, "id");
        String owner = text(node, "owner", defaultOwner);
        String category = text(node, "category", "");
        ScopeType scope = enumValue(ScopeType.class, node.get("scope"), ScopeType.PLAYER);

        List<?> rawStages = list(node.get("stages"));
        if (rawStages.isEmpty()) {
            throw new IllegalArgumentException("Quest requires at least one stage");
        }
        boolean defaultAtomic = flag(node, "atomic-submit", false);
        var stages = new ArrayList<QuestService.Stage>(rawStages.size());
        for (int i = 0; i < rawStages.size(); i++) {
            Map<String, Object> stage = map(rawStages.get(i));
            String stageId = text(stage, "id", "stage_" + (i + 1));
            List<ObjectiveSpec> stageObjs = readObjectives(stage, groups);
            com.aether.objective.ObjectiveGroup mode = enumValue(
                    com.aether.objective.ObjectiveGroup.class, stage.get("objective-mode"),
                    com.aether.objective.ObjectiveGroup.ALL);
            int minObj = integer(stage, "min-objectives", 1);
            boolean stageAtomic = flag(stage, "atomic-submit", defaultAtomic);
            ReactionPlan onComplete = compileReactions(stage.get("on-complete"), groups);
            String stageTitle = nullableText(stage, "title");
            String stageDesc = nullableText(stage, "description");
            stages.add(new QuestService.Stage(stageId, stageObjs, mode, minObj, stageAtomic, onComplete, stageTitle, stageDesc));
        }

        boolean autoStart = flag(node, "auto-start", false);
        boolean cancellable = flag(node, "cancellable", true);
        boolean countsTowardsLimit = flag(node, "counts-towards-limit", true);
        long timeLimitMillis = duration(node, "time-limit");
        QuestService.TimeWindow timeWindow = parseTimeWindow(node.get("time-window"), zone);
        boolean repeatable = flag(node, "repeatable", false);
        long cooldownMillis = duration(node, "cooldown");
        int points = integer(node, "points", 0);

        ConditionExpr requirements = compileCondition(node.get("requirements"), groups);
        ReactionPlan startActions = compileReactions(node.get("start-actions"), groups);
        ReactionPlan cancelActions = compileReactions(node.get("cancel-actions"), groups);
        ReactionPlan expiryActions = compileReactions(node.get("expiry-actions"), groups);
        ReactionPlan rewards = compileReactions(node.get("rewards"), groups);
        ReactionPlan onDeny = compileReactions(node.get("on-deny"), groups);

        String title = nullableText(node, "title");
        String description = nullableText(node, "description");
        String icon = nullableText(node, "icon");
        boolean enabled = flag(node, "enabled", true);

        return new QuestService.Definition(
                id, owner, category, scope, stages, autoStart, cancellable, countsTowardsLimit,
                timeLimitMillis, timeWindow, repeatable, cooldownMillis, points, requirements,
                startActions, cancelActions, expiryActions, rewards, onDeny,
                title, description, icon, enabled
        );
    }

    private QuestService.Pool pool(Map<String, Object> node, String defaultOwner) {
        String id = required(node, "id");
        String owner = text(node, "owner", defaultOwner);
        ScopeType scope = enumValue(ScopeType.class, node.get("scope"), ScopeType.PLAYER);

        String schedule = node.containsKey("schedule")
                ? required(node, "schedule")
                : required(node, "cron");
        int drawCount = node.containsKey("draw-count")
                ? integer(node, "draw-count", 1)
                : integer(node, "picks", 1);
        boolean noRepeatLast = flag(node, "no-repeat-last", true);
        boolean enabled = flag(node, "enabled", true);

        Object rawEntries = node.containsKey("entries") ? node.get("entries") : node.get("quests");
        List<QuestService.PoolEntry> entries = parsePoolEntries(rawEntries);
        return new QuestService.Pool(id, owner, scope, schedule, drawCount, noRepeatLast, entries, enabled);
    }

    private static List<QuestService.PoolEntry> parsePoolEntries(@Nullable Object raw) {
        if (raw == null) throw new IllegalArgumentException("Pool requires entries");
        var out = new ArrayList<QuestService.PoolEntry>();
        if (raw instanceof ConfigurationSection || raw instanceof Map<?, ?>) {
            for (var entry : leafMap(raw).entrySet()) {
                String questId = entry.getKey().trim();
                double weight = parseDouble(entry.getValue(), "entries." + questId);
                out.add(new QuestService.PoolEntry(questId, weight));
            }
            return out;
        }
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String questId) {
                    out.add(new QuestService.PoolEntry(questId.trim(), 1.0));
                } else {
                    Map<String, Object> entryMap = map(item);
                    String questId = entryMap.containsKey("quest") ? required(entryMap, "quest")
                            : entryMap.containsKey("quest-id") ? required(entryMap, "quest-id")
                            : required(entryMap, "id");
                    double weight = entryMap.containsKey("weight") ? decimal(entryMap, "weight", 1.0) : 1.0;
                    out.add(new QuestService.PoolEntry(questId, weight));
                }
            }
            return out;
        }
        throw new IllegalArgumentException("Pool entries must be a list or mapping");
    }

    private List<ObjectiveSpec> readObjectives(Map<String, Object> node, GroupDefinitions groups) {
        boolean hasList = node.containsKey("objectives") && node.get("objectives") != null;
        boolean hasSingle = node.containsKey("objective") && node.get("objective") != null;
        if (hasList && hasSingle) {
            throw new IllegalArgumentException("Use either 'objectives' or 'objective', not both");
        }
        var specs = new ArrayList<ObjectiveSpec>();
        if (hasSingle) {
            specs.add(objectives.objective(map(node.get("objective")), groups));
            return specs;
        }
        if (!hasList) {
            throw new IllegalArgumentException("Missing objectives");
        }
        for (Object raw : list(node.get("objectives"))) {
            specs.add(objectives.objective(map(raw), groups));
        }
        if (specs.isEmpty()) {
            throw new IllegalArgumentException("objectives must not be empty");
        }
        return specs;
    }

    private ConditionExpr combineConditions(@Nullable Object first, @Nullable Object second, GroupDefinitions groups) {
        if (first == null && second == null) return ConditionExpr.ALWAYS_TRUE;
        if (first != null && second == null) return compileCondition(first, groups);
        if (first == null) return compileCondition(second, groups);
        Object e1 = groups.expandCondition(first);
        Object e2 = groups.expandCondition(second);
        return actions.compileCondition(Map.of("all", List.of(e1, e2)));
    }

    private ConditionExpr compileCondition(@Nullable Object raw, GroupDefinitions groups) {
        if (raw == null) return ConditionExpr.ALWAYS_TRUE;
        return actions.compileCondition(groups.expandCondition(raw));
    }

    private ReactionPlan compileReactions(@Nullable Object raw, GroupDefinitions groups) {
        if (raw == null) return ReactionPlan.EMPTY;
        List<Object> expanded = groups.expandActions(raw);
        if (expanded.isEmpty()) return ReactionPlan.EMPTY;
        return actions.compilePlan(ReactionSpec.parseObject(expanded));
    }

    static @Nullable QuestService.TimeWindow parseTimeWindow(@Nullable Object raw, ZoneId zone) {
        if (raw == null) return null;
        Map<String, Object> map = map(raw);
        if (map.isEmpty()) return null;
        boolean hasFrom = map.containsKey("from") && map.get("from") != null;
        boolean hasStart = map.containsKey("start") && map.get("start") != null;
        boolean hasUntil = map.containsKey("until") && map.get("until") != null;
        boolean hasEnd = map.containsKey("end") && map.get("end") != null;
        if (hasFrom && hasStart) {
            throw new IllegalArgumentException("time-window cannot specify both 'from' and 'start'");
        }
        if (hasUntil && hasEnd) {
            throw new IllegalArgumentException("time-window cannot specify both 'until' and 'end'");
        }
        Instant from = hasFrom ? parseTimestamp(map.get("from"), zone)
                : hasStart ? parseTimestamp(map.get("start"), zone) : null;
        Instant until = hasUntil ? parseTimestamp(map.get("until"), zone)
                : hasEnd ? parseTimestamp(map.get("end"), zone) : null;
        if (from == null && until == null) return null;
        return new QuestService.TimeWindow(from, until);
    }

    static Instant parseTimestamp(Object raw, ZoneId zone) {
        if (raw instanceof Date date) {
            return date.toInstant();
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Timestamp must not be empty");
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text).atZone(zone).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text, LOCAL_DATETIME_SECONDS).atZone(zone).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text, LOCAL_DATETIME_MINUTES).atZone(zone).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(text).atStartOfDay(zone).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        throw new IllegalArgumentException("Invalid timestamp format: '" + text
                + "' (expected ISO-8601 Instant, yyyy-MM-dd HH:mm[:ss], or yyyy-MM-dd)");
    }

    private static <T> List<T> readDirectory(
            Path root,
            Path dir,
            java.util.function.Function<Map<String, Object>, T> compile,
            List<ValidationDiagnostic> errors
    ) {
        if (Files.notExists(dir)) return List.of();
        var definitions = new ArrayList<T>();
        List<Path> files;
        try (var paths = Files.walk(dir)) {
            files = paths.filter(path -> Files.isRegularFile(path) && isYamlFile(path))
                    .sorted()
                    .toList();
        } catch (IOException error) {
            errors.add(ValidationDiagnostic.error(relativeSource(root, dir), "",
                    "Failed to scan directory: " + error.getMessage()));
            return List.of();
        }
        for (Path path : files) {
            String source = relativeSource(root, path);
            try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                Map<String, Object> node = parseYamlMap(source, reader);
                definitions.add(compile.apply(node));
            } catch (Exception error) {
                errors.add(ValidationDiagnostic.error(source, "",
                        error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName()));
            }
        }
        return List.copyOf(definitions);
    }

    private static final YamlFormat YAML_FORMAT = YamlFormat.create();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseYamlMap(String source, java.io.Reader reader) {
        var diag = new ConfigDiagnostics();
        ConfigNode.MapNode root = YAML_FORMAT.parse(source, reader, diag);
        if (diag.hasErrors()) {
            throw new IllegalArgumentException(diag.formatAll());
        }
        Object raw = root.rawValue();
        return raw instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static boolean isYamlFile(Path path) {
        String lower = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return lower.endsWith(".yml") || lower.endsWith(".yaml");
    }

    private static String relativeSource(Path root, Path target) {
        try {
            return root.relativize(target).toString().replace('\\', '/');
        } catch (IllegalArgumentException ignored) {
            return target.toString().replace('\\', '/');
        }
    }

    private static Map<String, Object> safeMap(@Nullable Object raw, String path, List<ValidationDiagnostic> errors) {
        if (raw == null) return Map.of();
        try {
            return map(raw);
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", path, error.getMessage()));
            return Map.of();
        }
    }

    private static boolean safeBool(Map<String, Object> node, String key, boolean fallback,
                                    String path, List<ValidationDiagnostic> errors) {
        try {
            return flag(node, key, fallback);
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", path, error.getMessage()));
            return fallback;
        }
    }

    private static int safeInt(Map<String, Object> node, String key, int fallback, int min,
                               String path, List<ValidationDiagnostic> errors) {
        try {
            int val = integer(node, key, fallback);
            if (val < min) throw new IllegalArgumentException(path + " must be >= " + min);
            return val;
        } catch (Exception error) {
            errors.add(ValidationDiagnostic.error("config.yml", path, error.getMessage()));
            return fallback;
        }
    }

    private static Map<String, Object> optionalMap(@Nullable Object node) {
        return node == null ? Map.of() : map(node);
    }

    private static Map<String, Object> leafMap(@Nullable Object node) {
        var out = new LinkedHashMap<String, Object>();
        collectLeafEntries("", node, out);
        return out;
    }

    private static void collectLeafEntries(String prefix, @Nullable Object node, Map<String, Object> out) {
        Map<String, Object> entries = map(node);
        for (var entry : entries.entrySet()) {
            String fullKey = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            Object val = entry.getValue();
            if (val instanceof ConfigurationSection || val instanceof Map<?, ?>) {
                collectLeafEntries(fullKey, val, out);
            } else {
                out.put(fullKey, val);
            }
        }
    }

    private static Map<String, Object> map(@Nullable Object node) {
        if (node instanceof ConfigurationSection section) return section.getValues(false);
        if (!(node instanceof Map<?, ?> values)) throw new IllegalArgumentException("Expected a YAML mapping");
        var copy = new LinkedHashMap<String, Object>();
        values.forEach((key, value) -> {
            if (!(key instanceof String text)) throw new IllegalArgumentException("Expected a string YAML key");
            copy.put(text, value);
        });
        return copy;
    }

    private static List<?> list(@Nullable Object raw) {
        if (raw == null) return List.of();
        if (raw instanceof List<?> list) return list;
        throw new IllegalArgumentException("Expected a YAML list");
    }

    private static @Nullable String nullableText(Map<String, Object> node, String key) {
        Object raw = node.get(key);
        if (raw == null) return null;
        String text = raw.toString();
        return text.isBlank() ? null : text;
    }

    private static String text(Map<String, Object> node, String key, String fallback) {
        Object raw = node.get(key);
        return raw == null ? fallback : raw.toString();
    }

    private static String required(Map<String, Object> node, String key) {
        String text = text(node, key, "");
        if (text.isBlank()) throw new IllegalArgumentException("Missing required field: " + key);
        return text.trim();
    }

    private static long duration(Map<String, Object> node, String key) {
        Object raw = node.get(key);
        if (raw == null) return 0L;
        if (raw instanceof Number number) {
            long val = number.longValue();
            if (val < 0L) throw new IllegalArgumentException("Negative duration for " + key);
            return val * 1_000L;
        }
        return TriggerActionLibrary.ttlMillis(raw.toString());
    }

    private static int integer(Map<String, Object> node, String key, int fallback) {
        Object raw = node.get(key);
        if (raw == null) return fallback;
        return parseInteger(raw, key);
    }

    private static int parseInteger(Object raw, String key) {
        if (raw instanceof Number number) {
            double val = number.doubleValue();
            if (!Double.isFinite(val) || val != Math.rint(val) || val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Expected integer for " + key + ", got: " + raw);
            }
            return (int) val;
        }
        try {
            return Integer.parseInt(raw.toString().trim());
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("Expected integer for " + key + ", got: " + raw);
        }
    }

    private static long longVal(Map<String, Object> node, String key, long fallback) {
        Object raw = node.get(key);
        if (raw == null) return fallback;
        if (raw instanceof Number number) {
            double val = number.doubleValue();
            if (!Double.isFinite(val) || val != Math.rint(val)) {
                throw new IllegalArgumentException("Expected integer for " + key + ", got: " + raw);
            }
            return number.longValue();
        }
        return Long.parseLong(raw.toString().trim());
    }

    private static double decimal(Map<String, Object> node, String key, double fallback) {
        Object raw = node.get(key);
        if (raw == null) return fallback;
        return parseDouble(raw, key);
    }

    private static double parseDouble(Object raw, String key) {
        if (raw instanceof Number number) {
            double val = number.doubleValue();
            if (!Double.isFinite(val)) throw new IllegalArgumentException("Expected finite number for " + key);
            return val;
        }
        try {
            double val = Double.parseDouble(raw.toString().trim());
            if (!Double.isFinite(val)) throw new IllegalArgumentException("Expected finite number for " + key);
            return val;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("Expected finite number for " + key + ", got: " + raw);
        }
    }

    private static boolean flag(Map<String, Object> node, String key, boolean fallback) {
        Object raw = node.get(key);
        if (raw == null) return fallback;
        if (raw instanceof Boolean flag) return flag;
        throw new IllegalArgumentException("Expected boolean for " + key + ", got: " + raw);
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, @Nullable Object raw, T fallback) {
        if (raw == null) return fallback;
        String normalized = raw.toString().trim().replace('-', '_').toUpperCase(Locale.ROOT);
        if (normalized.isEmpty()) return fallback;
        return Enum.valueOf(type, normalized);
    }
}
