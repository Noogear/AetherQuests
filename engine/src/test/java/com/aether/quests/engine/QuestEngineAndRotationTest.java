package com.aether.quests.engine;

import com.aether.action.ActionResult;
import com.aether.action.ConditionExpr;
import com.aether.action.EvalContext;
import com.aether.action.ReactionCancellation;
import com.aether.action.ReactionPlan;
import com.aether.action.ReactionSpec;
import com.aether.advancement.delivery.DeliveryRequest;
import com.aether.advancement.delivery.DeliveryResult;
import com.aether.advancement.delivery.ItemReward;
import com.aether.advancement.delivery.RewardDisplay;
import com.aether.advancement.model.AdvancementNodeDef;
import com.aether.advancement.objective.ObjectiveMode;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.QuestService.Category;
import com.aether.quests.api.QuestService.Definition;
import com.aether.quests.api.QuestService.Pack;
import com.aether.quests.api.QuestService.Pool;
import com.aether.quests.api.QuestService.PoolEntry;
import com.aether.quests.api.QuestService.Stage;
import com.aether.quests.api.QuestService.Status;
import com.aether.quests.api.QuestService.TimeWindow;
import com.aether.trigger.bus.TriggerSignal;
import com.aether.trigger.filter.AntiAbusePolicy;
import com.aether.trigger.filter.TriggerFilterCompiler;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class QuestEngineAndRotationTest {

    private static ObjectiveSpec blockObj(TestKit.Harness h, String block, double target) {
        var filter = TriggerFilterCompiler.compile(h.actions.registry(), null, Map.of("blocks", List.of(block)));
        return new ObjectiveSpec("vanilla:block_break", filter, target,
                ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE);
    }

    private static ReactionPlan stubItemReward(TestKit.Harness h, String prefix, Material mat, int qty) {
        h.actions.registry().registerPrefixCompiler(prefix, _ ->
                (ItemReward) _ -> new TestKit.StubItemStack(mat, qty));
        return ReactionPlan.compile(List.of(new ReactionSpec.ActionLine(prefix + ": 1")), h.actions.registry());
    }

    private static ReactionPlan countAction(TestKit.Harness h, String prefix, AtomicInteger counter) {
        h.actions.registry().registerPrefix(prefix, (_, _) -> counter.incrementAndGet());
        return ReactionPlan.compile(List.of(new ReactionSpec.ActionLine(prefix + ": ok")), h.actions.registry());
    }

    @Test
    void multiStageModesStageOverflowAutoStartAndActionWords(@TempDir Path dir) throws Exception {
        try (var h = new TestKit.Harness(dir, ProgressModes.Config.DEFAULT, 1_000_000L)) {
            var quests = h.modes.quests();
            var stage1Reward = stubItemReward(h, "stage_gem", Material.EMERALD, 8);
            var finalRewardHits = new AtomicInteger();

            // Stage 0 (ANY): stone x2 OR oak_log x2
            var stage0 = new Stage("s0",
                    List.of(blockObj(h, "minecraft:stone", 2), blockObj(h, "minecraft:oak_log", 2)),
                    AdvancementNodeDef.ObjectiveGroup.ANY, 1, stage1Reward, "Stage 1", "");
            // Stage 1 (MIN 2 of 3): coal_ore x1, iron_ore x1, gold_ore x1
            var stage1 = new Stage("s1",
                    List.of(blockObj(h, "minecraft:coal_ore", 1),
                            blockObj(h, "minecraft:iron_ore", 1),
                            blockObj(h, "minecraft:gold_ore", 1)),
                    AdvancementNodeDef.ObjectiveGroup.MIN, 2, ReactionPlan.EMPTY, "Stage 2", "");
            // Stage 2 (ALL): diamond_ore x1
            var stage2 = new Stage("s2",
                    List.of(blockObj(h, "minecraft:diamond_ore", 1)),
                    AdvancementNodeDef.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Stage 3", "");

            var mainQuest = new Definition("q:main", "core", "", ScopeType.PLAYER,
                    List.of(stage0, stage1, stage2), false, true, true, 0L, null,
                    false, 0L, 40, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    countAction(h, "q_main_done", finalRewardHits), ReactionPlan.EMPTY,
                    "Main Quest", "", "book", true);

            // Follow-up auto-start quest unlocked when quest_done: q:main
            var followUp = new Definition("q:followup", "core", "", ScopeType.PLAYER,
                    List.of(new Stage("f0", List.of(blockObj(h, "minecraft:stone", 1)),
                            AdvancementNodeDef.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "F1", "")),
                    true, true, true, 0L, null, false, 0L, 10,
                    h.actions.registry().compileCondition("quest_done: q:main"),
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, "Follow Up", "", "paper", true);

            quests.registerPack(h.plugin, "core", new Pack(List.of(), List.of(mainQuest, followUp), List.of()));

            // Player has completely full 1-slot inventory -> stage 0 on-complete item MUST overflow into prg_claim_box!
            var player = new TestKit.MockPlayer(UUID.randomUUID(), "Quester", 1);
            player.inventory.slots[0] = new TestKit.StubItemStack(Material.DIRT, 1);

            // Follow-up is LOCKED until main is completed
            assertEquals(Status.LOCKED, quests.view(player.id, "q:followup").status());

            // Start main quest via start_quest action word!
            assertEquals(ActionResult.CONTINUE,
                    h.actions.registry().compile("start_quest: q:main").execute(EvalContext.of(h.plugin, player.proxy)));
            assertTrue(h.actions.registry().compileCondition("quest_active: q:main")
                    .test(EvalContext.of(h.plugin, player.proxy)));
            assertEquals(Status.ACTIVE, quests.view(player.id, "q:main").status());

            // Satisfy Stage 0 (ANY) via oak_log x2
            h.bus.publish("vanilla:block_break", player.proxy, Map.of("block", "minecraft:oak_log"), 2);
            assertEquals(1, quests.view(player.id, "q:main").stageIndex());
            // Stage 0 on-complete item overflowed straight into prg_claim_box!
            assertEquals(1, h.modes.pendingClaimCount(player.id));

            // Satisfy Stage 1 (MIN 2 of 3) via coal_ore + gold_ore
            h.bus.publish("vanilla:block_break", player.proxy, Map.of("block", "minecraft:coal_ore"), 1);
            assertEquals(1, quests.view(player.id, "q:main").stageIndex());
            h.bus.publish("vanilla:block_break", player.proxy, Map.of("block", "minecraft:gold_ore"), 1);
            assertEquals(2, quests.view(player.id, "q:main").stageIndex());

            // Satisfy Stage 2 (ALL) via diamond_ore -> completes q:main AND auto-starts q:followup!
            h.bus.publish("vanilla:block_break", player.proxy, Map.of("block", "minecraft:diamond_ore"), 1);
            assertEquals(Status.COMPLETED, quests.view(player.id, "q:main").status());
            assertEquals(1, finalRewardHits.get());
            assertTrue(h.actions.registry().compileCondition("quest_done: q:main")
                    .test(EvalContext.of(h.plugin, player.proxy)));
            assertEquals(Status.ACTIVE, quests.view(player.id, "q:followup").status());

            // Cancel q:followup via cancel_quest action word
            assertEquals(ActionResult.CONTINUE,
                    h.actions.registry().compile("cancel_quest: q:followup").execute(EvalContext.of(h.plugin, player.proxy)));
            assertEquals(Status.AVAILABLE, quests.view(player.id, "q:followup").status());

            // Verify AdvancementService.delivery() "claim_box" channel routes overflow directly into prg_claim_box!
            var advReq = new DeliveryRequest(
                    player.id, ScopeType.PLAYER, player.id,
                    "achievement", "adv:test_overflow", "Test Achievement",
                    ReactionPlan.EMPTY,
                    List.of(new TestKit.StubItemStack(Material.DIAMOND, 4)),
                    List.of(new RewardDisplay("item", "minecraft:diamond", "Diamond x4")),
                    EvalContext.of(h.plugin, player.proxy)
            );
            int beforeClaims = h.modes.pendingClaimCount(player.id);
            DeliveryResult routed = h.deliveryRouter.route("auto", "claim_box", false, advReq, () -> true);
            assertEquals(DeliveryResult.QUEUED_CLAIM_BOX, routed);
            assertEquals(beforeClaims + 1, h.modes.pendingClaimCount(player.id));
        }
    }

    @Test
    void categoryPermissionLimitsProactiveExpiryAndNoExpiredNonRepeatableRestart(@TempDir Path dir) throws Exception {
        var config = new ProgressModes.Config(2, 64, ZoneOffset.UTC, 400L, ProgressFeedbackHud.Mode.ACTIONBAR, 0);
        try (var h = new TestKit.Harness(dir, config, 1_000_000L)) {
            var quests = h.modes.quests();
            var expiryHits = new AtomicInteger();

            var dailyCat = new Category("daily", "core", null, 1,
                    Map.of("aetherquests.limit.vip", 3, "aetherquests.limit.mvp", 5),
                    ConditionExpr.ALWAYS_TRUE, "Daily", "", "clock", true);

            var stage = new Stage("s0", List.of(blockObj(h, "minecraft:stone", 5)),
                    AdvancementNodeDef.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Mine", "");
            var q1 = new Definition("q1", "core", "daily", ScopeType.PLAYER, List.of(stage),
                    false, true, true, 10_000L, null, false, 0L, 10, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, countAction(h, "q1_expired", expiryHits),
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, "Q1", "", "stone", true);
            var q2 = new Definition("q2", "core", "daily", ScopeType.PLAYER, List.of(stage),
                    false, true, true, 0L, null, true, 0L, 10, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, "Q2", "", "stone", true);
            var q3 = new Definition("q3", "core", "daily", ScopeType.PLAYER, List.of(stage),
                    false, true, true, 0L, null, true, 0L, 10, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, "Q3", "", "stone", true);

            quests.registerPack(h.plugin, "cat", new Pack(List.of(dailyCat), List.of(q1, q2, q3), List.of()));
            var player = new TestKit.MockPlayer(UUID.randomUUID(), "VipTester", 9);

            // Non-VIP: category limit = 1 -> q1 starts, q2 blocked!
            assertTrue(quests.start(player.proxy, "q1"));
            assertFalse(quests.start(player.proxy, "q2"));

            // Grant VIP (limit 3) -> q2 and q3 now start!
            player.permissions.add("aetherquests.limit.vip");
            assertEquals(3, quests.questLimit(player.id, "daily"));
            assertTrue(quests.start(player.proxy, "q2"));
            assertTrue(quests.start(player.proxy, "q3"));

            // Grant MVP (limit 5) -> highest permission limit wins!
            player.permissions.add("aetherquests.limit.mvp");
            assertEquals(5, quests.questLimit(player.id, "daily"));

            // Advance past q1's 10s timeLimit and run proactive sweepExpired!
            h.clock.advanceMillis(10_001L);
            assertEquals(1, quests.sweepExpired(h.clock.millis()));
            assertEquals(1, expiryHits.get());
            assertEquals(Status.EXPIRED, quests.view(player.id, "q1").status());

            // Non-repeatable expired quest CANNOT be restarted!
            assertFalse(quests.start(player.proxy, "q1"));
            assertEquals(Status.EXPIRED, quests.view(player.id, "q1").status());
        }
    }

    @Test
    void rotationWindowCronNamedDaysMonthsShorthandAndRerollIsolation(@TempDir Path dir) throws Exception {
        // 1. RotationWindow cron & shorthand verification
        var utc = ZoneOffset.UTC;
        long base = ZonedDateTime.of(2026, 1, 5, 10, 0, 0, 0, utc).toInstant().toEpochMilli(); // Monday Jan 5 2026

        // Bare 5-field cron with named weekday range MON-FRI (no "cron:" prefix!)
        var weekday = RotationWindow.parse("0 12 * * MON-FRI", utc);
        long nextWeekday = weekday.nextResetAfter(base);
        assertEquals(ZonedDateTime.of(2026, 1, 5, 12, 0, 0, 0, utc).toInstant().toEpochMilli(), nextWeekday);

        // Named months (JAN,JUL) + wrap-around weekday FRI-MON
        var semiAnnual = RotationWindow.parse("0 0 0 1 JAN,JUL *", utc);
        assertEquals(ZonedDateTime.of(2026, 7, 1, 0, 0, 0, 0, utc).toInstant().toEpochMilli(),
                semiAnnual.nextResetAfter(base));
        var weekend = RotationWindow.parse("0 0 * * FRI-MON", utc);
        assertTrue(weekend.nextResetAfter(base) > base);

        // Shorthands: daily, weekly, monthly, 12h, 7d
        assertEquals(base + 14 * 3_600_000L, RotationWindow.parse("daily", utc).nextResetAfter(base));
        assertTrue(RotationWindow.parse("7d", utc).nextResetAfter(base) > base);
        assertTrue(RotationWindow.parse("12h", utc).nextResetAfter(base) > base);
        assertEquals(ZonedDateTime.of(2026, 2, 1, 0, 0, 0, 0, utc).toInstant().toEpochMilli(),
                RotationWindow.parse("monthly", utc).nextResetAfter(base));

        // no-repeat-last weighted draw test
        var entries = List.of(new PoolEntry("a", 1.0), new PoolEntry("b", 1.0), new PoolEntry("c", 1.0));
        var draw = RotationScheduler.draw(entries, 1, Set.of("a", "b"), new Random(42));
        assertEquals(List.of("c"), draw);

        // 2. Reroll cancels deselected active pooled quests & isolates pool_instance_id
        try (var h = new TestKit.Harness(dir, ProgressModes.Config.DEFAULT, base)) {
            var quests = h.modes.quests();
            var stage = new Stage("s0", List.of(blockObj(h, "minecraft:stone", 10)),
                    AdvancementNodeDef.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Mine", "");

            var qa = new Definition("pool:a", "core", "", ScopeType.PLAYER, List.of(stage),
                    true, true, true, 0L, null, true, 0L, 5, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    "A", "", "stone", true);
            var qb = new Definition("pool:b", "core", "", ScopeType.PLAYER, List.of(stage),
                    true, true, true, 0L, null, true, 0L, 5, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    "B", "", "stone", true);
            // Disabled quest in pool -> MUST pass validation and be skipped during draw!
            var qDisabled = new Definition("pool:off", "core", "", ScopeType.PLAYER, List.of(stage),
                    true, true, true, 0L, null, true, 0L, 5, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    "Off", "", "stone", false);

            var pool = new Pool("daily_pool", "core", ScopeType.PLAYER, "daily", 1, true,
                    List.of(new PoolEntry("pool:a", 1.0), new PoolEntry("pool:b", 1.0), new PoolEntry("pool:off", 10.0)),
                    true);

            quests.registerPack(h.plugin, "daily", new Pack(List.of(), List.of(qa, qb, qDisabled), List.of(pool)));

            var player = new TestKit.MockPlayer(UUID.randomUUID(), "Roller", 9);
            quests.onPlayerLoaded(player.proxy);

            List<String> firstDraw = quests.poolAssignment("daily_pool", player.id);
            assertEquals(1, firstDraw.size());
            assertNotEquals("pool:off", firstDraw.getFirst());
            String firstQuest = firstDraw.getFirst();
            assertEquals(Status.ACTIVE, quests.view(player.id, firstQuest).status());

            // Advance progress halfway on firstQuest
            h.bus.publish("vanilla:block_break", player.proxy, Map.of("block", "minecraft:stone"), 4);
            assertEquals(4.0, quests.view(player.id, firstQuest).current());

            // Reroll with noRepeatLast=true -> MUST select the OTHER quest, cancel firstQuest, and auto-start new quest!
            assertTrue(quests.rerollPool("daily_pool", player.id));
            List<String> secondDraw = quests.poolAssignment("daily_pool", player.id);
            assertEquals(1, secondDraw.size());
            String secondQuest = secondDraw.getFirst();
            assertNotEquals(firstQuest, secondQuest);
            assertEquals(Status.LOCKED, quests.view(player.id, firstQuest).status());
            assertEquals(Status.ACTIVE, quests.view(player.id, secondQuest).status());
            assertEquals(0.0, quests.view(player.id, secondQuest).current());
            assertTrue(quests.poolResetInMillis("daily_pool", player.id) > 0L);
        }
    }
}
