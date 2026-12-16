package com.aether.quests.engine;

import com.aether.objective.ObjectiveGroup;

import com.aether.action.ActionResult;
import com.aether.action.ConditionExpr;
import com.aether.action.EvalContext;
import com.aether.action.ReactionCancellation;
import com.aether.action.ReactionPlan;
import com.aether.action.ReactionSpec;
import com.aether.action.delivery.DeliveryRequest;
import com.aether.action.delivery.DeliveryResult;
import com.aether.action.delivery.ItemReward;
import com.aether.action.delivery.RewardDisplay;
import com.aether.advancement.model.AdvancementNodeDef;
import com.aether.objective.InteractiveTriggerChannel;
import com.aether.objective.ObjectiveMode;
import com.aether.objective.ObjectiveSpec;
import com.aether.objective.PapiObjective;
import com.aether.objective.SampleResult;
import com.aether.objective.SubmitOutcome;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.QuestService.Category;
import com.aether.quests.api.QuestService.Definition;
import com.aether.quests.api.QuestService.Pack;
import com.aether.quests.api.QuestService.Pool;
import com.aether.quests.api.QuestService.PoolEntry;
import com.aether.quests.api.QuestService.Stage;
import com.aether.quests.api.QuestService.Status;
import com.aether.quests.api.QuestService.TimeWindow;
import com.aether.text.AetherText;
import com.aether.text.placeholder.ExternalPlaceholderBackend;
import com.aether.trigger.builtin.RepetitiveChannel;
import com.aether.trigger.builtin.SpatialRegionChannel;
import com.aether.trigger.bus.TriggerSignal;
import com.aether.trigger.filter.AntiAbusePolicy;
import com.aether.trigger.filter.TriggerFilterCompiler;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class QuestEngineAndRotationTest {

    private static ObjectiveSpec blockObj(TestKit.Harness h, String block, double target) {
        var filter = TriggerFilterCompiler.compile(h.actions.registry(), null, Map.of("blocks", List.of(block)));
        return new ObjectiveSpec("vanilla:block_break", filter, target,
                ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE);
    }

    private static ReactionPlan stubItemReward(TestKit.Harness h, String prefix, Material mat, int qty) {
        h.actions.registry().register(com.aether.action.ActionType.reward(
                com.aether.action.ActionKeys.of("test", prefix),
                _ -> (ItemReward) _ -> new TestKit.StubItemStack(mat, qty)));
        return ReactionPlan.compile(List.of(new ReactionSpec.ActionLine(prefix + ": 1")), h.actions.registry());
    }

    private static ReactionPlan countAction(TestKit.Harness h, String prefix, AtomicInteger counter) {
        h.actions.registry().register(com.aether.action.ActionType.simple(
                com.aether.action.ActionKeys.of("test", prefix),
                com.aether.action.meta.ActionRole.CUSTOM,
                (_, _) -> counter.incrementAndGet()));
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
                    com.aether.objective.ObjectiveGroup.ANY, 1, stage1Reward, "Stage 1", "");
            // Stage 1 (MIN 2 of 3): coal_ore x1, iron_ore x1, gold_ore x1
            var stage1 = new Stage("s1",
                    List.of(blockObj(h, "minecraft:coal_ore", 1),
                            blockObj(h, "minecraft:iron_ore", 1),
                            blockObj(h, "minecraft:gold_ore", 1)),
                    com.aether.objective.ObjectiveGroup.MIN, 2, ReactionPlan.EMPTY, "Stage 2", "");
            // Stage 2 (ALL): diamond_ore x1
            var stage2 = new Stage("s2",
                    List.of(blockObj(h, "minecraft:diamond_ore", 1)),
                    com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Stage 3", "");

            var mainQuest = new Definition("q:main", "core", "", ScopeType.PLAYER,
                    List.of(stage0, stage1, stage2), false, true, true, 0L, null,
                    false, 0L, 40, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    countAction(h, "q_main_done", finalRewardHits), ReactionPlan.EMPTY,
                    "Main Quest", "", "book", true);

            // Follow-up auto-start quest unlocked when quest_done: q:main
            var followUp = new Definition("q:followup", "core", "", ScopeType.PLAYER,
                    List.of(new Stage("f0", List.of(blockObj(h, "minecraft:stone", 1)),
                            com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "F1", "")),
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
                    player.id, "PLAYER", player.id,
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
                    com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Mine", "");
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
                    com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Mine", "");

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

    @Test
    void questsSupportInteractiveAtomicAndIncrementalStagesWithMixedPassiveAndActionWord(@TempDir Path dir) throws Exception {
        try (var h = new TestKit.Harness(dir, ProgressModes.Config.DEFAULT, 1_000_000L)) {
            var quests = h.modes.quests();
            var rewardHits = new AtomicInteger();
            var denyHits = new AtomicInteger();

            var scannedMat = new AtomicReference<>(Material.STONE);
            World mockWorld = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                    (w, method, args) -> switch (method.getName()) {
                        case "getName" -> "world";
                        case "getMinHeight" -> 0;
                        case "getMaxHeight" -> 16;
                        case "isChunkLoaded" -> true;
                        case "getBlockAt" -> {
                            int bx = (int) args[0], by = (int) args[1], bz = (int) args[2];
                            Material mat = (bx == 2 && by == 4 && bz == 2) ? scannedMat.get() : Material.AIR;
                            yield (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
                                    (_, bm, _) -> switch (bm.getName()) {
                                        case "getType" -> mat;
                                        case "getX" -> bx;
                                        case "getY" -> by;
                                        case "getZ" -> bz;
                                        case "getWorld" -> w;
                                        case "equals" -> false;
                                        case "hashCode" -> bx * 31 + by * 17 + bz;
                                        default -> null;
                                    });
                        }
                        default -> null;
                    });

            // Stage 0 (incremental): submit 10 wheat
            var stage0 = new Stage("deliver",
                    List.of(new ObjectiveSpec(InteractiveTriggerChannel.SUBMIT_ITEM, ConditionExpr.ALWAYS_TRUE,
                            10, ObjectiveMode.INCREMENTAL, Map.of("item", "minecraft:wheat", "consume", true), TestKit.NO_ABUSE)),
                    com.aether.objective.ObjectiveGroup.ALL, 1, false, ReactionPlan.EMPTY, "Deliver Wheat", "");

            // Stage 1 (atomic mixed passive + interactive): break 2 stone + pay 50 coins + 20 exp + nearby diamond_block
            var stage1 = new Stage("ritual",
                    List.of(
                            blockObj(h, "minecraft:stone", 2),
                            new ObjectiveSpec(InteractiveTriggerChannel.SUBMIT_CURRENCY, ConditionExpr.ALWAYS_TRUE,
                                    50.0, ObjectiveMode.INCREMENTAL, Map.of("currency", "coins", "consume", true), TestKit.NO_ABUSE),
                            new ObjectiveSpec(InteractiveTriggerChannel.SUBMIT_EXP, ConditionExpr.ALWAYS_TRUE,
                                    20, ObjectiveMode.INCREMENTAL, Map.of("consume", true), TestKit.NO_ABUSE),
                            new ObjectiveSpec(InteractiveTriggerChannel.NEARBY_SCAN, ConditionExpr.ALWAYS_TRUE,
                                    1, ObjectiveMode.INCREMENTAL, Map.of("radius", 2, "blocks", Map.of("minecraft:diamond_block", 1)), TestKit.NO_ABUSE)
                    ),
                    com.aether.objective.ObjectiveGroup.ALL, 1, true, ReactionPlan.EMPTY, "Ritual", "");

            var quest = new Definition("q:supply", "core", "", ScopeType.PLAYER,
                    List.of(stage0, stage1), false, true, true, 0L, null,
                    false, 0L, 25, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    countAction(h, "q_supply_done", rewardHits),
                    countAction(h, "q_supply_deny", denyHits),
                    "Supply Chain", "", "wheat", true);

            quests.registerPack(h.plugin, "supply", new Pack(List.of(), List.of(quest), List.of()));

            var player = new TestKit.MockPlayer(UUID.randomUUID(), "Merchant", 9);
            player.location.set(new Location(mockWorld, 2, 4, 2));
            h.setCoins(100.0);
            player.expPoints.set(50);

            // Submitting before starting returns NOT_ACTIVE
            assertEquals(SubmitOutcome.REASON_NOT_ACTIVE, quests.submit(player.proxy, "q:supply").reason());

            assertTrue(quests.start(player.proxy, "q:supply"));

            // Incremental partial submit (4/10 wheat) -> REASON_PROGRESSED
            player.inventory.slots[0] = new TestKit.StubItemStack(Material.WHEAT, 4);
            var partial = quests.submit(player.proxy, "q:supply");
            assertTrue(partial.success());
            assertEquals(SubmitOutcome.REASON_PROGRESSED, partial.reason());
            assertEquals(0, player.inventory.count(Material.WHEAT));
            assertEquals(4.0, quests.view(player.id, "q:supply").current());
            assertEquals(0, quests.view(player.id, "q:supply").stageIndex());

            // Remaining 6 wheat -> completes Stage 0 and advances to Stage 1!
            player.inventory.slots[0] = new TestKit.StubItemStack(Material.WHEAT, 6);
            var stageDone = quests.submit(player.proxy, "q:supply");
            assertTrue(stageDone.success());
            assertEquals(SubmitOutcome.REASON_OK, stageDone.reason());
            assertEquals(1, quests.view(player.id, "q:supply").stageIndex());

            // Stage 1 atomic submit FAILS while passive stone objective (0/2) is incomplete -> ZERO coins/exp deducted!
            scannedMat.set(Material.DIAMOND_BLOCK);
            var failPassive = quests.submit(player.proxy, "q:supply");
            assertFalse(failPassive.success());
            assertEquals(SubmitOutcome.REASON_INSUFFICIENT, failPassive.reason());
            assertEquals(100_00L, h.coinsMinor());
            assertEquals(50, player.expPoints.get());
            assertEquals(1, denyHits.get());

            // Satisfy passive stone x2, then remove diamond_block -> atomic submit still FAILS with ZERO deduction!
            h.bus.publish("vanilla:block_break", player.proxy, Map.of("block", "minecraft:stone"), 2);
            scannedMat.set(Material.STONE);
            assertEquals(SubmitOutcome.REASON_INSUFFICIENT, quests.submit(player.proxy, "q:supply").reason());
            assertEquals(100_00L, h.coinsMinor());
            assertEquals(50, player.expPoints.get());

            // Place diamond_block and submit via submit_quest action word -> completes entire quest atomically!
            scannedMat.set(Material.DIAMOND_BLOCK);
            assertEquals(ActionResult.CONTINUE,
                    h.actions.registry().compile("submit_quest: q:supply").execute(EvalContext.of(h.plugin, player.proxy)));
            assertEquals(Status.COMPLETED, quests.view(player.id, "q:supply").status());
            assertEquals(50_00L, h.coinsMinor());
            assertEquals(30, player.expPoints.get());
            assertEquals(1, rewardHits.get());
        }
    }

    @Test
    void questsSupportSpatialIsolationPapiPollingAndStatefulSamplers(@TempDir Path dir) throws Exception {
        try (var h = new TestKit.Harness(dir, ProgressModes.Config.DEFAULT, 1_000_000L)) {
            var quests = h.modes.quests();
            var player = new TestKit.MockPlayer(UUID.randomUUID(), "Scout", 9);

            var reg = h.bus.registrar(h.plugin);
            reg.declare("custom:power");
            var powerLevel = new AtomicInteger(10);
            h.objectiveRegistry.registerStateful(h.plugin, "custom:power",
                    (_, _) -> new SampleResult(powerLevel.get(), Map.of("power", Integer.toString(powerLevel.get()))));

            // Quest A: Stage 0 = spatial:reach_location, Stage 1 = builtin:papi (STATEFUL_VALUE >= 30), Stage 2 = custom:power (STATEFUL_VALUE >= 10, auto-completed on transition!)
            var qA = new Definition("q:scout_a", "core", "", ScopeType.PLAYER,
                    List.of(
                            new Stage("reach_a",
                                    List.of(new ObjectiveSpec(SpatialRegionChannel.REACH, ConditionExpr.ALWAYS_TRUE, 1,
                                            ObjectiveMode.INCREMENTAL, Map.of("world", "world", "x", 10, "y", 64, "z", 10, "radius", 8), TestKit.NO_ABUSE)),
                                    com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Reach A", ""),
                            new Stage("papi_stage",
                                    List.of(new ObjectiveSpec(PapiObjective.ID, ConditionExpr.ALWAYS_TRUE, 30,
                                            ObjectiveMode.STATEFUL_VALUE, Map.of("placeholder", "%test_rep%"), TestKit.NO_ABUSE)),
                                    com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Rep 30", ""),
                            new Stage("stateful_stage",
                                    List.of(new ObjectiveSpec("custom:power", ConditionExpr.ALWAYS_TRUE, 10,
                                            ObjectiveMode.STATEFUL_VALUE, Map.of("value-var", "power"), TestKit.NO_ABUSE)),
                                    com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Power 10", "")
                    ),
                    false, true, true, 0L, null, false, 0L, 20, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    "Scout A", "", "map", true);

            // Quest B: spatial:reach_location in the SAME world (must not trigger when q:scout_a's objective fires!)
            var qB = new Definition("q:scout_b", "core", "", ScopeType.PLAYER,
                    List.of(new Stage("reach_b",
                            List.of(new ObjectiveSpec(SpatialRegionChannel.REACH, ConditionExpr.ALWAYS_TRUE, 1,
                                    ObjectiveMode.INCREMENTAL, Map.of("world", "world", "x", 999, "y", 64, "z", 999, "radius", 8), TestKit.NO_ABUSE)),
                            com.aether.objective.ObjectiveGroup.ALL, 1, ReactionPlan.EMPTY, "Reach B", "")),
                    false, true, true, 0L, null, false, 0L, 10, ConditionExpr.ALWAYS_TRUE,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    "Scout B", "", "map", true);

            assertEquals(0, h.bus.demand(RepetitiveChannel.PLAYER));
            quests.registerPack(h.plugin, "scout", new Pack(List.of(), List.of(qA, qB), List.of()));
            assertTrue(h.bus.demand(RepetitiveChannel.PLAYER) > 0);

            assertTrue(quests.start(player.proxy, "q:scout_a"));
            assertTrue(quests.start(player.proxy, "q:scout_b"));

            // Spatial signal targeted at qst:q:scout_a/0/0 advances q:scout_a to stage 1 without touching q:scout_b!
            var rep = new AtomicInteger(15);
            ExternalPlaceholderBackend backend = (_, id, params) ->
                    "test".equals(id) && "rep".equals(params) ? Integer.toString(rep.get()) : null;
            AetherText.withPlaceholderBackend(backend, () -> {
                h.bus.publish(SpatialRegionChannel.REACH, player.proxy,
                        Map.of(TriggerSignal.OBJECTIVE, "qst:q:scout_a/0/0"), 1.0);
                assertEquals(1, quests.view(player.id, "q:scout_a").stageIndex());
                // Instant stateful scan on stage transition already sampled %rep%=15!
                assertEquals(15.0, quests.view(player.id, "q:scout_a").current());
                assertEquals(Status.ACTIVE, quests.view(player.id, "q:scout_b").status());
                assertEquals(0.0, quests.view(player.id, "q:scout_b").current());

                // Raise %rep% to 30 -> repetitive:player finishes stage 1 -> stage 2 custom:power=10 auto-samples & completes entire quest!
                rep.set(30);
                h.bus.publish(RepetitiveChannel.PLAYER, player.proxy, Map.of(), 1.0);
                assertEquals(Status.COMPLETED, quests.view(player.id, "q:scout_a").status());
                return null;
            });

            // Disabling q:scout_a drops repetitive:player demand back to 0!
            quests.setEnabledOverride("q:scout_a", false);
            assertEquals(0, h.bus.demand(RepetitiveChannel.PLAYER));
        }
    }
}
