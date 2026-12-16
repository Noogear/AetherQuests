package com.aether.quests.plugin.ui;

import com.aether.action.ActionResult;
import com.aether.advancement.AdvancementEngine;
import com.aether.advancement.AdvancementService.ClaimOutcome;
import com.aether.advancement.AdvancementService.NodeView;
import com.aether.advancement.AdvancementUiOpener;
import com.aether.objective.ValidationDiagnostic;
import com.aether.action.delivery.RewardDisplay;
import com.aether.advancement.model.AdvancementNodeDef.Visibility;
import com.aether.advancement.model.AdvancementTabDef;
import com.aether.advancement.model.FirstClearRecord;
import com.aether.objective.InteractiveTriggerChannel;
import com.aether.objective.ObjectiveSpec;
import com.aether.objective.ObjectiveValidator;
import com.aether.objective.SubmitOutcome;
import com.aether.advancement.runtime.OwnerIndexSnapshot;
import com.aether.config.core.ConfigManager;
import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticSeverity;
import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DeclarativeDialogHost;
import com.aether.dialog.DialogModule;
import com.aether.dialog.DialogRegistry;
import com.aether.gui.menu.DeclarativeMenuHost;
import com.aether.gui.menu.EntryData;
import com.aether.gui.menu.MenuDataSource;
import com.aether.gui.menu.MenuParser;
import com.aether.gui.menu.MenuRegistry;
import com.aether.gui.menu.MenuSession;
import com.aether.gui.menu.MenuSpec;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.ProgressUiOpener;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.ValidationReport;
import com.aether.quests.engine.ProgressModes;
import com.aether.quests.engine.ProgressStorage.ClaimBoxEntry;
import com.aether.quests.engine.ProgressStorage.ClaimBoxResult;
import com.aether.quests.engine.ProgressStorage.Period;
import com.aether.quests.engine.ProgressStorage.Ranking;
import com.aether.text.TagArgs;
import com.aether.trigger.scope.ScopeType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

public final class AchievementUiHost implements AdvancementUiOpener, ProgressUiOpener, AutoCloseable {
    public static final Set<String> REQUIRED_MENUS = Set.of(
            VIEW_OVERVIEW, VIEW_ACHIEVEMENTS, VIEW_CHALLENGES, VIEW_QUESTS, VIEW_DAILY, VIEW_CLAIM_BOX, VIEW_LEADERBOARD
    );
    public static final List<String> REQUIRED_DIALOGS = List.of(
            "node_detail", "challenge_submit", "quest_detail", "confirm_cancel"
    );
    public static final List<String> DATA_SOURCES = List.of(
            "advancement:tabs",
            "advancement:nodes",
            "progress:challenge-tiers",
            "progress:challenges",
            "progress:quest-categories",
            "progress:quests",
            "progress:daily-quests",
            "progress:claim-box",
            "progress:leaderboard"
    );
    public static final List<String> MENU_ACTIONS = List.of(
            "advancement:detail",
            "advancement:all",
            "advancement:pending",
            "advancement:owner",
            "advancement:tab",
            "advancement:claim-all",
            "progress:open",
            "progress:claim",
            "progress:claim-entry",
            "progress:filter-tier",
            "progress:challenge-detail",
            "progress:filter-category",
            "progress:quest-detail",
            "progress:quest-cancel-prompt",
            "progress:lb-period",
            "progress:lb-scope",
            "progress:toggle-toast",
            "progress:toggle-hud"
    );
    public static final List<String> DIALOG_ACTIONS = List.of(
            "advancement:claim",
            "advancement:interact",
            "advancement:pin",
            "advancement:back",
            "challenge:submit_one",
            "challenge:submit_five",
            "challenge:submit_max",
            "challenge:pin",
            "challenge:back",
            "quest:start",
            "quest:submit",
            "quest:pin",
            "quest:open_cancel",
            "quest:back",
            "quest:confirm_cancel",
            "quest:cancel_back"
    );

    record Filter(String owner, String tab, boolean pending) {
        static final Filter ALL = new Filter("", "", false);
    }

    record DailyQuestRow(String poolId, QuestService.Definition definition, long resetInMillis) {}

    record LeaderboardRow(int rank, String name, long points) {}

    static final String ATTR_FILTER = "advancement.filter";
    static final String ATTR_GROUP = "progress_group";
    static final String ATTR_OWNER = "progress_owner";
    static final String ATTR_LB_PERIOD = "lb_period";
    static final String ATTR_LB_SCOPE = "lb_scope";

    private final AdvancementEngine engine;
    private final ProgressModes modes;
    private final MessageBundle messages;
    private final ConfigManager configManager;
    private final DeclarativeMenuHost menus;
    private final DeclarativeDialogHost dialogs;
    private final AchievementUiBindings bindings;

    public AchievementUiHost(Plugin host, AdvancementEngine engine, ProgressModes modes, ConfigManager config, Path root) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.modes = Objects.requireNonNull(modes, "modes");
        this.messages = Objects.requireNonNull(engine.messages(), "messages");
        this.configManager = Objects.requireNonNull(config, "config");
        this.bindings = new AchievementUiBindings(this, engine, modes, messages);

        this.dialogs = DialogModule.host(host, root.resolve("dialogs"), messages);
        for (String required : REQUIRED_DIALOGS) {
            dialogs.registry().requireDialog(required);
        }
        bindings.registerDialogActions(dialogs.registry());

        this.menus = DeclarativeMenuHost.builder(host)
                .setupSparrowUi()
                .messages(messages)
                .menusDirectory(root.resolve("menus"), config, List.of())
                .install(bindings::registerMenuBindings)
                .build();
        reload();
    }

    // ---------- Public API & Openers ----------

    public boolean openDialog(Player player, String id, Map<String, String> variables) {
        return dialogs.open(player, id, variables);
    }

    public Set<String> dialogIds() {
        return dialogs.registry().dialogIds();
    }

    public Set<String> dialogActionIds() {
        return dialogs.registry().actionHandlerIds();
    }

    public Set<String> menuIds() {
        return menus.registry().menuIds();
    }

    public void previewDialogYaml(Player player, String id, String yamlContent, Map<String, Object> variables) {
        var dialog = dialogs.registry().previewYaml(id, yamlContent, player, messages.resolveLocale(player), variables);
        player.showDialog(dialog);
    }

    public void previewMenuYaml(Player player, String id, String yamlContent) {
        menus.registry().compileDraftYaml(id, yamlContent).open(player, MenuSession.EMPTY);
    }

    public ValidationReport validateUi(Path rootDir, MessageBundle bundle) {
        return validateUiStatic(rootDir, configManager, bundle);
    }

    /** Dry-run validation for all 7 menus and 4 dialogs without mutating any live host state. */
    public static ValidationReport validateUiStatic(Path rootDir, ConfigManager config, MessageBundle bundle) {
        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();

        // 1. Validate Menus
        Path menusDir = rootDir.resolve("menus");
        if (!Files.isDirectory(menusDir)) {
            errors.add(ValidationDiagnostic.error("menus", "", "Menus directory does not exist: " + menusDir));
        } else {
            var menuRegistry = new MenuRegistry();
            menuRegistry.bindMessages(bundle);
            menuRegistry.registerValidationStubs(DATA_SOURCES, MENU_ACTIONS);
            var specs = new LinkedHashMap<String, MenuSpec>();
            try (var stream = Files.walk(menusDir)) {
                var files = stream.filter(Files::isRegularFile)
                        .filter(p -> {
                            String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                            return n.endsWith(".yml") || n.endsWith(".yaml");
                        })
                        .sorted().toList();
                for (Path file : files) {
                    String rel = menusDir.relativize(file).toString().replace('\\', '/');
                    String id = stripExtension(rel).toLowerCase(Locale.ROOT);
                    try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                        var diag = new ConfigDiagnostics();
                        var section = config.parseSection(rel, reader, diag);
                        if (diag.hasErrors()) {
                            for (var entry : diag.entries()) {
                                if (entry.severity() == DiagnosticSeverity.ERROR) {
                                    errors.add(ValidationDiagnostic.error("menus/" + rel, entry.path(), entry.message()));
                                }
                            }
                            continue;
                        }
                        specs.put(id, MenuParser.parse(id, section));
                    } catch (Exception ex) {
                        errors.add(ValidationDiagnostic.error("menus/" + rel, "", ex.getMessage()));
                    }
                }
            } catch (IOException ex) {
                errors.add(ValidationDiagnostic.error("menus", "", "Failed to walk menus directory: " + ex.getMessage()));
            }
            for (String required : REQUIRED_MENUS) {
                if (!specs.containsKey(required)) {
                    errors.add(ValidationDiagnostic.error("menus", required, "Required menu is missing: " + required + ".yml"));
                }
            }
            Set<String> knownIds = specs.keySet();
            for (var entry : specs.entrySet()) {
                for (String issue : menuRegistry.validateMenuSpec(entry.getValue(), knownIds)) {
                    errors.add(ValidationDiagnostic.error("menus/" + entry.getKey() + ".yml", "", issue));
                }
            }
        }

        // 2. Validate Dialogs
        Path dialogsDir = rootDir.resolve("dialogs");
        if (!Files.isDirectory(dialogsDir)) {
            errors.add(ValidationDiagnostic.error("dialogs", "", "Dialogs directory does not exist: " + dialogsDir));
        } else {
            var dialogRegistry = new DialogRegistry(bundle);
            for (String required : REQUIRED_DIALOGS) {
                dialogRegistry.requireDialog(required);
            }
            dialogRegistry.registerValidationStubs(DIALOG_ACTIONS);
            ConfigDiagnostics diag = dialogRegistry.reload(dialogsDir);
            for (var entry : diag.entries()) {
                if (entry.severity() == DiagnosticSeverity.ERROR) {
                    errors.add(ValidationDiagnostic.error("dialogs", entry.path(), entry.message()));
                } else if (entry.severity() == DiagnosticSeverity.WARN) {
                    warnings.add("[dialogs] " + entry.path() + ": " + entry.message());
                }
            }
        }

        return new ValidationReport(errors, warnings);
    }

    public void reload() {
        var dialogReport = dialogs.reload();
        if (dialogReport.hasErrors()) {
            throw new IllegalArgumentException(dialogReport.formatAll());
        }
        dialogs.registry().clearLocalizedCaches();
        var menuReport = menus.reload();
        if (menuReport == null || !menuReport.errors().isEmpty()
                || !menuReport.menuIds().containsAll(REQUIRED_MENUS)) {
            throw new IllegalArgumentException("Invalid progress menus: " + menuReport);
        }
        menus.registry().invalidateLocalizedCaches();
    }

    @Override
    public void open(Player player) {
        openOverview(player);
    }

    @Override
    public void openForOwner(Player player, String ownerId) {
        openAchievements(player, new Filter(ownerId == null ? "" : ownerId, "", false));
    }

    @Override
    public void open(Player player, String view, @Nullable String group) {
        String normalized = normalizeView(view);
        String safeGroup = group == null ? "" : group.trim();
        switch (normalized) {
            case VIEW_OVERVIEW -> openOverview(player);
            case VIEW_ACHIEVEMENTS -> openAchievements(player, new Filter("", safeGroup, false));
            case VIEW_CHALLENGES -> openChallenges(player, safeGroup, "");
            case VIEW_QUESTS -> openQuests(player, safeGroup, "");
            case VIEW_DAILY -> openDaily(player, safeGroup);
            case VIEW_CLAIM_BOX -> openClaimBox(player);
            case VIEW_LEADERBOARD -> openLeaderboard(player, Period.ALL, ScopeType.PLAYER);
            default -> openOverview(player);
        }
    }

    @Override
    public void openForOwner(Player player, String view, String ownerId) {
        String normalized = normalizeView(view);
        String safeOwner = ownerId == null ? "" : ownerId.trim();
        switch (normalized) {
            case VIEW_ACHIEVEMENTS -> openAchievements(player, new Filter(safeOwner, "", false));
            case VIEW_CHALLENGES -> openChallenges(player, "", safeOwner);
            case VIEW_QUESTS -> openQuests(player, "", safeOwner);
            case VIEW_DAILY -> openDaily(player, "");
            case VIEW_CLAIM_BOX -> openClaimBox(player);
            case VIEW_LEADERBOARD -> openLeaderboard(player, Period.ALL, ScopeType.PLAYER);
            default -> openOverview(player);
        }
    }

    public void openTop(Player player) {
        openLeaderboard(player, Period.ALL, ScopeType.PLAYER);
    }

    // ---------- Individual View Openers ----------

    void openOverview(Player player) {
        UUID id = player.getUniqueId();
        var snap = engine.snapshot(id);
        if (snap == OwnerIndexSnapshot.EMPTY) {
            engine.refresh(player, false);
        }
        Locale locale = messages.resolveLocale(player);
        var stats = snap.global();
        int chlCompleted = 0;
        int chlTotal = 0;
        for (var def : modes.challenges().definitions()) {
            if (!modes.challenges().isEnabled(def)) continue;
            chlTotal++;
            var cv = modes.challenges().view(id, def.id());
            if (cv != null && cv.completions() > 0) chlCompleted++;
        }
        var session = MenuSession.builder()
                .attr("current_view", VIEW_OVERVIEW)
                .var("adv_completed", stats.completed())
                .var("adv_total", stats.total())
                .var("adv_unclaimed", stats.unclaimed())
                .var("chl_completed", chlCompleted)
                .var("chl_total", chlTotal)
                .var("qst_active", modes.quests().activeCount(id))
                .var("qst_limit", modes.quests().questLimit(id, null))
                .var("claim_box_count", modes.pendingClaimCount(id))
                .componentVar("toast_state", messages.render(locale, engine.isToastMuted(id) ? "common.off" : "common.on"))
                .componentVar("hud_state", messages.render(locale, modes.isHudMuted(id) ? "common.off" : "common.on"))
                .build();
        menus.open(VIEW_OVERVIEW, player, session);
    }

    void openAchievements(Player player, Filter filter) {
        engine.scan(player);
        if (engine.snapshot(player.getUniqueId()) == OwnerIndexSnapshot.EMPTY) {
            engine.refresh(player, false);
        }
        Locale locale = messages.resolveLocale(player);
        String ownerDisplay = filter.owner().isEmpty() ? plain(messages.render(locale, "common.all")) : filter.owner();
        String tabDisplay = filter.tab().isEmpty() ? plain(messages.render(locale, "common.all")) : filter.tab();
        var session = MenuSession.builder()
                .attr("current_view", VIEW_ACHIEVEMENTS)
                .attr(ATTR_FILTER, filter)
                .var("filter_owner", ownerDisplay)
                .var("filter_tab", tabDisplay)
                .var("filter_pending", filter.pending())
                .build();
        menus.open(VIEW_ACHIEVEMENTS, player, session);
    }

    void openChallenges(Player player, String group, String owner) {
        var session = MenuSession.builder()
                .attr("current_view", VIEW_CHALLENGES)
                .attr(ATTR_GROUP, group == null ? "" : group)
                .attr(ATTR_OWNER, owner == null ? "" : owner)
                .build();
        menus.open(VIEW_CHALLENGES, player, session);
    }

    void openQuests(Player player, String group, String owner) {
        var session = MenuSession.builder()
                .attr("current_view", VIEW_QUESTS)
                .attr(ATTR_GROUP, group == null ? "" : group)
                .attr(ATTR_OWNER, owner == null ? "" : owner)
                .attr("from_daily", false)
                .build();
        menus.open(VIEW_QUESTS, player, session);
    }

    void openDaily(Player player, String poolGroup) {
        var session = MenuSession.builder()
                .attr("current_view", VIEW_DAILY)
                .attr(ATTR_GROUP, poolGroup == null ? "" : poolGroup)
                .attr("from_daily", true)
                .build();
        menus.open(VIEW_DAILY, player, session);
    }

    void openClaimBox(Player player) {
        var session = MenuSession.builder()
                .attr("current_view", VIEW_CLAIM_BOX)
                .var("claim_box_count", modes.pendingClaimCount(player.getUniqueId()))
                .build();
        menus.open(VIEW_CLAIM_BOX, player, session);
    }

    void openLeaderboard(Player player, Period period, ScopeType scope) {
        Locale locale = messages.resolveLocale(player);
        var session = MenuSession.builder()
                .attr("current_view", VIEW_LEADERBOARD)
                .attr(ATTR_LB_PERIOD, period.name().toLowerCase(Locale.ROOT))
                .attr(ATTR_LB_SCOPE, scope.name().toLowerCase(Locale.ROOT))
                .componentVar("period_label", messages.render(locale, "leaderboard.period." + period.name().toLowerCase(Locale.ROOT)))
                .componentVar("scope_label", messages.render(locale, "leaderboard.scope." + scope.name().toLowerCase(Locale.ROOT)))
                .build();
        menus.open(VIEW_LEADERBOARD, player, session);
    }

    // ---------- Dialog Openers ----------

    void reopenNodeDetail(Player player, @Nullable String id, Filter filter) {
        dialogs.close(player);
        openNodeDetail(player, id, filter);
    }

    void openNodeDetail(Player player, @Nullable String id, Filter filter) {
        if (id == null) return;
        var node = engine.catalog().nodes().get(id);
        if (node == null) return;
        var view = engine.view(player.getUniqueId(), node);
        if (!visible(player, view)) return;
        boolean sil = silhouette(view);
        var firstClear = engine.firstClear(id);
        boolean interactive = !view.done() && node.objectives().stream()
                .anyMatch(obj -> InteractiveTriggerChannel.isInteractive(obj.triggerId()));
        var values = new HashMap<String, Object>();
        values.put("filter", filter);
        values.put("node_id", id);
        values.put("node_title", nodeTitle(player, view));
        values.put("node_detail", renderText(player, sil ? node.silhouetteHint() : node.description(), node.templateVars()));
        values.put("current", format(view.current()));
        values.put("target", format(view.target()));
        values.put("points", node.points());
        values.put("has_first_clear", firstClear.isPresent());
        values.put("first_clear_name", firstClear.map(FirstClearRecord::displayName).orElse(""));
        values.put("claimable", view.pending());
        values.put("interactive", interactive);
        dialogs.open(player, "node_detail", values);
    }

    void reopenChallengeDetail(Player player, @Nullable String id, String returnGroup, String returnOwner) {
        dialogs.close(player);
        openChallengeDetail(player, id, returnGroup, returnOwner);
    }

    void openChallengeDetail(Player player, @Nullable String id, String returnGroup, String returnOwner) {
        if (id == null) return;
        var def = modes.challenges().definition(id);
        if (def == null) return;
        var view = modes.challenges().view(player.getUniqueId(), id);
        Locale locale = messages.resolveLocale(player);
        int completions = view == null ? 0 : view.completions();
        String maxDisplay = def.maxTimes() <= 0
                ? plain(messages.render(locale, "common.unlimited"))
                : Integer.toString(def.maxTimes());
        long cdMs = view == null ? 0L : Math.max(0L, view.cooldownUntil() - System.currentTimeMillis());
        String cdText = cdMs > 0L ? formatDuration(cdMs) : plain(messages.render(locale, "common.ready"));
        boolean canSubmit = view != null && view.canSubmit();
        boolean canBatch = canSubmit && def.repeatable() && def.cooldownMillis() == 0L;

        var values = new HashMap<String, Object>();
        values.put("return_group", returnGroup);
        values.put("return_owner", returnOwner);
        values.put("challenge_id", id);
        values.put("challenge_title", renderText(player, nonBlank(def.title(), def.id()), Map.of()));
        values.put("challenge_detail", renderText(player, nonBlank(def.description(), ""), Map.of()));
        values.put("objectives_text", summarizeObjectives(def.objectives(), view == null ? List.of() : view.objectiveProgress()));
        values.put("count", completions);
        values.put("max_display", maxDisplay);
        values.put("cooldown_text", cdText);
        values.put("points", def.points());
        values.put("can_submit", canSubmit);
        values.put("can_batch", canBatch);
        dialogs.open(player, "challenge_submit", values);
    }

    void reopenQuestDetail(Player player, @Nullable String id, boolean fromDaily,
                                   String returnGroup, String returnOwner) {
        dialogs.close(player);
        openQuestDetail(player, id, fromDaily, returnGroup, returnOwner);
    }

    void openQuestDetail(Player player, @Nullable String id, boolean fromDaily,
                                 String returnGroup, String returnOwner) {
        if (id == null) return;
        var def = modes.quests().definition(id);
        if (def == null) return;
        var view = modes.quests().view(player.getUniqueId(), id);
        Locale locale = messages.resolveLocale(player);
        QuestService.Status status = view == null ? QuestService.Status.LOCKED : view.status();
        int stageIdx = view == null ? 0 : Math.clamp(view.stageIndex(), 0, Math.max(0, def.stages().size() - 1));
        var stage = def.stages().get(stageIdx);
        List<Double> criteria = view == null ? List.of() : view.stageObjectiveProgress();
        boolean interactive = status == QuestService.Status.ACTIVE
                && ObjectiveValidator.hasUnfinishedInteractive(stage.objectives(), criteria);
        long remMs = (view != null && view.expiresAt() > 0L) ? Math.max(0L, view.expiresAt() - System.currentTimeMillis()) : 0L;

        var values = new HashMap<String, Object>();
        values.put("from_daily", fromDaily);
        values.put("return_group", returnGroup);
        values.put("return_owner", returnOwner);
        values.put("quest_id", id);
        values.put("quest_title", renderText(player, nonBlank(def.title(), def.id()), Map.of()));
        values.put("quest_detail", renderText(player, nonBlank(def.description(), ""), Map.of()));
        values.put("status_text", statusLabel(locale, status));
        values.put("stage_index", stageIdx + 1);
        values.put("stage_total", def.stages().size());
        values.put("stage_title", renderText(player, nonBlank(stage.title(), stage.id()), Map.of()));
        values.put("stage_objectives", summarizeObjectives(stage.objectives(), criteria));
        values.put("current", format(view == null ? 0.0 : view.current()));
        values.put("target", format(view == null ? stage.totalTarget() : view.target()));
        values.put("has_remaining", remMs > 0L);
        values.put("remaining_text", remMs > 0L ? formatDuration(remMs) : "");
        values.put("can_start", status == QuestService.Status.AVAILABLE);
        values.put("interactive", interactive);
        values.put("can_cancel", status == QuestService.Status.ACTIVE && def.cancellable());
        dialogs.open(player, "quest_detail", values);
    }

    void openConfirmCancel(Player player, @Nullable String id, boolean fromDaily,
                                   String returnGroup, String returnOwner) {
        if (id == null) return;
        var def = modes.quests().definition(id);
        if (def == null) return;
        var values = new HashMap<String, Object>();
        values.put("from_daily", fromDaily);
        values.put("return_group", returnGroup);
        values.put("return_owner", returnOwner);
        values.put("quest_id", id);
        values.put("quest_title", renderText(player, nonBlank(def.title(), def.id()), Map.of()));
        dialogs.open(player, "confirm_cancel", values);
    }

    // ---------- Feedback Helpers ----------

    public void claimAllCombined(Player player) {
        ClaimBoxResult boxRes = modes.claimAll(player);
        ClaimOutcome advRes = engine.claimAll(player);
        int totalClaimed = boxRes.claimed() + advRes.claimed();
        int totalOverflow = boxRes.overflow() + advRes.overflow();
        if (totalClaimed > 0) {
            messages.sendArgs(player, "advancement.claimed", "count", totalClaimed);
        }
        if (totalOverflow > 0) {
            messages.sendArgs(player, "advancement.overflow", "count", totalOverflow);
        }
        if (totalClaimed == 0 && totalOverflow == 0) {
            messages.sendArgs(player, "claim-box.nothing-to-claim");
        }
    }

    void sendAdvClaimFeedback(Player player, ClaimOutcome outcome) {
        if (outcome.claimed() > 0) messages.sendArgs(player, "advancement.claimed", "count", outcome.claimed());
        if (outcome.overflow() > 0) messages.sendArgs(player, "advancement.overflow", "count", outcome.overflow());
        if (outcome.claimed() == 0 && outcome.overflow() == 0) messages.sendArgs(player, "advancement.deferred");
    }

    void sendClaimBoxSingleFeedback(Player player, ClaimBoxResult result) {
        if (result.claimed() > 0) {
            messages.sendArgs(player, "claim-box.claimed", "count", result.claimed());
        } else if ("INVENTORY_FULL".equals(result.reason()) || result.overflow() > 0) {
            messages.sendArgs(player, "claim-box.inventory-full");
        } else {
            messages.sendArgs(player, "claim-box.not-found");
        }
    }

    public void sendSubmitFeedback(Player player, SubmitOutcome outcome) {
        if (outcome.success()) {
            if (SubmitOutcome.REASON_PROGRESSED.equals(outcome.reason())) {
                messages.sendArgs(player, "progress.submit-progressed");
            } else if (outcome.completedTimes() > 1) {
                messages.sendArgs(player, "progress.submitted-batch", "count", outcome.completedTimes());
            } else {
                messages.sendArgs(player, "progress.submitted");
            }
            if (outcome.overflowCount() > 0) {
                messages.sendArgs(player, "advancement.overflow", "count", outcome.overflowCount());
            }
            return;
        }
        String key = switch (outcome.reason()) {
            case SubmitOutcome.REASON_COOLDOWN -> "challenge.on-cooldown";
            case SubmitOutcome.REASON_MAX_TIMES -> "challenge.max-times";
            case SubmitOutcome.REASON_LOCKED -> "challenge.locked";
            case SubmitOutcome.REASON_INSUFFICIENT -> "challenge.insufficient";
            case SubmitOutcome.REASON_ONLINE_RATIO -> "challenge.online-ratio";
            case SubmitOutcome.REASON_CONTRIBUTE_DENIED -> "progress.contribute-denied";
            case SubmitOutcome.REASON_DISABLED -> "challenge.disabled";
            case SubmitOutcome.REASON_NOT_ACTIVE -> "quest.not-active";
            case SubmitOutcome.REASON_EXPIRED -> "quest.expired";
            case SubmitOutcome.REASON_NO_INTERACTIVE -> "progress.no-interactive";
            default -> "progress.submit-denied";
        };
        messages.sendArgs(player, key);
    }

    // ---------- Helpers ----------

    boolean visible(Player player, NodeView view) {
        var tab = engine.catalog().tabs().get(view.node().tabId());
        if (tab == null || !engine.isTabEnabled(tab)) return false;
        if (view.done()) return true;
        if (view.node().visibility() == Visibility.HIDDEN) return false;
        return !tab.discoverOnTrigger() || engine.storage().profile(player.getUniqueId()).discovered().contains(tab.id());
    }

    Component nodeTitle(Player player, NodeView view) {
        return renderText(player,
                silhouette(view) ? "<lang:advancement.silhouette.title>" : view.node().title(),
                view.node().templateVars());
    }

    Component renderText(Player player, String template, Map<String, String> vars) {
        var bridge = engine.bridge();
        if (bridge != null) return bridge.render(player, template, vars);
        Locale locale = messages.resolveLocale(player);
        if (vars == null || vars.isEmpty()) {
            return messages.deserialize(template, messages.asLangTagResolver(locale));
        }
        var resolver = TagArgs.fromMap(vars);
        return messages.deserialize(template, messages.asLangTagResolver(locale, resolver), resolver);
    }

    Component statusLabel(Locale locale, QuestService.Status status) {
        return messages.render(locale, "status." + status.name().toLowerCase(Locale.ROOT));
    }

    private static String summarizeObjectives(List<ObjectiveSpec> objectives, List<Double> progress) {
        var sb = new StringBuilder();
        for (int i = 0; i < objectives.size(); i++) {
            if (i > 0) sb.append(", ");
            ObjectiveSpec spec = objectives.get(i);
            double cur = i < progress.size() ? progress.get(i) : 0.0;
            sb.append(spec.triggerId()).append(' ').append(format(cur)).append('/').append(format(spec.target()));
        }
        return sb.toString();
    }

    static boolean silhouette(NodeView view) {
        return view.node().silhouette() && !view.done();
    }

    private static String normalizeView(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return VIEW_OVERVIEW;
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        return switch (norm) {
            case "adv", "advancements", "achievements" -> VIEW_ACHIEVEMENTS;
            case "chl", "challenges" -> VIEW_CHALLENGES;
            case "qst", "quests" -> VIEW_QUESTS;
            case "daily", "pools" -> VIEW_DAILY;
            case "claim_box", "claimbox", "box" -> VIEW_CLAIM_BOX;
            case "top", "leaderboard", "rank" -> VIEW_LEADERBOARD;
            default -> VIEW_OVERVIEW;
        };
    }

    static Period parsePeriod(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "week", "weekly" -> Period.WEEK;
            case "month", "monthly" -> Period.MONTH;
            default -> Period.ALL;
        };
    }

    static ScopeType parseScope(String raw) {
        return "island".equalsIgnoreCase(raw) ? ScopeType.ISLAND : ScopeType.PLAYER;
    }

    static Filter filter(MenuSession session) {
        return castFilter(session.attribute(ATTR_FILTER));
    }

    static Filter castFilter(@Nullable Object value) {
        return value instanceof Filter f ? f : Filter.ALL;
    }

    static String strAttr(MenuSession session, String key) {
        Object val = session.attribute(key);
        return val == null ? "" : val.toString();
    }

    static String strVal(@Nullable Object val) {
        return val == null ? "" : val.toString();
    }

    static String nextChoice(List<String> choices, String current) {
        int idx = choices.indexOf(current) + 1;
        return idx >= choices.size() ? "" : choices.get(idx);
    }

    static String nonBlank(@Nullable String value, String fallback) {
        return (value != null && !value.isBlank()) ? value : fallback;
    }

    static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    static String escapeMiniMessage(String text) {
        return text.replace("<", "\\<");
    }

    private static String stripExtension(String path) {
        int dot = path.lastIndexOf('.');
        return dot > 0 ? path.substring(0, dot) : path;
    }

    static String format(double amount) {
        return amount == (long) amount ? Long.toString((long) amount) : Double.toString(amount);
    }

    static String formatPercent(double current, double target) {
        if (target <= 0.0) return "0";
        double clamped = Math.clamp(current / target, 0.0, 1.0);
        return format(Math.round(clamped * 10000.0) / 100.0);
    }

    public static String formatDuration(long millis) {
        if (millis <= 0L) return "0s";
        long secs = (millis + 999L) / 1000L;
        long days = secs / 86_400L;
        secs %= 86_400L;
        long hours = secs / 3_600L;
        secs %= 3_600L;
        long mins = secs / 60L;
        secs %= 60L;
        var sb = new StringBuilder();
        if (days > 0) sb.append(days).append('d');
        if (hours > 0) sb.append(hours).append('h');
        if (mins > 0) sb.append(mins).append('m');
        if (secs > 0 || sb.isEmpty()) sb.append(secs).append('s');
        return sb.toString();
    }

    @Override
    public void close() {
        dialogs.close();
    }
}
