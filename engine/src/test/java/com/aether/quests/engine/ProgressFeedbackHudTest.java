package com.aether.quests.engine;

import com.aether.objective.ObjectiveGroup;

import com.aether.action.ConditionExpr;
import com.aether.action.ReactionPlan;
import com.aether.advancement.AdvancementService;
import com.aether.advancement.model.AdvancementNodeDef;
import com.aether.advancement.model.MemberLeavePolicy;
import com.aether.advancement.model.TeamDisbandPolicy;
import com.aether.objective.InteractiveTriggerChannel;
import com.aether.objective.ObjectiveMode;
import com.aether.objective.ObjectiveSpec;
import com.aether.advancement.storage.AdvancementStorage;
import com.aether.packet.advancement.AdvancementFrame;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.QuestService;
import com.aether.text.placeholder.registry.AetherPlaceholderHub;
import com.aether.trigger.filter.AntiAbusePolicy;
import com.aether.trigger.scope.ScopeType;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProgressFeedbackHudTest {

    @Test
    void throttlingHudMutedAndPinnedRefAcrossAdvChlQst(@TempDir Path dir) throws Exception {
        var config = new ProgressModes.Config(5, 64, ZoneOffset.UTC, 400L, ProgressFeedbackHud.Mode.BOTH, 0);
        try (var h = new TestKit.Harness(dir, config, 10_000L)) {
            var player = new TestKit.MockPlayer(UUID.randomUUID(), "HudUser", 9);

            // Register a challenge and a quest + mock an advancement view
            var chlDef = new ChallengeService.Definition("c:miner", "core", "", ScopeType.PLAYER,
                    List.of(new ObjectiveSpec("vanilla:block_break", ConditionExpr.ALWAYS_TRUE, 10,
                            ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE)),
                    true, false, 1, 0, 10,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.0,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "Stone Miner", "", "stone", true);
            h.modes.challenges().registerPack(h.plugin, "c", new ChallengeService.Pack(List.of(), List.of(chlDef)));
            h.modes.challenges().setProgress(player.id, "c:miner", 0, 3.0, false);

            var qstDef = new QuestService.Definition("q:hunter", "core", "", ScopeType.PLAYER,
                    List.of(new QuestService.Stage("s0",
                            List.of(new ObjectiveSpec("vanilla:entity_kill", ConditionExpr.ALWAYS_TRUE, 20,
                                    ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE)),
                            com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Hunt", "")),
                    false, true, true, 0L, null, false, 0L, 10, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    "Mob Hunter", "", "iron_sword", true);
            h.modes.quests().registerPack(h.plugin, "q", new QuestService.Pack(List.of(), List.of(qstDef), List.of()));
            h.modes.quests().start(player.proxy, "q:hunter");
            h.modes.quests().setProgress(player.id, "q:hunter", 0, 5.0, false);

            var advNode = new AdvancementNodeDef("a:first", "core", "tab:main", Set.of(), List.of(),
                    "First Step", "", "book", AdvancementFrame.TASK, AdvancementNodeDef.Visibility.ALWAYS,
                    false, "", null, 10, ScopeType.PLAYER, AdvancementNodeDef.SoloPolicy.LOCKED,
                    AdvancementNodeDef.RewardScope.PER_PLAYER, AdvancementNodeDef.ClaimMode.AUTO,
                    "claim_box", AdvancementNodeDef.ClaimPolicy.ANY_MEMBER, false, false,
                    List.of(new ObjectiveSpec(InteractiveTriggerChannel.CHECKMARK, ConditionExpr.ALWAYS_TRUE, 10,
                            ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE)),
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY);
            h.advViews.put("a:first", new AdvancementService.NodeView(
                    advNode, new AdvancementStorage.Owner(ScopeType.PLAYER, player.id),
                    new AdvancementStorage.Progress(List.of(7.0), 0L, null, 1L), false, false, false));

            var hud = h.modes.hud();
            var recent = new ProgressFeedbackHud.HudEntry("qst:q:hunter", "qst", "q:hunter", "Mob Hunter", 5, 20, false);

            // 1. First update succeeds (both ActionBar & BossBar)
            assertTrue(hud.notifyProgress(player.proxy, recent));
            assertEquals(1, player.actionBars.size());
            assertEquals(1, player.shownBars.size());
            assertTrue(PlainTextComponentSerializer.plainText().serialize(player.actionBars.getFirst()).contains("Mob Hunter"));

            // 2. Rapid burst within 400ms throttle window -> suppressed!
            h.clock.advanceMillis(200L);
            assertFalse(hud.notifyProgress(player.proxy, recent));
            assertEquals(1, player.actionBars.size());

            // 3. After 400ms -> allowed again; test pinned_ref priority for adv:, chl:, qst:!
            h.clock.advanceMillis(250L);
            h.advancements.setPinnedRef(player.proxy, "adv:a:first");
            assertTrue(hud.notifyProgress(player.proxy, recent));
            assertTrue(PlainTextComponentSerializer.plainText().serialize(player.actionBars.getLast()).contains("First Step 7/10"));

            h.clock.advanceMillis(450L);
            h.advancements.setPinnedRef(player.proxy, "chl:c:miner");
            assertTrue(hud.notifyProgress(player.proxy, recent));
            assertTrue(PlainTextComponentSerializer.plainText().serialize(player.actionBars.getLast()).contains("Stone Miner 3/10"));

            h.clock.advanceMillis(450L);
            h.advancements.setPinnedRef(player.proxy, "qst:q:hunter");
            assertTrue(hud.notifyProgress(player.proxy, recent));
            assertTrue(PlainTextComponentSerializer.plainText().serialize(player.actionBars.getLast()).contains("Mob Hunter 5/20"));

            // 4. hud_muted gating (backed by ScopedStateStore)
            h.modes.setHudMuted(player.proxy, true);
            assertTrue(h.modes.isHudMuted(player.id));
            assertEquals(1, player.hiddenBars.size()); // Active BossBar hidden immediately on mute!

            h.clock.advanceMillis(1_000L);
            int beforeCount = player.actionBars.size();
            assertFalse(hud.notifyProgress(player.proxy, recent));
            assertEquals(beforeCount, player.actionBars.size());

            // Verify ScopedStateStore persisted player:hud_muted = true
            assertEquals(Boolean.TRUE, h.stateStore.getFlag(
                    new com.aether.trigger.state.ScopedStateStore.Address(ScopeType.PLAYER, player.id, ProgressModes.HUD_MUTED_KEY)));

            // Unmute -> HUD resumes!
            h.modes.setHudMuted(player.proxy, false);
            assertFalse(h.modes.isHudMuted(player.id));
            assertTrue(hud.notifyProgress(player.proxy, recent));
            assertEquals(beforeCount + 1, player.actionBars.size());

            // 5. Verify global & quest PAPI placeholders (pinned_*, qst_*, rank_*, top_*) are SQL-free and accurate
            h.modes.storage().addPeriodPoints(new ProgressStorage.Owner(ScopeType.PLAYER, player.id), "HudUser", 75, h.clock.millis());
            h.modes.storage().refreshLeaderboardsAsync(h.clock.millis()).join();

            var papiHub = new AetherPlaceholderHub();
            var exp = papiHub.register(h.plugin, "aetherquests", "test", "1.0", false);
            h.modes.bindGlobalPlaceholders(exp, "aetherquests");
            h.modes.quests().bindPlaceholders(exp, "aetherquests", "qst_", true);
            assertEquals("qst", exp.resolve(player.proxy, "pinned_type"));
            assertEquals("Mob Hunter", exp.resolve(player.proxy, "pinned_title"));
            assertEquals("5", exp.resolve(player.proxy, "pinned_cur"));
            assertEquals("20", exp.resolve(player.proxy, "pinned_target"));
            assertEquals("1", exp.resolve(player.proxy, "qst_active_count"));
            assertEquals("ACTIVE", exp.resolve(player.proxy, "qst_node_q:hunter_status"));
            assertEquals("1", exp.resolve(player.proxy, "rank_all_player"));
            assertEquals("HudUser", exp.resolve(player.proxy, "top_all_player_1_name"));
            assertEquals("75", exp.resolve(player.proxy, "top_all_player_1_points"));
        }
    }
}
