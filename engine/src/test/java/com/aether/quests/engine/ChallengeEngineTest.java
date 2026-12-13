package com.aether.quests.engine;

import com.aether.action.Action;
import com.aether.action.ActionResult;
import com.aether.action.ConditionExpr;
import com.aether.action.EvalContext;
import com.aether.action.ReactionPlan;
import com.aether.action.ReactionSpec;
import com.aether.advancement.delivery.ItemReward;
import com.aether.advancement.model.MemberLeavePolicy;
import com.aether.advancement.model.TeamDisbandPolicy;
import com.aether.advancement.objective.InteractiveTriggerChannel;
import com.aether.advancement.objective.ObjectiveMode;
import com.aether.advancement.objective.ObjectiveSpec;
import com.aether.advancement.scope.TeamAdvancementPolicy;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.ChallengeService.Definition;
import com.aether.quests.api.ChallengeService.Pack;
import com.aether.quests.api.ChallengeService.SubmitOutcome;
import com.aether.quests.api.ChallengeService.Tier;
import com.aether.text.placeholder.registry.AetherPlaceholderHub;
import com.aether.trigger.filter.AntiAbusePolicy;
import com.aether.trigger.scope.ScopeProvider;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ChallengeEngineTest {

    private static ReactionPlan countAction(TestKit.Harness h, String prefix, AtomicInteger counter) {
        h.actions.registry().registerPrefix(prefix, (_, _) -> counter.incrementAndGet());
        return ReactionPlan.compile(List.of(new ReactionSpec.ActionLine(prefix + ": ok")), h.actions.registry());
    }

    private static ReactionPlan stubItemReward(TestKit.Harness h, String prefix, Material mat, int qty) {
        h.actions.registry().registerPrefixCompiler(prefix, _ ->
                (ItemReward) _ -> new TestKit.StubItemStack(mat, qty));
        return ReactionPlan.compile(List.of(new ReactionSpec.ActionLine(prefix + ": 1")), h.actions.registry());
    }

    @Test
    void tierWaiverUnknownTierValidationAndTierRewards(@TempDir Path dir) throws Exception {
        try (var h = new TestKit.Harness(dir, ProgressModes.Config.DEFAULT, 1_000_000L)) {
            var engine = h.modes.challenges();
            var tierRewardCount = new AtomicInteger();

            var novice = new Tier("novice", "aethersky", 1, 1, ScopeType.PLAYER,
                    ConditionExpr.ALWAYS_TRUE, countAction(h, "test_tier_reward", tierRewardCount),
                    "Novice", "", "wheat", "barrier", true);
            var expert = new Tier("expert", "aethersky", 2, 0, ScopeType.PLAYER,
                    ConditionExpr.ALWAYS_TRUE, ReactionPlan.EMPTY,
                    "Expert", "", "diamond", "barrier", true);

            var checkObj = new ObjectiveSpec(InteractiveTriggerChannel.CHECKMARK,
                    ConditionExpr.ALWAYS_TRUE, 1, ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE);

            // Unknown tier reference -> MUST be flagged as ValidationDiagnostic ERROR!
            var orphan = new Definition("orphan", "aethersky", "nonexistent_tier", ScopeType.PLAYER,
                    List.of(checkObj), true, false, 1, 0, 5,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.0,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "Orphan", "", "stone", true);
            var report = engine.validatePack(new Pack(List.of(novice), List.of(orphan)), Set.of());
            assertFalse(report.ok());
            assertTrue(report.errors().stream().anyMatch(d -> d.message().contains("Unknown challenge tier")));
            assertThrows(IllegalArgumentException.class,
                    () -> engine.registerPack(h.plugin, "bad", new Pack(List.of(novice), List.of(orphan))));

            // Valid 2-tier setup: novice has 2 challenges with waiver=1 -> completing 1 unlocks expert!
            var c1 = new Definition("aethersky:c1", "aethersky", "novice", ScopeType.PLAYER,
                    List.of(checkObj), true, false, 1, 0, 10,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.0,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "C1", "", "wheat", true);
            var c2 = new Definition("aethersky:c2", "aethersky", "novice", ScopeType.PLAYER,
                    List.of(checkObj), true, false, 1, 0, 10,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.0,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "C2", "", "wheat", true);
            var c3 = new Definition("aethersky:c3", "aethersky", "expert", ScopeType.PLAYER,
                    List.of(checkObj), true, false, 1, 0, 25,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.0,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "C3", "", "diamond", true);

            engine.registerPack(h.plugin, "sky", new Pack(List.of(novice, expert), List.of(c1, c2, c3)));
            var player = new TestKit.MockPlayer(UUID.randomUUID(), "Alice", 9);

            // Initially expert is LOCKED, novice waiverLeft = 1 (need 2-1=1 completion)
            assertEquals(1, engine.tierView(player.id, "novice").waiverLeft());
            assertFalse(engine.tierView(player.id, "expert").unlocked());
            assertEquals(SubmitOutcome.REASON_LOCKED, engine.submit(player.proxy, "aethersky:c3", 1).reason());

            // Complete c1 -> expert UNLOCKS via waiver=1, but novice tierReward waits for ALL novice challenges
            assertTrue(engine.submit(player.proxy, "aethersky:c1", 1).success());
            assertEquals(0, engine.tierView(player.id, "novice").waiverLeft());
            assertTrue(engine.tierView(player.id, "expert").unlocked());
            assertEquals(0, tierRewardCount.get());
            assertTrue(engine.submit(player.proxy, "aethersky:c3", 1).success());

            // Complete c2 -> novice tierReward fires exactly once!
            assertTrue(engine.submit(player.proxy, "aethersky:c2", 1).success());
            assertEquals(1, tierRewardCount.get());

            // Verify challenge_done condition & complete_challenge action + placeholders
            var doneCond = h.actions.registry().compileCondition("challenge_done: aethersky:c1");
            assertTrue(doneCond.test(EvalContext.of(h.plugin, player.proxy)));

            var hub = new AetherPlaceholderHub();
            var exp = hub.register(h.plugin, "aethersky", "test", "1.0", false);
            engine.bindPlaceholders("aethersky", exp.module("chl", "aethersky"));
            assertEquals("3", exp.resolve(player.proxy, "chl_completed"));
            assertEquals("3", exp.resolve(player.proxy, "chl_total"));
            assertEquals("true", exp.resolve(player.proxy, "chl_tier_expert_unlocked"));
            assertEquals("1", exp.resolve(player.proxy, "chl_node_c1_count"));
        }
    }

    @Test
    void atomicSubmitZeroDeductOnFailureFreeBatchBlockedAndConsumingMaxBatch(@TempDir Path dir) throws Exception {
        try (var h = new TestKit.Harness(dir, ProgressModes.Config.DEFAULT, 1_000_000L)) {
            var engine = h.modes.challenges();
            var firstHits = new AtomicInteger();
            var repeatHits = new AtomicInteger();

            var submitItem = new ObjectiveSpec(InteractiveTriggerChannel.SUBMIT_ITEM, ConditionExpr.ALWAYS_TRUE,
                    4, ObjectiveMode.INCREMENTAL, Map.of("item", "minecraft:wheat", "consume", true), TestKit.NO_ABUSE);
            var submitCoins = new ObjectiveSpec(InteractiveTriggerChannel.SUBMIT_CURRENCY, ConditionExpr.ALWAYS_TRUE,
                    10.0, ObjectiveMode.INCREMENTAL, Map.of("currency", "coins", "consume", true), TestKit.NO_ABUSE);
            var submitExpPts = new ObjectiveSpec(InteractiveTriggerChannel.SUBMIT_EXP, ConditionExpr.ALWAYS_TRUE,
                    20, ObjectiveMode.INCREMENTAL, Map.of("consume", true), TestKit.NO_ABUSE);
            var submitExpLvl = new ObjectiveSpec(InteractiveTriggerChannel.SUBMIT_EXP, ConditionExpr.ALWAYS_TRUE,
                    2, ObjectiveMode.INCREMENTAL, Map.of("mode", "level", "consume", true), TestKit.NO_ABUSE);

            var atomicBundle = new Definition("bundle", "core", "", ScopeType.PLAYER,
                    List.of(submitItem, submitCoins, submitExpPts, submitExpLvl),
                    true, true, 10, 0L, 15,
                    countAction(h, "bundle_first", firstHits),
                    countAction(h, "bundle_repeat", repeatHits),
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ConditionExpr.ALWAYS_TRUE, 0.0, MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET,
                    "Bundle", "", "wheat", true);

            // Non-consuming repeatable challenge -> MUST be capped to maxBatch = 1!
            var nonConsumingCheck = new ObjectiveSpec(InteractiveTriggerChannel.CHECKMARK, ConditionExpr.ALWAYS_TRUE,
                    1, ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE);
            var freeRepeatable = new Definition("free_repeat", "core", "", ScopeType.PLAYER,
                    List.of(nonConsumingCheck),
                    true, true, 0, 0L, 1,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.0,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "Free", "", "paper", true);

            // Cooldown + item overflow challenge
            var overflowReward = stubItemReward(h, "give_emeralds", Material.EMERALD, 64);
            var cooldownOverflow = new Definition("cool_overflow", "core", "", ScopeType.PLAYER,
                    List.of(new ObjectiveSpec(InteractiveTriggerChannel.SUBMIT_ITEM, ConditionExpr.ALWAYS_TRUE,
                            1, ObjectiveMode.INCREMENTAL, Map.of("item", "minecraft:wheat", "consume", true), TestKit.NO_ABUSE)),
                    true, true, 5, 5_000L, 5,
                    overflowReward, overflowReward, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.0,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "Cool", "", "emerald", true);

            engine.registerPack(h.plugin, "core", new Pack(List.of(), List.of(atomicBundle, freeRepeatable, cooldownOverflow)));

            var player = new TestKit.MockPlayer(UUID.randomUUID(), "Miner", 2);
            player.inventory.slots[0] = new TestKit.StubItemStack(Material.WHEAT, 12); // enough for 3
            h.setCoins(25.0); // only enough for 2 (20 coins)
            player.expPoints.set(100); // enough for 5
            player.level.set(1); // ONLY 1 level, needs 2 -> FAILS!

            // Atomic failure: ZERO wheat, ZERO coins, ZERO exp points, ZERO levels deducted!
            var failed = engine.submit(player.proxy, "bundle", 1);
            assertFalse(failed.success());
            assertEquals(SubmitOutcome.REASON_INSUFFICIENT, failed.reason());
            assertEquals(12, player.inventory.count(Material.WHEAT));
            assertEquals(2500L, h.coinsMinor());
            assertEquals(100, player.expPoints.get());
            assertEquals(1, player.level.get());

            // Give 6 levels -> now affordable count is 2 (limited by 25 coins -> 2*10=20)
            player.level.set(6);
            // Asking explicitly for 3 -> atomic failure, ZERO deducted!
            assertFalse(engine.submit(player.proxy, "bundle", 3).success());
            assertEquals(12, player.inventory.count(Material.WHEAT));
            assertEquals(2500L, h.coinsMinor());

            // Asking for max (times <= 0) -> completes 2! (1st gets firstRewards, 2nd gets repeatRewards!)
            var maxRes = engine.submit(player.proxy, "bundle", 0);
            assertTrue(maxRes.success());
            assertEquals(2, maxRes.completedTimes());
            assertEquals(1, firstHits.get());
            assertEquals(1, repeatHits.get());
            assertEquals(4, player.inventory.count(Material.WHEAT));
            assertEquals(500L, h.coinsMinor());
            assertEquals(60, player.expPoints.get());
            assertEquals(2, player.level.get());

            // Free repeatable batch exploit BLOCKED (capped to 1 even for times=64 and times=0!)
            var free64 = engine.submit(player.proxy, "free_repeat", 64);
            assertTrue(free64.success());
            assertEquals(1, free64.completedTimes());
            var freeMax = engine.submit(player.proxy, "free_repeat", 0);
            assertTrue(freeMax.success());
            assertEquals(1, freeMax.completedTimes());

            // Cooldown + full inventory overflow into prg_claim_box
            player.inventory.slots[0] = new TestKit.StubItemStack(Material.WHEAT, 2);
            player.inventory.slots[1] = new TestKit.StubItemStack(Material.STONE, 1); // inventory now completely full (2 slots)
            var overflowRes = engine.submit(player.proxy, "cool_overflow", 1);
            assertTrue(overflowRes.success());
            assertEquals(1, overflowRes.completedTimes());
            assertEquals(1, overflowRes.overflowCount());
            assertEquals(1, h.modes.pendingClaimCount(player.id));

            // Immediately re-submitting hits COOLDOWN
            assertEquals(SubmitOutcome.REASON_COOLDOWN, engine.submit(player.proxy, "cool_overflow", 1).reason());
            // Advance clock past 5s cooldown -> succeeds!
            h.clock.advanceMillis(5_001L);
            assertTrue(engine.submit(player.proxy, "cool_overflow", 1).success());
        }
    }

    @Test
    void teamPolicyContributionOnlineRatioAndOfflineCompleteAction(@TempDir Path dir) throws Exception {
        try (var h = new TestKit.Harness(dir, ProgressModes.Config.DEFAULT, 1_000_000L)) {
            UUID islandId = UUID.randomUUID();
            UUID playerId = UUID.randomUUID();
            var player = new TestKit.MockPlayer(playerId, "Member", 9);

            h.scopes.register(h.plugin, new ScopeProvider() {
                @Override public ScopeType scopeType() { return ScopeType.ISLAND; }
                @Override public Object resolveScopeKey(UUID id) { return islandId; }
                @Override public Collection<UUID> onlineMembers(Object key) { return List.of(playerId); }
                @Override public String displayName(Object key) { return "SkyIsle"; }
            });

            var allowContribute = new AtomicBoolean(false);
            var ratio = new AtomicReference<>(0.25);
            h.teamPolicies.register(h.plugin, new TeamAdvancementPolicy() {
                @Override public ScopeType scopeType() { return ScopeType.ISLAND; }
                @Override public boolean canClaimTeamReward(UUID p, Object k) { return true; }
                @Override public long memberJoinedAtMs(Object k, UUID p) { return 1L; }
                @Override public boolean canContribute(UUID p, Object k) { return allowContribute.get(); }
                @Override public double onlineRatio(Object k) { return ratio.get(); }
            });

            var teamChl = new Definition("isl_chl", "aethersky", "", ScopeType.ISLAND,
                    List.of(new ObjectiveSpec(InteractiveTriggerChannel.CHECKMARK, ConditionExpr.ALWAYS_TRUE,
                            1, ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE)),
                    true, false, 1, 0L, 50,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.5,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "Island Task", "", "grass_block", true);
            h.modes.challenges().registerPack(h.plugin, "sky", new Pack(List.of(), List.of(teamChl)));

            assertEquals(SubmitOutcome.REASON_CONTRIBUTE_DENIED,
                    h.modes.challenges().submit(player.proxy, "isl_chl", 1).reason());

            allowContribute.set(true);
            assertEquals(SubmitOutcome.REASON_ONLINE_RATIO,
                    h.modes.challenges().submit(player.proxy, "isl_chl", 1).reason());

            ratio.set(0.75);
            assertTrue(h.modes.challenges().submit(player.proxy, "isl_chl", 1).success());

            // Offline complete via complete_challenge action / direct complete(UUID)
            UUID offlineId = UUID.randomUUID();
            var soloChl = new Definition("solo_offline", "core", "", ScopeType.PLAYER,
                    List.of(new ObjectiveSpec(InteractiveTriggerChannel.CHECKMARK, ConditionExpr.ALWAYS_TRUE,
                            1, ObjectiveMode.INCREMENTAL, Map.of(), TestKit.NO_ABUSE)),
                    true, false, 1, 0L, 30,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY, ReactionPlan.EMPTY,
                    ReactionPlan.EMPTY, ReactionPlan.EMPTY, ConditionExpr.ALWAYS_TRUE, 0.0,
                    MemberLeavePolicy.KEEP, TeamDisbandPolicy.RESET, "Solo", "", "stone", true);
            h.modes.challenges().registerPack(h.plugin, "solo", new Pack(List.of(), List.of(soloChl)));

            assertTrue(h.modes.challenges().complete(offlineId, "solo_offline"));
            assertEquals(1, h.modes.challenges().view(offlineId, "solo_offline").completions());
            assertTrue(h.modes.challenges().revoke(offlineId, "solo_offline"));
            assertEquals(0, h.modes.challenges().view(offlineId, "solo_offline").completions());

            // Action word: complete_challenge
            var act = h.actions.registry().compile("complete_challenge: solo_offline");
            assertEquals(ActionResult.CONTINUE, act.execute(EvalContext.of(h.plugin, player.proxy)));
            assertEquals(1, h.modes.challenges().view(playerId, "solo_offline").completions());
        }
    }
}
