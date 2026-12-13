package com.aether.quests.plugin.ui;

import com.aether.action.ActionResult;
import com.aether.advancement.AdvancementEngine;
import com.aether.advancement.AdvancementService.ClaimOutcome;
import com.aether.advancement.AdvancementService.NodeView;
import com.aether.advancement.AdvancementUiOpener;
import com.aether.advancement.config.ValidationDiagnostic;
import com.aether.advancement.delivery.RewardDisplay;
import com.aether.advancement.model.AdvancementNodeDef.Visibility;
import com.aether.advancement.model.AdvancementTabDef;
import com.aether.advancement.model.FirstClearRecord;
import com.aether.advancement.objective.InteractiveTriggerChannel;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.advancement.runtime.OwnerIndexSnapshot;
import com.aether.config.core.ConfigManager;
import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.diagnostic.DiagnosticSeverity;
import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DeclarativeDialogHost;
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
            "quest:pin",
            "quest:open_cancel",
            "quest:back",
            "quest:confirm_cancel",
            "quest:cancel_back"
    );

    private record Filter(String owner, String tab, boolean pending) {
        static final Filter ALL = new Filter("", "", false);
    }

    private record DailyQuestRow(String poolId, QuestService.Definition definition, long resetInMillis) {}

    private record LeaderboardRow(int rank, String name, long points) {}

    private static final String ATTR_FILTER = "advancement.filter";
    private static final String ATTR_GROUP = "progress_group";
    private static final String ATTR_OWNER = "progress_owner";
    private static final String ATTR_LB_PERIOD = "lb_period";
    private static final String ATTR_LB_SCOPE = "lb_scope";

    private final AdvancementEngine engine;
    private final ProgressModes modes;
    private final MessageBundle messages;
    private final ConfigManager configManager;
    private final DeclarativeMenuHost menus;
    private final DeclarativeDialogHost dialogs;

    public AchievementUiHost(Plugin host, AdvancementEngine engine, ProgressModes modes, ConfigManager config, Path root) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.modes = Objects.requireNonNull(modes, "modes");
        this.messages = Objects.requireNonNull(engine.messages(), "messages");
        this.configManager = Objects.requireNonNull(config, "config");

        this.dialogs = new DeclarativeDialogHost(host, root.resolve("dialogs"), messages);
        for (String required : REQUIRED_DIALOGS) {
            dialogs.registry().requireDialog(required);
        }
        registerDialogActions();

        this.menus = DeclarativeMenuHost.builder(host)
                .setupSparrowUi()
                .messages(messages)
                .menusDirectory(root.resolve("menus"), config, List.of())
                .install(this::registerMenuBindings)
                .build();
        reload();
    }

    private void registerDialogActions() {
        var reg = dialogs.registry();

        // --- Achievement node_detail ---
        reg.registerActionHandle("advancement:claim", ctx -> {
            String nodeId = ctx.variable("node_id");
            sendAdvClaimFeedback(ctx.player(), engine.claimNode(ctx.player(), nodeId));
            reopenNodeDetail(ctx.player(), nodeId, castFilter(ctx.value("filter")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("advancement:interact", ctx -> {
            String nodeId = ctx.variable("node_id");
            var node = engine.catalog().nodes().get(nodeId);
            boolean accepted = false;
            if (node != null) {
                if (node.atomicSubmit()) {
                    accepted = engine.interactAllAtomic(ctx.player(), nodeId);
                } else {
                    for (int i = 0; i < node.objectives().size(); i++) {
                        if (InteractiveTriggerChannel.isInteractive(node.objectives().get(i).triggerId())) {
                            accepted |= engine.interact(ctx.player(), nodeId, i);
                        }
                    }
                }
            }
            messages.sendArgs(ctx.player(), accepted ? "advancement.progress-updated" : "advancement.objective-blocked");
            reopenNodeDetail(ctx.player(), nodeId, castFilter(ctx.value("filter")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("advancement:pin", ctx -> {
            String nodeId = ctx.variable("node_id");
            boolean ok = nodeId != null && engine.catalog().nodes().containsKey(nodeId)
                    && engine.setPinnedRef(ctx.player(), "adv:" + nodeId);
            messages.sendArgs(ctx.player(), ok ? "advancement.pinned" : "advancement.unknown-node");
            reopenNodeDetail(ctx.player(), nodeId, castFilter(ctx.value("filter")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("advancement:back", ctx -> {
            openAchievements(ctx.player(), castFilter(ctx.value("filter")));
            return ActionResult.CONTINUE;
        });

        // --- Challenge challenge_submit ---
        reg.registerActionHandle("challenge:submit_one", ctx -> handleChallengeSubmit(ctx, 1));
        reg.registerActionHandle("challenge:submit_five", ctx -> handleChallengeSubmit(ctx, 5));
        reg.registerActionHandle("challenge:submit_max", ctx -> handleChallengeSubmit(ctx, 0));
        reg.registerActionHandle("challenge:pin", ctx -> {
            String id = ctx.variable("challenge_id");
            boolean ok = id != null && modes.challenges().definition(id) != null
                    && engine.setPinnedRef(ctx.player(), "chl:" + id);
            messages.sendArgs(ctx.player(), ok ? "advancement.pinned" : "challenge.unknown");
            reopenChallengeDetail(ctx.player(), id, strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("challenge:back", ctx -> {
            openChallenges(ctx.player(), strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });

        // --- Quest quest_detail & confirm_cancel ---
        reg.registerActionHandle("quest:start", ctx -> {
            String id = ctx.variable("quest_id");
            boolean ok = id != null && modes.quests().start(ctx.player(), id);
            messages.sendArgs(ctx.player(), ok ? "quest.started" : "quest.denied");
            reopenQuestDetail(ctx.player(), id, Boolean.TRUE.equals(ctx.value("from_daily")),
                    strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:pin", ctx -> {
            String id = ctx.variable("quest_id");
            boolean ok = id != null && modes.quests().definition(id) != null
                    && engine.setPinnedRef(ctx.player(), "qst:" + id);
            messages.sendArgs(ctx.player(), ok ? "advancement.pinned" : "quest.unknown");
            reopenQuestDetail(ctx.player(), id, Boolean.TRUE.equals(ctx.value("from_daily")),
                    strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:open_cancel", ctx -> {
            String id = ctx.variable("quest_id");
            openConfirmCancel(ctx.player(), id, Boolean.TRUE.equals(ctx.value("from_daily")),
                    strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:back", ctx -> {
            boolean fromDaily = Boolean.TRUE.equals(ctx.value("from_daily"));
            if (fromDaily) openDaily(ctx.player(), strVal(ctx.value("return_group")));
            else openQuests(ctx.player(), strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:confirm_cancel", ctx -> {
            String id = ctx.variable("quest_id");
            boolean ok = id != null && modes.quests().cancel(ctx.player(), id);
            messages.sendArgs(ctx.player(), ok ? "quest.cancelled" : "quest.denied");
            boolean fromDaily = Boolean.TRUE.equals(ctx.value("from_daily"));
            if (fromDaily) openDaily(ctx.player(), strVal(ctx.value("return_group")));
            else openQuests(ctx.player(), strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:cancel_back", ctx -> {
            String id = ctx.variable("quest_id");
            openQuestDetail(ctx.player(), id, Boolean.TRUE.equals(ctx.value("from_daily")),
                    strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
    }

    private ActionResult handleChallengeSubmit(com.aether.dialog.DialogActionContext ctx, int times) {
        String id = ctx.variable("challenge_id");
        if (id != null) {
            var outcome = modes.challenges().submit(ctx.player(), id, times);
            sendChallengeSubmitFeedback(ctx.player(), outcome);
        }
        reopenChallengeDetail(ctx.player(), id, strVal(ctx.value("return_group")), strVal(ctx.value("return_owner")));
        return ActionResult.CONTINUE;
    }

    private void registerMenuBindings(MenuRegistry registry) {
        // --- Achievements ---
        registry.registerDataSource("advancement:tabs", MenuDataSource.ofList((player, session) -> {
            Filter filter = filter(session);
            return engine.catalog().tabs().values().stream()
                    .filter(engine::isTabEnabled)
                    .filter(tab -> filter.owner().isEmpty() || filter.owner().equalsIgnoreCase(tab.ownerPlugin()))
                    .sorted(Comparator.comparingInt(AdvancementTabDef::order).thenComparing(AdvancementTabDef::id))
                    .toList();
        }, (player, session, tab) -> {
            Filter filter = filter(session);
            var nodes = engine.catalog().tabNodes().getOrDefault(tab.id(), List.of());
            int done = 0;
            int total = 0;
            for (var node : nodes) {
                if (!engine.isEnabled(node)) continue;
                total++;
                if (engine.done(player.getUniqueId(), node.id())) done++;
            }
            return EntryData.builder(session)
                    .iconOverride(nonBlank(tab.icon(), "BOOK"))
                    .var("tab_id", tab.id())
                    .componentVar("tab_title", renderText(player, tab.title(), Map.of()))
                    .var("tab_completed", done)
                    .var("tab_total", total)
                    .var("selected", tab.id().equals(filter.tab()))
                    .build();
        }));

        registry.registerDataSource("advancement:nodes", MenuDataSource.ofList((player, session) -> {
            Filter filter = filter(session);
            return engine.nodes(player.getUniqueId()).stream()
                    .filter(view -> engine.isEnabled(view.node()) && visible(player, view))
                    .filter(view -> filter.owner().isEmpty() || filter.owner().equalsIgnoreCase(view.node().ownerPlugin()))
                    .filter(view -> filter.tab().isEmpty() || filter.tab().equals(view.node().tabId()))
                    .filter(view -> !filter.pending() || view.pending())
                    .toList();
        }, (player, session, view) -> {
            boolean sil = silhouette(view);
            Component statusComp = messages.render(messages.resolveLocale(player),
                    view.pending() ? "status.claimable" : (view.done() ? "status.completed" : "status.in-progress"));
            return EntryData.builder(session)
                    .iconOverride(sil ? engine.settings().silhouetteIcon() : nonBlank(view.node().icon(), "BOOK"))
                    .var("node_id", view.node().id())
                    .componentVar("node_title", nodeTitle(player, view))
                    .componentVar("node_desc", renderText(player,
                            sil ? view.node().silhouetteHint() : view.node().description(),
                            view.node().templateVars()))
                    .var("current", format(view.current()))
                    .var("target", format(view.target()))
                    .var("points", view.node().points())
                    .componentVar("status_label", statusComp)
                    .build();
        }));

        registry.registerAction("advancement:detail", ctx -> {
            openNodeDetail(ctx.player(), ctx.arg(0), filter(ctx.session()));
        });
        registry.registerAction("advancement:all", ctx -> {
            openAchievements(ctx.player(), Filter.ALL);
        });
        registry.registerAction("advancement:pending", ctx -> {
            Filter cur = filter(ctx.session());
            openAchievements(ctx.player(), new Filter(cur.owner(), cur.tab(), !cur.pending()));
        });
        registry.registerAction("advancement:owner", ctx -> {
            Filter cur = filter(ctx.session());
            List<String> owners = engine.catalog().nodes().values().stream()
                    .map(node -> node.ownerPlugin())
                    .distinct().sorted().toList();
            openAchievements(ctx.player(), new Filter(nextChoice(owners, cur.owner()), "", cur.pending()));
        });
        registry.registerAction("advancement:tab", ctx -> {
            Filter cur = filter(ctx.session());
            String explicit = ctx.arg(0);
            if (explicit != null && !explicit.isBlank()) {
                String nextTab = explicit.equals(cur.tab()) ? "" : explicit;
                openAchievements(ctx.player(), new Filter(cur.owner(), nextTab, cur.pending()));
                return;
            }
            List<String> tabs = engine.catalog().tabs().keySet().stream()
                    .filter(tab -> cur.owner().isEmpty() || engine.catalog().tabNodes().getOrDefault(tab, List.of())
                            .stream().anyMatch(node -> node.ownerPlugin().equalsIgnoreCase(cur.owner())))
                    .sorted().toList();
            openAchievements(ctx.player(), new Filter(cur.owner(), nextChoice(tabs, cur.tab()), cur.pending()));
        });
        registry.registerAction("advancement:claim-all", ctx -> {
            claimAllCombined(ctx.player());
            openAchievements(ctx.player(), filter(ctx.session()));
        });

        // --- Challenges ---
        registry.registerDataSource("progress:challenge-tiers", MenuDataSource.ofList((player, session) -> {
            String owner = strAttr(session, ATTR_OWNER);
            return modes.challenges().tiers().stream()
                    .filter(modes.challenges()::isTierEnabled)
                    .filter(tier -> owner.isEmpty() || owner.equalsIgnoreCase(tier.owner()))
                    .sorted(Comparator.comparingInt(ChallengeService.Tier::order).thenComparing(ChallengeService.Tier::id))
                    .toList();
        }, (player, session, tier) -> {
            var tv = modes.challenges().tierView(player.getUniqueId(), tier.id());
            boolean unlocked = tv != null && tv.unlocked();
            int completed = tv == null ? 0 : tv.completed();
            int total = tv == null ? 0 : tv.total();
            int waiverLeft = tv == null ? 0 : tv.waiverLeft();
            String icon = unlocked ? nonBlank(tier.icon(), "CHEST") : nonBlank(tier.lockedIcon(), "IRON_BARS");
            Locale locale = messages.resolveLocale(player);
            Component titleComp = renderText(player, nonBlank(tier.title(), tier.id()), Map.of());
            Component descComp = renderText(player, nonBlank(tier.description(), ""), Map.of());
            Component statusComp = messages.render(locale, unlocked ? "status.unlocked" : "status.locked");
            return EntryData.builder(session)
                    .iconOverride(icon)
                    .var("tier_id", tier.id())
                    .componentVar("tier_title", titleComp)
                    .componentVar("tier_desc", descComp)
                    .var("completed", completed)
                    .var("total", total)
                    .var("waiver_left", waiverLeft)
                    .var("unlocked", unlocked)
                    .componentVar("status_label", statusComp)
                    .build();
        }));

        registry.registerDataSource("progress:challenges", MenuDataSource.ofList((player, session) -> {
            String group = strAttr(session, ATTR_GROUP);
            String owner = strAttr(session, ATTR_OWNER);
            return modes.challenges().definitions().stream()
                    .filter(modes.challenges()::isEnabled)
                    .filter(def -> owner.isEmpty() || owner.equalsIgnoreCase(def.owner()))
                    .filter(def -> group.isEmpty() || def.tierId().equalsIgnoreCase(group))
                    .toList();
        }, (player, session, def) -> {
            var view = modes.challenges().view(player.getUniqueId(), def.id());
            Locale locale = messages.resolveLocale(player);
            int completions = view == null ? 0 : view.completions();
            String maxDisplay = def.maxTimes() <= 0
                    ? plain(messages.render(locale, "common.unlimited"))
                    : Integer.toString(def.maxTimes());
            long cdMs = view == null ? 0L : Math.max(0L, view.cooldownUntil() - System.currentTimeMillis());
            String cdText = cdMs > 0L
                    ? formatDuration(cdMs)
                    : plain(messages.render(locale, "common.ready"));
            Component titleComp = renderText(player, nonBlank(def.title(), def.id()), Map.of());
            Component descComp = renderText(player, nonBlank(def.description(), ""), Map.of());
            return EntryData.builder(session)
                    .iconOverride(nonBlank(def.icon(), "WHEAT"))
                    .var("id", def.id())
                    .componentVar("title", titleComp)
                    .componentVar("desc", descComp)
                    .var("tier", def.tierId())
                    .var("count", completions)
                    .var("max_display", maxDisplay)
                    .var("cooldown_text", cdText)
                    .var("points", def.points())
                    .var("current", format(view == null ? 0.0 : view.current()))
                    .var("target", format(view == null ? def.totalTarget() : view.target()))
                    .var("can_submit", view != null && view.canSubmit())
                    .build();
        }));

        registry.registerAction("progress:filter-tier", ctx -> {
            String clicked = ctx.arg(0, "");
            String cur = strAttr(ctx.session(), ATTR_GROUP);
            String owner = strAttr(ctx.session(), ATTR_OWNER);
            String next = (!clicked.isEmpty() && clicked.equalsIgnoreCase(cur)) ? "" : clicked;
            openChallenges(ctx.player(), next, owner);
        });
        registry.registerAction("progress:challenge-detail", ctx -> {
            openChallengeDetail(ctx.player(), ctx.arg(0), strAttr(ctx.session(), ATTR_GROUP), strAttr(ctx.session(), ATTR_OWNER));
        });

        // --- Quests ---
        registry.registerDataSource("progress:quest-categories", MenuDataSource.ofList((player, session) -> {
            String owner = strAttr(session, ATTR_OWNER);
            return modes.quests().categories().stream()
                    .filter(QuestService.Category::enabled)
                    .filter(cat -> owner.isEmpty() || owner.equalsIgnoreCase(cat.owner()))
                    .sorted(Comparator.comparing(QuestService.Category::id))
                    .toList();
        }, (player, session, cat) -> {
            Locale locale = messages.resolveLocale(player);
            int limit = modes.quests().questLimit(player.getUniqueId(), cat.id());
            return EntryData.builder(session)
                    .iconOverride(nonBlank(cat.icon(), "BOOK"))
                    .var("category_id", cat.id())
                    .componentVar("category_title", renderText(player, nonBlank(cat.title(), cat.id()), Map.of()))
                    .componentVar("category_desc", renderText(player, nonBlank(cat.description(), ""), Map.of()))
                    .var("limit_display", limit > 0 ? Integer.toString(limit) : plain(messages.render(locale, "common.unlimited")))
                    .build();
        }));

        registry.registerDataSource("progress:quests", MenuDataSource.ofList((player, session) -> {
            String group = strAttr(session, ATTR_GROUP);
            String owner = strAttr(session, ATTR_OWNER);
            return modes.quests().definitions().stream()
                    .filter(modes.quests()::isEnabled)
                    .filter(def -> owner.isEmpty() || owner.equalsIgnoreCase(def.owner()))
                    .filter(def -> group.isEmpty() || def.category().equalsIgnoreCase(group))
                    .toList();
        }, (player, session, def) -> projectQuestEntry(player, session, def, null, 0L)));

        registry.registerDataSource("progress:daily-quests", MenuDataSource.ofList((player, session) -> {
            String group = strAttr(session, ATTR_GROUP);
            var rows = new ArrayList<DailyQuestRow>();
            for (QuestService.Pool pool : modes.quests().pools()) {
                if (!pool.enabled()) continue;
                if (!group.isEmpty() && !pool.id().equalsIgnoreCase(group)) continue;
                long resetIn = modes.quests().poolResetInMillis(pool.id(), player.getUniqueId());
                for (String qid : modes.quests().poolAssignment(pool.id(), player.getUniqueId())) {
                    QuestService.Definition def = modes.quests().definition(qid);
                    if (def != null && modes.quests().isEnabled(def)) {
                        rows.add(new DailyQuestRow(pool.id(), def, resetIn));
                    }
                }
            }
            return rows;
        }, (player, session, row) -> projectQuestEntry(player, session, row.definition(), row.poolId(), row.resetInMillis())));

        registry.registerAction("progress:filter-category", ctx -> {
            String clicked = ctx.arg(0, "");
            String cur = strAttr(ctx.session(), ATTR_GROUP);
            String owner = strAttr(ctx.session(), ATTR_OWNER);
            String next = (!clicked.isEmpty() && clicked.equalsIgnoreCase(cur)) ? "" : clicked;
            openQuests(ctx.player(), next, owner);
        });
        registry.registerAction("progress:quest-detail", ctx -> {
            boolean fromDaily = Boolean.TRUE.equals(ctx.session().attribute("from_daily"));
            openQuestDetail(ctx.player(), ctx.arg(0), fromDaily,
                    strAttr(ctx.session(), ATTR_GROUP), strAttr(ctx.session(), ATTR_OWNER));
        });
        registry.registerAction("progress:quest-cancel-prompt", ctx -> {
            String qid = ctx.arg(0);
            boolean fromDaily = Boolean.TRUE.equals(ctx.session().attribute("from_daily"));
            String group = strAttr(ctx.session(), ATTR_GROUP);
            String owner = strAttr(ctx.session(), ATTR_OWNER);
            var view = qid == null ? null : modes.quests().view(ctx.player().getUniqueId(), qid);
            if (view != null && view.status() == QuestService.Status.ACTIVE && view.definition().cancellable()) {
                openConfirmCancel(ctx.player(), qid, fromDaily, group, owner);
            } else {
                openQuestDetail(ctx.player(), qid, fromDaily, group, owner);
            }
        });

        // --- Claim Box ---
        registry.registerDataSource("progress:claim-box", MenuDataSource.ofList((player, session) ->
                modes.pendingClaims(player.getUniqueId()), (player, session, entry) -> {
            List<ItemStack> items = modes.storage().decodeEntryItems(entry);
            ItemStack prototype = items.isEmpty() ? null : items.getFirst().clone();
            String rawTitle = nonBlank(entry.title(), nonBlank(entry.sourceId(), entry.sourceType()));
            Component titleComp = renderText(player, rawTitle, Map.of());
            List<String> rewardLines = new ArrayList<>();
            for (RewardDisplay display : entry.displays()) {
                if (!display.summary().isBlank()) {
                    rewardLines.add("<gray>- <white>" + escapeMiniMessage(display.summary()) + "</white></gray>");
                }
            }
            if (rewardLines.isEmpty() && !items.isEmpty()) {
                for (ItemStack item : items) {
                    rewardLines.add("<gray>- <white>" + escapeMiniMessage(RewardDisplay.forItem(item).summary()) + "</white></gray>");
                }
            }
            var builder = EntryData.builder(session)
                    .var("entry_id", entry.entryId())
                    .var("source", nonBlank(entry.sourceId(), entry.sourceType()))
                    .componentVar("entry_title", titleComp)
                    .loreVar("reward_lines", rewardLines);
            if (prototype != null && !prototype.isEmpty()) {
                builder.prototype(prototype);
            } else {
                builder.iconOverride("CHEST");
            }
            return builder.build();
        }));

        registry.registerAction("progress:claim-entry", ctx -> {
            String entryId = ctx.arg(0, "");
            ClaimBoxResult result = modes.claimEntry(ctx.player(), entryId);
            sendClaimBoxSingleFeedback(ctx.player(), result);
            openClaimBox(ctx.player());
        });

        registry.registerAction("progress:claim", ctx -> {
            claimAllCombined(ctx.player());
            String origin = strAttr(ctx.session(), "current_view");
            if (VIEW_CLAIM_BOX.equals(origin)) openClaimBox(ctx.player());
            else if (VIEW_OVERVIEW.equals(origin)) openOverview(ctx.player());
        });

        // --- Leaderboard ---
        registry.registerDataSource("progress:leaderboard", MenuDataSource.ofList((player, session) -> {
            Period period = parsePeriod(strAttr(session, ATTR_LB_PERIOD));
            ScopeType scope = parseScope(strAttr(session, ATTR_LB_SCOPE));
            List<Ranking> rows = modes.top(period, scope, 50);
            if (!rows.isEmpty()) {
                var out = new ArrayList<LeaderboardRow>(rows.size());
                for (int i = 0; i < rows.size(); i++) {
                    Ranking r = rows.get(i);
                    out.add(new LeaderboardRow(i + 1, r.displayName(), r.points()));
                }
                return out;
            }
            if (period == Period.ALL) {
                if (scope == ScopeType.PLAYER) {
                    var top = engine.top();
                    var out = new ArrayList<LeaderboardRow>(top.size());
                    for (int i = 0; i < top.size(); i++) {
                        out.add(new LeaderboardRow(i + 1, nonBlank(top.get(i).name(), top.get(i).player().toString()), top.get(i).points()));
                    }
                    return out;
                }
                if (scope == ScopeType.ISLAND) {
                    var top = engine.teamTop(ScopeType.ISLAND);
                    var out = new ArrayList<LeaderboardRow>(top.size());
                    for (int i = 0; i < top.size(); i++) {
                        out.add(new LeaderboardRow(i + 1, nonBlank(top.get(i).displayName(), top.get(i).scopeKey().toString()), top.get(i).points()));
                    }
                    return out;
                }
            }
            return List.of();
        }, (player, session, row) -> EntryData.builder(session)
                .var("rank", row.rank())
                .var("name", row.name())
                .var("points", row.points())
                .build()));

        registry.registerAction("progress:lb-period", ctx -> {
            Period period = parsePeriod(ctx.arg(0, "all"));
            ScopeType scope = parseScope(strAttr(ctx.session(), ATTR_LB_SCOPE));
            openLeaderboard(ctx.player(), period, scope);
        });
        registry.registerAction("progress:lb-scope", ctx -> {
            Period period = parsePeriod(strAttr(ctx.session(), ATTR_LB_PERIOD));
            ScopeType scope = parseScope(ctx.arg(0, "player"));
            openLeaderboard(ctx.player(), period, scope);
        });

        // --- Navigation & Toggles ---
        registry.registerAction("progress:open", ctx -> {
            String view = ctx.arg(0, VIEW_OVERVIEW);
            String group = ctx.arg(1, "");
            open(ctx.player(), view, group.isEmpty() ? null : group);
        });
        registry.registerAction("progress:toggle-toast", ctx -> {
            boolean muted = engine.setToastMuted(ctx.player(), !engine.isToastMuted(ctx.player().getUniqueId()));
            messages.sendArgs(ctx.player(), muted ? "advancement.toast-muted" : "advancement.toast-enabled");
            openOverview(ctx.player());
        });
        registry.registerAction("progress:toggle-hud", ctx -> {
            boolean next = !modes.isHudMuted(ctx.player().getUniqueId());
            modes.setHudMuted(ctx.player(), next);
            messages.sendArgs(ctx.player(), next ? "hud.muted" : "hud.enabled");
            openOverview(ctx.player());
        });
    }

    private EntryData projectQuestEntry(Player player, MenuSession session, QuestService.Definition def,
                                        @Nullable String poolId, long resetInMillis) {
        var view = modes.quests().view(player.getUniqueId(), def.id());
        Locale locale = messages.resolveLocale(player);
        QuestService.Status status = view == null ? QuestService.Status.LOCKED : view.status();
        int stage = view == null ? 0 : Math.max(0, view.stageIndex() + 1);
        double cur = view == null ? 0.0 : view.current();
        double target = view == null ? def.stages().getFirst().totalTarget() : view.target();
        long remMs = (view != null && view.expiresAt() > 0L) ? Math.max(0L, view.expiresAt() - System.currentTimeMillis()) : 0L;
        String remText = remMs > 0L ? formatDuration(remMs) : plain(messages.render(locale, "common.none"));
        var builder = EntryData.builder(session)
                .iconOverride(nonBlank(def.icon(), poolId != null ? "CLOCK" : "WRITABLE_BOOK"))
                .var("id", def.id())
                .componentVar("title", renderText(player, nonBlank(def.title(), def.id()), Map.of()))
                .componentVar("desc", renderText(player, nonBlank(def.description(), ""), Map.of()))
                .var("category", def.category())
                .var("status", status.name())
                .componentVar("status_label", statusLabel(locale, status))
                .var("stage", stage)
                .var("stage_total", def.stages().size())
                .var("current", format(cur))
                .var("target", format(target))
                .var("pct", formatPercent(cur, target))
                .var("remaining_time", remText)
                .var("cancellable", def.cancellable());
        if (poolId != null) {
            builder.var("pool_id", poolId).var("reset_in", formatDuration(resetInMillis));
        }
        return builder.build();
    }

    // ---------- Public API & Openers ----------

    public boolean openDialog(Player player, String id, Map<String, String> variables) {
        return dialogs.open(player, id, variables);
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

    private void openOverview(Player player) {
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

    private void openAchievements(Player player, Filter filter) {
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

    private void openChallenges(Player player, String group, String owner) {
        var session = MenuSession.builder()
                .attr("current_view", VIEW_CHALLENGES)
                .attr(ATTR_GROUP, group == null ? "" : group)
                .attr(ATTR_OWNER, owner == null ? "" : owner)
                .build();
        menus.open(VIEW_CHALLENGES, player, session);
    }

    private void openQuests(Player player, String group, String owner) {
        var session = MenuSession.builder()
                .attr("current_view", VIEW_QUESTS)
                .attr(ATTR_GROUP, group == null ? "" : group)
                .attr(ATTR_OWNER, owner == null ? "" : owner)
                .attr("from_daily", false)
                .build();
        menus.open(VIEW_QUESTS, player, session);
    }

    private void openDaily(Player player, String poolGroup) {
        var session = MenuSession.builder()
                .attr("current_view", VIEW_DAILY)
                .attr(ATTR_GROUP, poolGroup == null ? "" : poolGroup)
                .attr("from_daily", true)
                .build();
        menus.open(VIEW_DAILY, player, session);
    }

    private void openClaimBox(Player player) {
        var session = MenuSession.builder()
                .attr("current_view", VIEW_CLAIM_BOX)
                .var("claim_box_count", modes.pendingClaimCount(player.getUniqueId()))
                .build();
        menus.open(VIEW_CLAIM_BOX, player, session);
    }

    private void openLeaderboard(Player player, Period period, ScopeType scope) {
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

    private void reopenNodeDetail(Player player, @Nullable String id, Filter filter) {
        dialogs.close(player);
        openNodeDetail(player, id, filter);
    }

    private void openNodeDetail(Player player, @Nullable String id, Filter filter) {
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

    private void reopenChallengeDetail(Player player, @Nullable String id, String returnGroup, String returnOwner) {
        dialogs.close(player);
        openChallengeDetail(player, id, returnGroup, returnOwner);
    }

    private void openChallengeDetail(Player player, @Nullable String id, String returnGroup, String returnOwner) {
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

    private void reopenQuestDetail(Player player, @Nullable String id, boolean fromDaily,
                                   String returnGroup, String returnOwner) {
        dialogs.close(player);
        openQuestDetail(player, id, fromDaily, returnGroup, returnOwner);
    }

    private void openQuestDetail(Player player, @Nullable String id, boolean fromDaily,
                                 String returnGroup, String returnOwner) {
        if (id == null) return;
        var def = modes.quests().definition(id);
        if (def == null) return;
        var view = modes.quests().view(player.getUniqueId(), id);
        Locale locale = messages.resolveLocale(player);
        QuestService.Status status = view == null ? QuestService.Status.LOCKED : view.status();
        int stageIdx = view == null ? 0 : Math.clamp(view.stageIndex(), 0, Math.max(0, def.stages().size() - 1));
        var stage = def.stages().get(stageIdx);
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
        values.put("current", format(view == null ? 0.0 : view.current()));
        values.put("target", format(view == null ? stage.totalTarget() : view.target()));
        values.put("has_remaining", remMs > 0L);
        values.put("remaining_text", remMs > 0L ? formatDuration(remMs) : "");
        values.put("can_start", status == QuestService.Status.AVAILABLE);
        values.put("can_cancel", status == QuestService.Status.ACTIVE && def.cancellable());
        dialogs.open(player, "quest_detail", values);
    }

    private void openConfirmCancel(Player player, @Nullable String id, boolean fromDaily,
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

    private void sendAdvClaimFeedback(Player player, ClaimOutcome outcome) {
        if (outcome.claimed() > 0) messages.sendArgs(player, "advancement.claimed", "count", outcome.claimed());
        if (outcome.overflow() > 0) messages.sendArgs(player, "advancement.overflow", "count", outcome.overflow());
        if (outcome.claimed() == 0 && outcome.overflow() == 0) messages.sendArgs(player, "advancement.deferred");
    }

    private void sendClaimBoxSingleFeedback(Player player, ClaimBoxResult result) {
        if (result.claimed() > 0) {
            messages.sendArgs(player, "claim-box.claimed", "count", result.claimed());
        } else if ("INVENTORY_FULL".equals(result.reason()) || result.overflow() > 0) {
            messages.sendArgs(player, "claim-box.inventory-full");
        } else {
            messages.sendArgs(player, "claim-box.not-found");
        }
    }

    public void sendChallengeSubmitFeedback(Player player, ChallengeService.SubmitOutcome outcome) {
        if (outcome.success()) {
            messages.sendArgs(player, "challenge.submitted", "count", outcome.completedTimes());
            if (outcome.overflowCount() > 0) {
                messages.sendArgs(player, "advancement.overflow", "count", outcome.overflowCount());
            }
            return;
        }
        String key = switch (outcome.reason()) {
            case ChallengeService.SubmitOutcome.REASON_COOLDOWN -> "challenge.on-cooldown";
            case ChallengeService.SubmitOutcome.REASON_MAX_TIMES -> "challenge.max-times";
            case ChallengeService.SubmitOutcome.REASON_LOCKED -> "challenge.locked";
            case ChallengeService.SubmitOutcome.REASON_INSUFFICIENT -> "challenge.insufficient";
            case ChallengeService.SubmitOutcome.REASON_ONLINE_RATIO -> "challenge.online-ratio";
            case ChallengeService.SubmitOutcome.REASON_DISABLED -> "challenge.disabled";
            default -> "challenge.denied";
        };
        messages.sendArgs(player, key);
    }

    // ---------- Helpers ----------

    private boolean visible(Player player, NodeView view) {
        var tab = engine.catalog().tabs().get(view.node().tabId());
        if (tab == null || !engine.isTabEnabled(tab)) return false;
        if (view.done()) return true;
        if (view.node().visibility() == Visibility.HIDDEN) return false;
        return !tab.discoverOnTrigger() || engine.storage().profile(player.getUniqueId()).discovered().contains(tab.id());
    }

    private Component nodeTitle(Player player, NodeView view) {
        return renderText(player,
                silhouette(view) ? "<lang:advancement.silhouette.title>" : view.node().title(),
                view.node().templateVars());
    }

    private Component renderText(Player player, String template, Map<String, String> vars) {
        var bridge = engine.bridge();
        if (bridge != null) return bridge.render(player, template, vars);
        Locale locale = messages.resolveLocale(player);
        if (vars == null || vars.isEmpty()) {
            return messages.deserialize(template, messages.asLangTagResolver(locale));
        }
        var resolver = TagArgs.fromMap(vars);
        return messages.deserialize(template, messages.asLangTagResolver(locale, resolver), resolver);
    }

    private Component statusLabel(Locale locale, QuestService.Status status) {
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

    private static boolean silhouette(NodeView view) {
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

    private static Period parsePeriod(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "week", "weekly" -> Period.WEEK;
            case "month", "monthly" -> Period.MONTH;
            default -> Period.ALL;
        };
    }

    private static ScopeType parseScope(String raw) {
        return "island".equalsIgnoreCase(raw) ? ScopeType.ISLAND : ScopeType.PLAYER;
    }

    private static Filter filter(MenuSession session) {
        return castFilter(session.attribute(ATTR_FILTER));
    }

    private static Filter castFilter(@Nullable Object value) {
        return value instanceof Filter f ? f : Filter.ALL;
    }

    private static String strAttr(MenuSession session, String key) {
        Object val = session.attribute(key);
        return val == null ? "" : val.toString();
    }

    private static String strVal(@Nullable Object val) {
        return val == null ? "" : val.toString();
    }

    private static String nextChoice(List<String> choices, String current) {
        int idx = choices.indexOf(current) + 1;
        return idx >= choices.size() ? "" : choices.get(idx);
    }

    private static String nonBlank(@Nullable String value, String fallback) {
        return (value != null && !value.isBlank()) ? value : fallback;
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    private static String escapeMiniMessage(String text) {
        return text.replace("<", "\\<");
    }

    private static String stripExtension(String path) {
        int dot = path.lastIndexOf('.');
        return dot > 0 ? path.substring(0, dot) : path;
    }

    private static String format(double amount) {
        return amount == (long) amount ? Long.toString((long) amount) : Double.toString(amount);
    }

    private static String formatPercent(double current, double target) {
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
