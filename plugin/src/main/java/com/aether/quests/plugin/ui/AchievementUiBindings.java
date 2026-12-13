package com.aether.quests.plugin.ui;

import com.aether.action.ActionResult;
import com.aether.advancement.AdvancementEngine;
import com.aether.advancement.delivery.RewardDisplay;
import com.aether.advancement.model.AdvancementTabDef;
import com.aether.advancement.objective.InteractiveTriggerChannel;
import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DialogActionContext;
import com.aether.dialog.DialogRegistry;
import com.aether.gui.menu.EntryData;
import com.aether.gui.menu.MenuDataSource;
import com.aether.gui.menu.MenuRegistry;
import com.aether.gui.menu.MenuSession;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.ProgressUiOpener;
import com.aether.quests.api.QuestService;
import com.aether.quests.engine.ProgressModes;
import com.aether.quests.engine.ProgressStorage.ClaimBoxResult;
import com.aether.quests.engine.ProgressStorage.Period;
import com.aether.quests.engine.ProgressStorage.Ranking;
import com.aether.quests.plugin.ui.AchievementUiHost.DailyQuestRow;
import com.aether.quests.plugin.ui.AchievementUiHost.Filter;
import com.aether.quests.plugin.ui.AchievementUiHost.LeaderboardRow;
import com.aether.trigger.scope.ScopeType;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Registers declarative SparrowUI menu bindings and Paper 26.3 dialog action handles
 * for {@link AchievementUiHost}.
 */
final class AchievementUiBindings {

    private final AchievementUiHost host;
    private final AdvancementEngine engine;
    private final ProgressModes modes;
    private final MessageBundle messages;

    AchievementUiBindings(AchievementUiHost host, AdvancementEngine engine, ProgressModes modes, MessageBundle messages) {
        this.host = host;
        this.engine = engine;
        this.modes = modes;
        this.messages = messages;
    }

    void registerDialogActions(DialogRegistry reg) {
        reg.registerActionHandle("advancement:claim", ctx -> {
            String nodeId = ctx.variable("node_id");
            host.sendAdvClaimFeedback(ctx.player(), engine.claimNode(ctx.player(), nodeId));
            host.reopenNodeDetail(ctx.player(), nodeId, AchievementUiHost.castFilter(ctx.value("filter")));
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
            host.reopenNodeDetail(ctx.player(), nodeId, AchievementUiHost.castFilter(ctx.value("filter")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("advancement:pin", ctx -> {
            String nodeId = ctx.variable("node_id");
            boolean ok = nodeId != null && engine.catalog().nodes().containsKey(nodeId)
                    && engine.setPinnedRef(ctx.player(), "adv:" + nodeId);
            messages.sendArgs(ctx.player(), ok ? "advancement.pinned" : "advancement.unknown-node");
            host.reopenNodeDetail(ctx.player(), nodeId, AchievementUiHost.castFilter(ctx.value("filter")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("advancement:back", ctx -> {
            host.openAchievements(ctx.player(), AchievementUiHost.castFilter(ctx.value("filter")));
            return ActionResult.CONTINUE;
        });

        reg.registerActionHandle("challenge:submit_one", ctx -> handleChallengeSubmit(ctx, 1));
        reg.registerActionHandle("challenge:submit_five", ctx -> handleChallengeSubmit(ctx, 5));
        reg.registerActionHandle("challenge:submit_max", ctx -> handleChallengeSubmit(ctx, 0));
        reg.registerActionHandle("challenge:pin", ctx -> {
            String id = ctx.variable("challenge_id");
            boolean ok = id != null && modes.challenges().definition(id) != null
                    && engine.setPinnedRef(ctx.player(), "chl:" + id);
            messages.sendArgs(ctx.player(), ok ? "advancement.pinned" : "challenge.unknown");
            host.reopenChallengeDetail(ctx.player(), id, AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("challenge:back", ctx -> {
            host.openChallenges(ctx.player(), AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });

        reg.registerActionHandle("quest:start", ctx -> {
            String id = ctx.variable("quest_id");
            boolean ok = id != null && modes.quests().start(ctx.player(), id);
            messages.sendArgs(ctx.player(), ok ? "quest.started" : "quest.denied");
            host.reopenQuestDetail(ctx.player(), id, Boolean.TRUE.equals(ctx.value("from_daily")),
                    AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:pin", ctx -> {
            String id = ctx.variable("quest_id");
            boolean ok = id != null && modes.quests().definition(id) != null
                    && engine.setPinnedRef(ctx.player(), "qst:" + id);
            messages.sendArgs(ctx.player(), ok ? "advancement.pinned" : "quest.unknown");
            host.reopenQuestDetail(ctx.player(), id, Boolean.TRUE.equals(ctx.value("from_daily")),
                    AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:open_cancel", ctx -> {
            String id = ctx.variable("quest_id");
            host.openConfirmCancel(ctx.player(), id, Boolean.TRUE.equals(ctx.value("from_daily")),
                    AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:back", ctx -> {
            boolean fromDaily = Boolean.TRUE.equals(ctx.value("from_daily"));
            if (fromDaily) host.openDaily(ctx.player(), AchievementUiHost.strVal(ctx.value("return_group")));
            else host.openQuests(ctx.player(), AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:confirm_cancel", ctx -> {
            String id = ctx.variable("quest_id");
            boolean ok = id != null && modes.quests().cancel(ctx.player(), id);
            messages.sendArgs(ctx.player(), ok ? "quest.cancelled" : "quest.denied");
            boolean fromDaily = Boolean.TRUE.equals(ctx.value("from_daily"));
            if (fromDaily) host.openDaily(ctx.player(), AchievementUiHost.strVal(ctx.value("return_group")));
            else host.openQuests(ctx.player(), AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
        reg.registerActionHandle("quest:cancel_back", ctx -> {
            String id = ctx.variable("quest_id");
            host.openQuestDetail(ctx.player(), id, Boolean.TRUE.equals(ctx.value("from_daily")),
                    AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
            return ActionResult.CONTINUE;
        });
    }

    private ActionResult handleChallengeSubmit(DialogActionContext ctx, int times) {
        String id = ctx.variable("challenge_id");
        if (id != null) {
            var outcome = modes.challenges().submit(ctx.player(), id, times);
            host.sendChallengeSubmitFeedback(ctx.player(), outcome);
        }
        host.reopenChallengeDetail(ctx.player(), id, AchievementUiHost.strVal(ctx.value("return_group")), AchievementUiHost.strVal(ctx.value("return_owner")));
        return ActionResult.CONTINUE;
    }

    void registerMenuBindings(MenuRegistry registry) {
        registry.registerDataSource("advancement:tabs", MenuDataSource.ofList((player, session) -> {
            Filter filter = AchievementUiHost.filter(session);
            return engine.catalog().tabs().values().stream()
                    .filter(engine::isTabEnabled)
                    .filter(tab -> filter.owner().isEmpty() || filter.owner().equalsIgnoreCase(tab.ownerPlugin()))
                    .sorted(Comparator.comparingInt(AdvancementTabDef::order).thenComparing(AdvancementTabDef::id))
                    .toList();
        }, (player, session, tab) -> {
            Filter filter = AchievementUiHost.filter(session);
            var nodes = engine.catalog().tabNodes().getOrDefault(tab.id(), List.of());
            int done = 0;
            int total = 0;
            for (var node : nodes) {
                if (!engine.isEnabled(node)) continue;
                total++;
                if (engine.done(player.getUniqueId(), node.id())) done++;
            }
            return EntryData.builder(session)
                    .iconOverride(AchievementUiHost.nonBlank(tab.icon(), "BOOK"))
                    .var("tab_id", tab.id())
                    .componentVar("tab_title", host.renderText(player, tab.title(), Map.of()))
                    .var("tab_completed", done)
                    .var("tab_total", total)
                    .var("selected", tab.id().equals(filter.tab()))
                    .build();
        }));

        registry.registerDataSource("advancement:nodes", MenuDataSource.ofList((player, session) -> {
            Filter filter = AchievementUiHost.filter(session);
            return engine.nodes(player.getUniqueId()).stream()
                    .filter(view -> engine.isEnabled(view.node()) && host.visible(player, view))
                    .filter(view -> filter.owner().isEmpty() || filter.owner().equalsIgnoreCase(view.node().ownerPlugin()))
                    .filter(view -> filter.tab().isEmpty() || filter.tab().equals(view.node().tabId()))
                    .filter(view -> !filter.pending() || view.pending())
                    .toList();
        }, (player, session, view) -> {
            boolean sil = AchievementUiHost.silhouette(view);
            Component statusComp = messages.render(messages.resolveLocale(player),
                    view.pending() ? "status.claimable" : (view.done() ? "status.completed" : "status.in-progress"));
            return EntryData.builder(session)
                    .iconOverride(sil ? engine.settings().silhouetteIcon() : AchievementUiHost.nonBlank(view.node().icon(), "BOOK"))
                    .var("node_id", view.node().id())
                    .componentVar("node_title", host.nodeTitle(player, view))
                    .componentVar("node_desc", host.renderText(player,
                            sil ? view.node().silhouetteHint() : view.node().description(),
                            view.node().templateVars()))
                    .var("current", AchievementUiHost.format(view.current()))
                    .var("target", AchievementUiHost.format(view.target()))
                    .var("points", view.node().points())
                    .componentVar("status_label", statusComp)
                    .build();
        }));

        registry.registerAction("advancement:detail", ctx -> {
            host.openNodeDetail(ctx.player(), ctx.arg(0), AchievementUiHost.filter(ctx.session()));
        });
        registry.registerAction("advancement:all", ctx -> {
            host.openAchievements(ctx.player(), Filter.ALL);
        });
        registry.registerAction("advancement:pending", ctx -> {
            Filter cur = AchievementUiHost.filter(ctx.session());
            host.openAchievements(ctx.player(), new Filter(cur.owner(), cur.tab(), !cur.pending()));
        });
        registry.registerAction("advancement:owner", ctx -> {
            Filter cur = AchievementUiHost.filter(ctx.session());
            List<String> owners = engine.catalog().nodes().values().stream()
                    .map(node -> node.ownerPlugin())
                    .distinct().sorted().toList();
            host.openAchievements(ctx.player(), new Filter(AchievementUiHost.nextChoice(owners, cur.owner()), "", cur.pending()));
        });
        registry.registerAction("advancement:tab", ctx -> {
            Filter cur = AchievementUiHost.filter(ctx.session());
            String explicit = ctx.arg(0);
            if (explicit != null && !explicit.isBlank()) {
                String nextTab = explicit.equals(cur.tab()) ? "" : explicit;
                host.openAchievements(ctx.player(), new Filter(cur.owner(), nextTab, cur.pending()));
                return;
            }
            List<String> tabs = engine.catalog().tabs().keySet().stream()
                    .filter(tab -> cur.owner().isEmpty() || engine.catalog().tabNodes().getOrDefault(tab, List.of())
                            .stream().anyMatch(node -> node.ownerPlugin().equalsIgnoreCase(cur.owner())))
                    .sorted().toList();
            host.openAchievements(ctx.player(), new Filter(cur.owner(), AchievementUiHost.nextChoice(tabs, cur.tab()), cur.pending()));
        });
        registry.registerAction("advancement:claim-all", ctx -> {
            host.claimAllCombined(ctx.player());
            host.openAchievements(ctx.player(), AchievementUiHost.filter(ctx.session()));
        });

        registry.registerDataSource("progress:challenge-tiers", MenuDataSource.ofList((player, session) -> {
            String owner = AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_OWNER);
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
            String icon = unlocked ? AchievementUiHost.nonBlank(tier.icon(), "CHEST") : AchievementUiHost.nonBlank(tier.lockedIcon(), "IRON_BARS");
            Locale locale = messages.resolveLocale(player);
            Component titleComp = host.renderText(player, AchievementUiHost.nonBlank(tier.title(), tier.id()), Map.of());
            Component descComp = host.renderText(player, AchievementUiHost.nonBlank(tier.description(), ""), Map.of());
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
            String group = AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_GROUP);
            String owner = AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_OWNER);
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
                    ? AchievementUiHost.plain(messages.render(locale, "common.unlimited"))
                    : Integer.toString(def.maxTimes());
            long cdMs = view == null ? 0L : Math.max(0L, view.cooldownUntil() - System.currentTimeMillis());
            String cdText = cdMs > 0L
                    ? AchievementUiHost.formatDuration(cdMs)
                    : AchievementUiHost.plain(messages.render(locale, "common.ready"));
            Component titleComp = host.renderText(player, AchievementUiHost.nonBlank(def.title(), def.id()), Map.of());
            Component descComp = host.renderText(player, AchievementUiHost.nonBlank(def.description(), ""), Map.of());
            return EntryData.builder(session)
                    .iconOverride(AchievementUiHost.nonBlank(def.icon(), "WHEAT"))
                    .var("id", def.id())
                    .componentVar("title", titleComp)
                    .componentVar("desc", descComp)
                    .var("tier", def.tierId())
                    .var("count", completions)
                    .var("max_display", maxDisplay)
                    .var("cooldown_text", cdText)
                    .var("points", def.points())
                    .var("current", AchievementUiHost.format(view == null ? 0.0 : view.current()))
                    .var("target", AchievementUiHost.format(view == null ? def.totalTarget() : view.target()))
                    .var("can_submit", view != null && view.canSubmit())
                    .build();
        }));

        registry.registerAction("progress:filter-tier", ctx -> {
            String clicked = ctx.arg(0, "");
            String cur = AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_GROUP);
            String owner = AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_OWNER);
            String next = (!clicked.isEmpty() && clicked.equalsIgnoreCase(cur)) ? "" : clicked;
            host.openChallenges(ctx.player(), next, owner);
        });
        registry.registerAction("progress:challenge-detail", ctx -> {
            host.openChallengeDetail(ctx.player(), ctx.arg(0),
                    AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_GROUP),
                    AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_OWNER));
        });

        registry.registerDataSource("progress:quest-categories", MenuDataSource.ofList((player, session) -> {
            String owner = AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_OWNER);
            return modes.quests().categories().stream()
                    .filter(QuestService.Category::enabled)
                    .filter(cat -> owner.isEmpty() || owner.equalsIgnoreCase(cat.owner()))
                    .sorted(Comparator.comparing(QuestService.Category::id))
                    .toList();
        }, (player, session, cat) -> {
            Locale locale = messages.resolveLocale(player);
            int limit = modes.quests().questLimit(player.getUniqueId(), cat.id());
            return EntryData.builder(session)
                    .iconOverride(AchievementUiHost.nonBlank(cat.icon(), "BOOK"))
                    .var("category_id", cat.id())
                    .componentVar("category_title", host.renderText(player, AchievementUiHost.nonBlank(cat.title(), cat.id()), Map.of()))
                    .componentVar("category_desc", host.renderText(player, AchievementUiHost.nonBlank(cat.description(), ""), Map.of()))
                    .var("limit_display", limit > 0 ? Integer.toString(limit) : AchievementUiHost.plain(messages.render(locale, "common.unlimited")))
                    .build();
        }));

        registry.registerDataSource("progress:quests", MenuDataSource.ofList((player, session) -> {
            String group = AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_GROUP);
            String owner = AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_OWNER);
            return modes.quests().definitions().stream()
                    .filter(modes.quests()::isEnabled)
                    .filter(def -> owner.isEmpty() || owner.equalsIgnoreCase(def.owner()))
                    .filter(def -> group.isEmpty() || def.category().equalsIgnoreCase(group))
                    .toList();
        }, (player, session, def) -> projectQuestEntry(player, session, def, null, 0L)));

        registry.registerDataSource("progress:daily-quests", MenuDataSource.ofList((player, session) -> {
            String group = AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_GROUP);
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
            String cur = AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_GROUP);
            String owner = AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_OWNER);
            String next = (!clicked.isEmpty() && clicked.equalsIgnoreCase(cur)) ? "" : clicked;
            host.openQuests(ctx.player(), next, owner);
        });
        registry.registerAction("progress:quest-detail", ctx -> {
            boolean fromDaily = Boolean.TRUE.equals(ctx.session().attribute("from_daily"));
            host.openQuestDetail(ctx.player(), ctx.arg(0), fromDaily,
                    AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_GROUP),
                    AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_OWNER));
        });
        registry.registerAction("progress:quest-cancel-prompt", ctx -> {
            String qid = ctx.arg(0);
            boolean fromDaily = Boolean.TRUE.equals(ctx.session().attribute("from_daily"));
            String group = AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_GROUP);
            String owner = AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_OWNER);
            var view = qid == null ? null : modes.quests().view(ctx.player().getUniqueId(), qid);
            if (view != null && view.status() == QuestService.Status.ACTIVE && view.definition().cancellable()) {
                host.openConfirmCancel(ctx.player(), qid, fromDaily, group, owner);
            } else {
                host.openQuestDetail(ctx.player(), qid, fromDaily, group, owner);
            }
        });

        registry.registerDataSource("progress:claim-box", MenuDataSource.ofList((player, session) ->
                modes.pendingClaims(player.getUniqueId()), (player, session, entry) -> {
            List<ItemStack> items = modes.storage().decodeEntryItems(entry);
            ItemStack prototype = items.isEmpty() ? null : items.getFirst().clone();
            String rawTitle = AchievementUiHost.nonBlank(entry.title(), AchievementUiHost.nonBlank(entry.sourceId(), entry.sourceType()));
            Component titleComp = host.renderText(player, rawTitle, Map.of());
            List<String> rewardLines = new ArrayList<>();
            for (RewardDisplay display : entry.displays()) {
                if (!display.summary().isBlank()) {
                    rewardLines.add("<gray>- <white>" + AchievementUiHost.escapeMiniMessage(display.summary()) + "</white></gray>");
                }
            }
            if (rewardLines.isEmpty() && !items.isEmpty()) {
                for (ItemStack item : items) {
                    rewardLines.add("<gray>- <white>" + AchievementUiHost.escapeMiniMessage(RewardDisplay.forItem(item).summary()) + "</white></gray>");
                }
            }
            var builder = EntryData.builder(session)
                    .var("entry_id", entry.entryId())
                    .var("source", AchievementUiHost.nonBlank(entry.sourceId(), entry.sourceType()))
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
            host.sendClaimBoxSingleFeedback(ctx.player(), result);
            host.openClaimBox(ctx.player());
        });

        registry.registerAction("progress:claim", ctx -> {
            host.claimAllCombined(ctx.player());
            String origin = AchievementUiHost.strAttr(ctx.session(), "current_view");
            if (ProgressUiOpener.VIEW_CLAIM_BOX.equals(origin)) host.openClaimBox(ctx.player());
            else if (ProgressUiOpener.VIEW_OVERVIEW.equals(origin)) host.openOverview(ctx.player());
        });

        registry.registerDataSource("progress:leaderboard", MenuDataSource.ofList((player, session) -> {
            Period period = AchievementUiHost.parsePeriod(AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_LB_PERIOD));
            ScopeType scope = AchievementUiHost.parseScope(AchievementUiHost.strAttr(session, AchievementUiHost.ATTR_LB_SCOPE));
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
                        out.add(new LeaderboardRow(i + 1, AchievementUiHost.nonBlank(top.get(i).name(), top.get(i).player().toString()), top.get(i).points()));
                    }
                    return out;
                }
                if (scope == ScopeType.ISLAND) {
                    var top = engine.teamTop(ScopeType.ISLAND);
                    var out = new ArrayList<LeaderboardRow>(top.size());
                    for (int i = 0; i < top.size(); i++) {
                        out.add(new LeaderboardRow(i + 1, AchievementUiHost.nonBlank(top.get(i).displayName(), top.get(i).scopeKey().toString()), top.get(i).points()));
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
            Period period = AchievementUiHost.parsePeriod(ctx.arg(0, "all"));
            ScopeType scope = AchievementUiHost.parseScope(AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_LB_SCOPE));
            host.openLeaderboard(ctx.player(), period, scope);
        });
        registry.registerAction("progress:lb-scope", ctx -> {
            Period period = AchievementUiHost.parsePeriod(AchievementUiHost.strAttr(ctx.session(), AchievementUiHost.ATTR_LB_PERIOD));
            ScopeType scope = AchievementUiHost.parseScope(ctx.arg(0, "player"));
            host.openLeaderboard(ctx.player(), period, scope);
        });

        registry.registerAction("progress:open", ctx -> {
            String view = ctx.arg(0, ProgressUiOpener.VIEW_OVERVIEW);
            String group = ctx.arg(1, "");
            host.open(ctx.player(), view, group.isEmpty() ? null : group);
        });
        registry.registerAction("progress:toggle-toast", ctx -> {
            boolean muted = engine.setToastMuted(ctx.player(), !engine.isToastMuted(ctx.player().getUniqueId()));
            messages.sendArgs(ctx.player(), muted ? "advancement.toast-muted" : "advancement.toast-enabled");
            host.openOverview(ctx.player());
        });
        registry.registerAction("progress:toggle-hud", ctx -> {
            boolean next = !modes.isHudMuted(ctx.player().getUniqueId());
            modes.setHudMuted(ctx.player(), next);
            messages.sendArgs(ctx.player(), next ? "hud.muted" : "hud.enabled");
            host.openOverview(ctx.player());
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
        String remText = remMs > 0L ? AchievementUiHost.formatDuration(remMs) : AchievementUiHost.plain(messages.render(locale, "common.none"));
        var builder = EntryData.builder(session)
                .iconOverride(AchievementUiHost.nonBlank(def.icon(), poolId != null ? "CLOCK" : "WRITABLE_BOOK"))
                .var("id", def.id())
                .componentVar("title", host.renderText(player, AchievementUiHost.nonBlank(def.title(), def.id()), Map.of()))
                .componentVar("desc", host.renderText(player, AchievementUiHost.nonBlank(def.description(), ""), Map.of()))
                .var("category", def.category())
                .var("status", status.name())
                .componentVar("status_label", host.statusLabel(locale, status))
                .var("stage", stage)
                .var("stage_total", def.stages().size())
                .var("current", AchievementUiHost.format(cur))
                .var("target", AchievementUiHost.format(target))
                .var("pct", AchievementUiHost.formatPercent(cur, target))
                .var("remaining_time", remText)
                .var("cancellable", def.cancellable());
        if (poolId != null) {
            builder.var("pool_id", poolId).var("reset_in", AchievementUiHost.formatDuration(resetInMillis));
        }
        return builder.build();
    }
}
