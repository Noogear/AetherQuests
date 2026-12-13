package com.aether.quests.engine;

import com.aether.advancement.delivery.RewardDisplay;
import com.aether.database.AetherDatabase;
import com.aether.database.DatabaseConfig;
import com.aether.quests.api.QuestService;
import com.aether.quests.engine.ProgressStorage.ActiveQuestState;
import com.aether.quests.engine.ProgressStorage.ChallengeState;
import com.aether.quests.engine.ProgressStorage.Owner;
import com.aether.quests.engine.ProgressStorage.Period;
import com.aether.quests.engine.ProgressStorage.PoolAssignmentState;
import com.aether.quests.engine.ProgressStorage.QuestHistoryState;
import com.aether.trigger.scope.ScopeRegistry;
import com.aether.trigger.scope.ScopeType;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProgressStorageTest {

    @Test
    void coldResetOnlyInvalidatesTheSelectedDomain(@TempDir Path root) throws Exception {
        var id = UUID.randomUUID();
        var owner = new Owner(ScopeType.PLAYER, id);
        try (var db = AetherDatabase.builder(root, DatabaseConfig.sqlite("reset.db", "")).build()) {
            db.initialize();
            try (var storage = new ProgressStorage(db, ZoneOffset.UTC, TestKit.STUB_CODEC)) {
                storage.putChallenge(owner, "keep", new ChallengeState(3, 10, 0, List.of(), 1));
            }
            try (var storage = new ProgressStorage(db, ZoneOffset.UTC, TestKit.STUB_CODEC)) {
                storage.resetQuestScopeAsync(ScopeType.PLAYER, id, null).join();
                var loads = new ArrayList<java.util.concurrent.CompletableFuture<Void>>();
                for (int i = 0; i < 100; i++) {
                    loads.add(storage.loadOwnerAsync(owner));
                    loads.add(storage.loadPlayerClaimsAsync(id));
                }
                java.util.concurrent.CompletableFuture.allOf(loads.toArray(java.util.concurrent.CompletableFuture[]::new)).join();
                assertTrue(storage.isOwnerLoaded(owner));
                assertEquals(3, storage.getChallenge(owner, "keep").completionCount());
            }
        }
    }


    @Test
    void dedicatedTablesAndTypedScopeKeyRoundTripAcrossRestart(@TempDir Path root) throws Exception {
        UUID playerUuid = UUID.randomUUID();
        UUID islandUuid = UUID.randomUUID();
        Owner playerOwner = new Owner(ScopeType.PLAYER, playerUuid);
        Owner islandOwner = new Owner(ScopeType.ISLAND, islandUuid);
        Owner teamOwner = new Owner(ScopeType.TEAM, "guild_alpha");
        Owner serverOwner = new Owner(ScopeType.SERVER, ScopeRegistry.SERVER_SCOPE_KEY);

        assertInstanceOf(UUID.class, playerOwner.scopeKey());
        assertInstanceOf(UUID.class, islandOwner.scopeKey());
        assertEquals("guild_alpha", teamOwner.scopeKey());
        assertEquals("global", serverOwner.scopeKey());

        try (var db = AetherDatabase.builder(root, DatabaseConfig.sqlite("storage.db", "")).build()) {
            db.initialize();
            try (var storage = new ProgressStorage(db, ZoneOffset.UTC, TestKit.STUB_CODEC)) {
                storage.putChallenge(islandOwner, "sky:wheat", new ChallengeState(3, 1000L, 5000L, List.of(12.0, 2.0), 4L));
                assertTrue(storage.claimTier(islandOwner, "sky:novice", 2000L, playerUuid));
                assertFalse(storage.claimTier(islandOwner, "sky:novice", 2001L, playerUuid));

                storage.putActiveQuest(playerOwner, "q:angler", new ActiveQuestState("daily:1:0", 1, List.of(4.0), 100L, 9000L, 2L));
                storage.putQuestHistory(playerOwner, "q:angler", new QuestHistoryState(2, 500L, 600L, QuestService.Status.COMPLETED));
                storage.putPoolAssignment(teamOwner, "weekly_pool", "1700000", new PoolAssignmentState(List.of("q1", "q2"), 300L, 5));
                storage.flush();

                // Verify exact §4.4 tables exist and have persisted rows
                for (String table : List.of("chl_progress", "chl_tier_claims", "qst_active",
                        "qst_history", "qst_pool_assignment")) {
                    int count = db.read(s -> s.sql("SELECT COUNT(*) FROM {{" + table + "}}")
                            .first(r -> r.getInt(1)).orElseThrow());
                    assertEquals(1, count, "Expected 1 row in " + table);
                }
            }

            // Reopen fresh ProgressStorage and verify async load restores exact typed scope keys & state
            try (var storage = new ProgressStorage(db, ZoneOffset.UTC, TestKit.STUB_CODEC)) {
                storage.loadOwnerAsync(islandOwner).join();
                storage.loadOwnerAsync(playerOwner).join();
                storage.loadOwnerAsync(teamOwner).join();

                ChallengeState chl = storage.getChallenge(islandOwner, "sky:wheat");
                assertEquals(3, chl.completionCount());
                assertEquals(1000L, chl.lastCompletedAt());
                assertEquals(5000L, chl.cooldownUntil());
                assertEquals(List.of(12.0, 2.0), chl.criteria());
                assertEquals(4L, chl.version());
                assertTrue(storage.isTierClaimed(islandOwner, "sky:novice"));

                ActiveQuestState active = storage.getActiveQuest(playerOwner, "q:angler");
                assertNotNull(active);
                assertEquals("daily:1:0", active.poolInstanceId());
                assertEquals(1, active.stageIndex());
                assertEquals(List.of(4.0), active.criteria());

                QuestHistoryState hist = storage.getQuestHistory(playerOwner, "q:angler");
                assertEquals(2, hist.completionCount());
                assertEquals(QuestService.Status.COMPLETED, hist.lastStatus());

                PoolAssignmentState pool = storage.getPoolAssignment(teamOwner, "weekly_pool", "1700000");
                assertNotNull(pool);
                assertEquals(List.of("q1", "q2"), pool.questIds());
                assertEquals(5, pool.generation());
            }
        }
    }

    @Test
    void claimBoxSupportsPast128EntriesSafeEmptyDecodeAndRollbackOnInventoryFailure(@TempDir Path root) throws Exception {
        // Safe empty/blank decodeItems
        assertEquals(List.of(), ProgressStorage.decodeItems("[]", TestKit.STUB_CODEC));
        assertEquals(List.of(), ProgressStorage.decodeItems("", TestKit.STUB_CODEC));
        assertEquals(List.of(), ProgressStorage.decodeItems(null, TestKit.STUB_CODEC));
        assertEquals(List.of(), ProgressStorage.decodeItems("   ", TestKit.STUB_CODEC));

        UUID playerId = UUID.randomUUID();
        var mockPlayer = new TestKit.MockPlayer(playerId, "Claimer", 36);

        try (var db = AetherDatabase.builder(root, DatabaseConfig.sqlite("claims.db", "")).build()) {
            db.initialize();
            var entryIds = new ArrayList<String>();
            try (var storage = new ProgressStorage(db, ZoneOffset.UTC, TestKit.STUB_CODEC)) {
                // Enqueue 140 distinct entries (strictly > old 128 LIMIT cap!)
                for (int i = 0; i < 140; i++) {
                    var entry = storage.enqueueClaim(
                            ScopeType.PLAYER, playerId, playerId,
                            "challenge", "chl_" + i, "Reward #" + i,
                            List.of(new RewardDisplay("item", "minecraft:emerald", "Emerald x1")),
                            List.of(new TestKit.StubItemStack(Material.EMERALD, 1))
                    );
                    entryIds.add(entry.entryId());
                }
                storage.flush();
            }

            try (var storage = new ProgressStorage(db, ZoneOffset.UTC, TestKit.STUB_CODEC)) {
                storage.loadPlayerClaimsAsync(playerId).join();
                assertEquals(140, storage.pendingClaimCount(playerId));
                assertEquals(10, storage.pendingClaimsPage(playerId, 13, 10).size());

                // Direct O(1) claim on entry #135 (well past row 128!)
                String entry135 = entryIds.get(135);
                assertNotNull(storage.findPendingClaim(playerId, entry135));
                assertEquals("Reward #135", storage.findPendingClaim(playerId, entry135).title());

                // Simulate inventory add failure -> MUST roll back inventory AND keep entry unclaimed!
                mockPlayer.inventory.slots[0] = new TestKit.StubItemStack(Material.DIAMOND, 3);
                mockPlayer.inventory.failAdd.set(true);
                var failedRes = storage.claimEntry(mockPlayer.proxy, entry135);
                assertFalse(failedRes.success());
                assertEquals("INVENTORY_FULL", failedRes.reason());
                assertEquals(3, mockPlayer.inventory.count(Material.DIAMOND));
                assertEquals(0, mockPlayer.inventory.count(Material.EMERALD));
                assertEquals(140, storage.pendingClaimCount(playerId));

                // Now succeed claiming entry #135
                mockPlayer.inventory.failAdd.set(false);
                var okRes = storage.claimEntry(mockPlayer.proxy, entry135);
                assertTrue(okRes.success());
                assertEquals(1, okRes.claimed());
                assertEquals(1, mockPlayer.inventory.count(Material.EMERALD));
                assertEquals(139, storage.pendingClaimCount(playerId));
                assertNull(storage.findPendingClaim(playerId, entry135));

                // Double-claim same entry must fail cleanly
                assertFalse(storage.claimEntry(mockPlayer.proxy, entry135).success());

                // Claim all remaining 139 emeralds (stacks into 3 inventory slots!)
                var allRes = storage.claimAll(mockPlayer.proxy);
                assertTrue(allRes.success());
                assertEquals(139, allRes.claimed());
                assertEquals(0, allRes.overflow());
                assertEquals(140, mockPlayer.inventory.count(Material.EMERALD));
                assertEquals(0, storage.pendingClaimCount(playerId));

                storage.flush();
                int unclaimedInDb = db.read(s -> s.sql("SELECT COUNT(*) FROM {{prg_claim_box}} WHERE claimed_at=0")
                        .first(r -> r.getInt(1)).orElseThrow());
                assertEquals(0, unclaimedInDb);
            }
        }
    }

    @Test
    void periodPointsWeightedRankingAndAsyncScopeDelete(@TempDir Path root) throws Exception {
        long now = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();
        UUID island1 = UUID.randomUUID();
        UUID island2 = UUID.randomUUID();

        try (var db = AetherDatabase.builder(root, DatabaseConfig.sqlite("points.db", "")).build()) {
            db.initialize();
            try (var storage = new ProgressStorage(db, ZoneOffset.UTC, TestKit.STUB_CODEC)) {
                storage.addPeriodPoints(new Owner(ScopeType.PLAYER, p1), "Alice", 50, now);
                storage.addPeriodPoints(new Owner(ScopeType.PLAYER, p2), "Bob", 120, now);
                storage.addPeriodPoints(new Owner(ScopeType.ISLAND, island1), "SkyHaven", 300, now);
                storage.addPeriodPoints(new Owner(ScopeType.ISLAND, island2), "CloudNine", 150, now);
                storage.refreshLeaderboardsAsync(now).join();

                // Verify ALL, WEEK, MONTH for PLAYER & ISLAND
                for (Period period : Period.values()) {
                    var playerTop = storage.top(period, ScopeType.PLAYER, 10, now);
                    assertEquals(2, playerTop.size());
                    assertEquals("Bob", playerTop.get(0).displayName());
                    assertEquals(120L, playerTop.get(0).points());
                    assertEquals("Alice", playerTop.get(1).displayName());
                    assertEquals(50L, playerTop.get(1).points());
                    assertEquals(1, storage.rank(period, ScopeType.PLAYER, p2, now));
                    assertEquals(2, storage.rank(period, ScopeType.PLAYER, p1, now));

                    var islandTop = storage.top(period, ScopeType.ISLAND, 10, now);
                    assertEquals(2, islandTop.size());
                    assertEquals("SkyHaven", islandTop.get(0).displayName());
                    assertEquals(300L, islandTop.get(0).points());
                    assertEquals(1, storage.rank(period, ScopeType.ISLAND, island1, now));
                    assertEquals(2, storage.rank(period, ScopeType.ISLAND, island2, now));
                }

                // Put challenge & quest state on island1 then deleteScopeAsync -> cleans memory & DB!
                var islOwner = new Owner(ScopeType.ISLAND, island1);
                storage.putChallenge(islOwner, "c1", new ChallengeState(1, now, 0, List.of(), 1));
                storage.putActiveQuest(islOwner, "q1", new ActiveQuestState("", 0, List.of(), now, 0, 1));
                storage.flush();

                storage.deleteScopeAsync(ScopeType.ISLAND, island1).join();
                assertEquals(0, storage.getChallenge(islOwner, "c1").completionCount());
                assertNull(storage.getActiveQuest(islOwner, "q1"));
                storage.refreshLeaderboardsAsync(now).join();
                assertEquals(1, storage.top(Period.ALL, ScopeType.ISLAND, 10, now).size());
                assertEquals("CloudNine", storage.top(Period.ALL, ScopeType.ISLAND, 10, now).getFirst().displayName());
            }
        }
    }
}
