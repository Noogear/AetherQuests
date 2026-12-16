package com.aether.quests.plugin;

import com.aether.objective.ObjectiveGroup;

import com.aether.action.Action;
import com.aether.action.EvalContext;
import com.aether.action.ReactionPlan;
import com.aether.advancement.config.AdvancementValidator;
import com.aether.advancement.config.DeclarativeAdvancementLoader;
import com.aether.action.GroupDefinitions;
import com.aether.advancement.model.AdvancementNodeDef;
import com.aether.advancement.model.MemberLeavePolicy;
import com.aether.advancement.model.TeamDisbandPolicy;
import com.aether.objective.ValidationDiagnostic;
import com.aether.objective.ObjectiveValidator;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.QuestService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DeclarativeLoaderTest {
    private static com.aether.action.ActionRegistry testActionRegistry() {
        return testActionRegistry((_, _) -> true);
    }

    private static com.aether.action.ActionRegistry testActionRegistry(
            java.util.function.BiPredicate<com.aether.action.EvalContext, String> flagEval
    ) {
        var registry = com.aether.action.ActionRegistry.createDefault();
        registry.register(com.aether.action.ConditionType.of(com.aether.action.ActionKeys.of("test", "gamemode"), "player", (_, _) -> true));
        registry.register(com.aether.action.ConditionType.of(com.aether.action.ActionKeys.of("test", "flag"), "state", flagEval));
        registry.register(com.aether.action.ActionType.reward(com.aether.action.ActionKeys.of("test", "give_item"), _ -> _ -> com.aether.action.ActionResult.CONTINUE));
        return registry;
    }

    @Test
    void tiersAndAttachmentsRetainChainAndOwnership() throws Exception {
        var loader = new DeclarativeAdvancementLoader(com.aether.action.ActionRegistry.createDefault());
        var defaults = DeclarativeAdvancementLoader.Settings.DEFAULT;
        var core = loader.read(new StringReader("""
                tab: {id: 'aether:journey'}
                nodes:
                  mining:
                    title: 'Mining {tier_roman} ({target})'
                    objective: {trigger: 'vanilla:block_break', blocks: [stone]}
                    tiers:
                      - objective: {target: 5}
                      - objective: {target: 12}
                """), "aether", defaults);
        var attached = loader.read(new StringReader("""
                attach-to-tab: aether:journey
                nodes:
                  bonus:
                    parent: aether:mining_2
                    objective: {trigger: 'interactive:checkmark'}
                """), "AetherWeave", defaults);
        var catalog = AdvancementValidator.validate(List.of(core, attached), _ -> true);
        var second = catalog.nodes().get("aether:mining_2");
        assertEquals("Mining II (12)", second.title());
        assertEquals("aether:mining_1", second.primaryParent());
        assertEquals(12, second.objectives().getFirst().target());
        assertEquals("aetherweave", catalog.nodes().get("aetherweave:bonus").ownerPlugin());
        assertEquals("aether:journey", catalog.nodes().get("aetherweave:bonus").tabId());
        assertEquals(Map.of("tier", "2", "tier_roman", "II", "target", "12"), second.templateVars());
    }

    @Test
    void bundledDefaultPacksAndConfigLoadWithZeroErrors() throws Exception {
        Path root = Path.of("src/main/resources");
        var actions = testActionRegistry();
        var advLoader = new DeclarativeAdvancementLoader(actions);
        var progressDefs = new ProgressDefinitions(actions, new com.aether.objective.ObjectiveParser(actions));

        var cfgResult = progressDefs.readConfig(root.resolve("config.yml"));
        assertFalse(cfgResult.hasErrors(), () -> "Config errors: " + cfgResult.errors());
        var cfg = cfgResult.config();
        assertEquals(List.of("adv", "achievements", "challenges", "quests"), cfg.aliases());
        assertTrue(cfg.advancementsEnabled());
        assertTrue(cfg.challengesEnabled());
        assertTrue(cfg.questsEnabled());
        assertEquals(64, cfg.modesConfig().challengeMaxBatch());
        assertEquals(5, cfg.modesConfig().defaultQuestLimit());
        assertEquals(400L, cfg.modesConfig().hudThrottleMillis());
        assertFalse(cfg.groups().isEmpty());
        assertEquals(1, cfg.advancementSettings().milestones().size());

        var advResult = advLoader.directoryDetailed(
                root.resolve("achievements"), "aetherquests", cfg.advancementSettings(), cfg.groups());
        assertFalse(advResult.hasErrors(), () -> "Adv errors: " + advResult.errors());
        var advOutcome = AdvancementValidator.validateDetailed(List.of(advResult.pack()), _ -> true);
        assertTrue(advOutcome.isValid(), () -> "Adv validation errors: " + advOutcome.errors());

        var loaded = progressDefs.read(root, "aetherquests", cfg.groups(), cfg.modesConfig().zoneId());
        assertFalse(loaded.hasErrors(), () -> "Progress errors: " + loaded.errors());
        assertEquals(1, loaded.challenges().tiers().size());
        assertEquals(1, loaded.challenges().challenges().size());
        assertEquals(1, loaded.quests().categories().size());
        assertEquals(2, loaded.quests().quests().size());
        assertEquals(1, loaded.quests().pools().size());

        // Verify lang template substitution on server_journey
        var config = com.aether.config.core.ConfigManager.builder()
                .format(com.aether.config.yaml.YamlFormat.create()).build();
        var messages = com.aether.config.paper.MessageBundle.builder(config, root.resolve("lang")).load();
        var mining1 = advResult.pack().nodes().stream().filter(n -> n.id().equals("aether:mining_1")).findFirst().orElseThrow();
        var varResolver = com.aether.text.TagArgs.fromMap(mining1.templateVars());
        var rendered = messages.deserialize(mining1.description(),
                messages.asLangTagResolver(java.util.Locale.SIMPLIFIED_CHINESE, varResolver), varResolver);
        String plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(rendered);
        assertTrue(plain.contains("16"), plain);
        assertFalse(plain.contains("{target}"), plain);
    }

    @Test
    void loadsFullChallengeQuestFieldsGroupsTimeWindowsDisabledAndEmptyFirstRewards(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("challenges/tiers/sub"));
        Files.createDirectories(dir.resolve("challenges/items/sub"));
        Files.createDirectories(dir.resolve("quests/categories"));
        Files.createDirectories(dir.resolve("quests/definitions/sub"));
        Files.createDirectories(dir.resolve("quests/pools"));

        Files.writeString(dir.resolve("config.yml"), """
                condition-groups:
                  g_ok: 'flag: alpha'
                  g_no: 'flag: beta'
                reward-groups:
                  r_pack:
                    - 'give_item: diamond 1'
                """, StandardCharsets.UTF_8);

        // Tier with BOTH requirements AND unlock-requirements + locked-icon + disabled flag
        Files.writeString(dir.resolve("challenges/tiers/sub/tier_a.yml"), """
                id: tier_a
                scope: ISLAND
                order: 2
                waiver: 1
                enabled: false
                title: 'Tier A'
                description: 'Desc A'
                icon: GOLD_BLOCK
                locked-icon: BEDROCK
                requirements: 'group:g_ok'
                unlock-requirements: 'group:g_no'
                tier-rewards:
                  - 'reward-group: r_pack'
                """, StandardCharsets.UTF_8);

        // Challenge with explicit empty first-rewards (must NOT fall back to rewards!)
        Files.writeString(dir.resolve("challenges/items/sub/chl_empty_first.yml"), """
                id: chl_empty_first
                tier: tier_a
                scope: ISLAND
                enabled: false
                atomic-submit: true
                repeatable: true
                max-times: 10
                cooldown: 30m
                points: 25
                min-online-ratio: 0.5
                leave-policy: reset-if-incomplete
                disband-policy: keep
                title: 'Empty First'
                icon: EMERALD
                objectives:
                  - { trigger: 'interactive:checkmark', condition: 'group:g_ok' }
                rewards:
                  - 'reward-group: r_pack'
                first-rewards: []
                repeat-rewards:
                  - 'reward-group: r_pack'
                on-complete: ['tell: done']
                on-deny: ['tell: deny']
                on-cooldown: ['tell: cd']
                on-max-times: ['tell: max']
                """, StandardCharsets.UTF_8);

        // Challenge with absent first-rewards (MUST fall back to rewards!)
        Files.writeString(dir.resolve("challenges/items/chl_fallback_first.yml"), """
                id: chl_fallback_first
                tier: tier_a
                scope: ISLAND
                objectives:
                  - { trigger: 'interactive:checkmark' }
                rewards:
                  - 'reward-group: r_pack'
                """, StandardCharsets.UTF_8);

        // Category with permission-limits
        Files.writeString(dir.resolve("quests/categories/cat_main.yml"), """
                id: cat_main
                permission: aether.cat.main
                quest-limit: 2
                permission-limits:
                  vip.rank: 4
                  mvp.rank: 6
                requirements: 'group:g_ok'
                title: 'Main'
                icon: BOOK
                enabled: true
                """, StandardCharsets.UTF_8);

        // Quest with from/until time-window (date + time) and MIN stage
        Files.writeString(dir.resolve("quests/definitions/sub/q_from_until.yml"), """
                id: q_from_until
                category: cat_main
                scope: PLAYER
                enabled: false
                auto-start: true
                cancellable: false
                counts-towards-limit: false
                time-limit: 2h
                time-window:
                  from: '2026-01-01 08:30'
                  until: '2026-12-31'
                repeatable: true
                cooldown: 1d
                points: 50
                requirements: 'group:g_ok'
                stages:
                  - id: s1
                    objective-mode: MIN
                    min-objectives: 1
                    title: 'Stage 1'
                    description: 'Do one'
                    objectives:
                      - { trigger: 'vanilla:block_break', blocks: [stone], target: 10 }
                      - { trigger: 'vanilla:block_break', blocks: [dirt], target: 10 }
                    on-complete: ['reward-group: r_pack']
                start-actions: ['tell: started']
                cancel-actions: ['tell: cancelled']
                expiry-actions: ['tell: expired']
                rewards: ['reward-group: r_pack']
                on-deny: ['tell: denied']
                """, StandardCharsets.UTF_8);

        // Quest with legacy start/end ISO-8601 time-window
        Files.writeString(dir.resolve("quests/definitions/q_start_end.yml"), """
                id: q_start_end
                category: cat_main
                time-window:
                  start: '2026-02-01T00:00:00Z'
                  end: '2026-03-01T00:00:00Z'
                stages:
                  - objectives:
                      - { trigger: 'vanilla:block_break', target: 5 }
                """, StandardCharsets.UTF_8);

        // Pool
        Files.writeString(dir.resolve("quests/pools/weekly.yml"), """
                id: weekly
                scope: PLAYER
                schedule: weekly
                draw-count: 1
                no-repeat-last: false
                enabled: false
                entries:
                  - quest: q_from_until
                    weight: 2.5
                  - quest: q_start_end
                    weight: 1.0
                """, StandardCharsets.UTF_8);

        var actions = testActionRegistry((_, arg) -> "alpha".equals(arg.trim()));
        var advLoader = new DeclarativeAdvancementLoader(actions);
        var defs = new ProgressDefinitions(actions, new com.aether.objective.ObjectiveParser(actions));

        var cfg = defs.readConfig(dir.resolve("config.yml"));
        assertFalse(cfg.hasErrors(), () -> cfg.errors().toString());
        var loaded = defs.read(dir, "aetherquests", cfg.config().groups(), ZoneOffset.UTC);
        assertFalse(loaded.hasErrors(), () -> loaded.errors().toString());

        // Tier assertions
        assertEquals(1, loaded.challenges().tiers().size());
        ChallengeService.Tier tier = loaded.challenges().tiers().getFirst();
        assertEquals("tier_a", tier.id());
        assertFalse(tier.enabled(), "Disabled tier must be retained in Pack with enabled=false");
        assertEquals("BEDROCK", tier.lockedIcon());
        assertEquals("GOLD_BLOCK", tier.icon());
        assertFalse(tier.requirements().test(EvalContext.of(null, null)),
                "requirements AND unlock-requirements must both be satisfied");
        assertFalse(tier.tierRewards().isEmpty());

        // Challenge assertions
        assertEquals(2, loaded.challenges().challenges().size());
        var emptyFirst = loaded.challenges().challenges().stream()
                .filter(c -> c.id().equals("chl_empty_first")).findFirst().orElseThrow();
        assertFalse(emptyFirst.enabled(), "Disabled challenge must be retained in Pack");
        assertTrue(emptyFirst.atomicSubmit());
        assertEquals(25, emptyFirst.points());
        assertEquals(0.5, emptyFirst.minOnlineRatio());
        assertEquals(MemberLeavePolicy.RESET_IF_INCOMPLETE, emptyFirst.leavePolicy());
        assertEquals(TeamDisbandPolicy.KEEP, emptyFirst.disbandPolicy());
        assertSame(ReactionPlan.EMPTY, emptyFirst.firstRewards(),
                "Explicit empty first-rewards must NOT fall back to rewards");
        assertFalse(emptyFirst.repeatRewards().isEmpty());
        assertFalse(emptyFirst.onComplete().isEmpty());
        assertFalse(emptyFirst.onDeny().isEmpty());
        assertFalse(emptyFirst.onCooldown().isEmpty());
        assertFalse(emptyFirst.onMaxTimes().isEmpty());

        var fallbackFirst = loaded.challenges().challenges().stream()
                .filter(c -> c.id().equals("chl_fallback_first")).findFirst().orElseThrow();
        assertFalse(fallbackFirst.firstRewards().isEmpty(),
                "Absent first-rewards MUST fall back to rewards");

        // Category assertions
        assertEquals(1, loaded.quests().categories().size());
        QuestService.Category cat = loaded.quests().categories().getFirst();
        assertEquals("cat_main", cat.id());
        assertEquals("aether.cat.main", cat.permission());
        assertEquals(2, cat.questLimit());
        assertEquals(Map.of("vip.rank", 4, "mvp.rank", 6), cat.permissionLimits());

        // Quest assertions
        assertEquals(2, loaded.quests().quests().size());
        var q1 = loaded.quests().quests().stream().filter(q -> q.id().equals("q_from_until")).findFirst().orElseThrow();
        assertFalse(q1.enabled(), "Disabled quest must be retained in Pack");
        assertTrue(q1.autoStart());
        assertFalse(q1.cancellable());
        assertFalse(q1.countsTowardsLimit());
        assertEquals(50, q1.points());
        assertNotNull(q1.timeWindow());
        assertEquals(Instant.parse("2026-01-01T08:30:00Z"), q1.timeWindow().from());
        assertEquals(Instant.parse("2026-12-31T00:00:00Z"), q1.timeWindow().until());
        assertEquals(com.aether.objective.ObjectiveGroup.MIN, q1.stages().getFirst().mode());
        assertEquals(1, q1.stages().getFirst().minObjectives());

        var q2 = loaded.quests().quests().stream().filter(q -> q.id().equals("q_start_end")).findFirst().orElseThrow();
        assertNotNull(q2.timeWindow());
        assertEquals(Instant.parse("2026-02-01T00:00:00Z"), q2.timeWindow().from());
        assertEquals(Instant.parse("2026-03-01T00:00:00Z"), q2.timeWindow().until());

        // Pool assertions
        assertEquals(1, loaded.quests().pools().size());
        var pool = loaded.quests().pools().getFirst();
        assertFalse(pool.enabled(), "Disabled pool must be retained in Pack");
        assertEquals("weekly", pool.schedule());
        assertEquals(2, pool.entries().size());
    }

    @Test
    void collectsAllErrorsAcrossMultipleBrokenFiles(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("challenges/tiers"));
        Files.createDirectories(dir.resolve("challenges/items"));
        Files.createDirectories(dir.resolve("quests/definitions"));
        Files.createDirectories(dir.resolve("quests/pools"));

        Files.writeString(dir.resolve("challenges/tiers/bad_tier.yml"), "order: not_an_int\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("challenges/items/bad_chl.yml"), "id: c1\nobjectives: []\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("quests/definitions/bad_q1.yml"), """
                id: q1
                time-window: { from: '2026-05-01', until: '2026-04-01' }
                stages: [{ objectives: [{ trigger: 'vanilla:block_break' }] }]
                """, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("quests/pools/bad_pool.yml"), "id: p1\n", StandardCharsets.UTF_8);

        var actions = testActionRegistry();
        var defs = new ProgressDefinitions(actions, new com.aether.objective.ObjectiveParser(actions));
        var loaded = defs.read(dir, GroupDefinitions.EMPTY);

        assertTrue(loaded.hasErrors());
        assertEquals(4, loaded.errors().size(), () -> "Expected 4 collected errors, got: " + loaded.errors());
    }

    @Test
    void detectsCyclesAndUnknownTriggers() throws Exception {
        var loader = new DeclarativeAdvancementLoader(com.aether.action.ActionRegistry.createDefault());
        var pack = loader.read(new StringReader("""
                tab: {id: journey}
                nodes:
                  one: {parent: two, objective: {trigger: 'interactive:checkmark'}}
                  two: {parent: one, objective: {trigger: 'interactive:checkmark'}}
                """), "aether", DeclarativeAdvancementLoader.Settings.DEFAULT);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> AdvancementValidator.validate(List.of(pack), _ -> true)).getMessage().contains("Cyclic"));
        var missing = loader.read(new StringReader("""
                tab: {id: journey}
                nodes:
                  one: {objective: {trigger: 'missing:none'}}
                """), "aether", DeclarativeAdvancementLoader.Settings.DEFAULT);
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> AdvancementValidator.validate(List.of(missing), _ -> false)).getMessage().contains("Unknown trigger"));
    }

    @Test
    void loadsQuestAtomicSubmitInteractiveSpatialAndPapiAndRejectsInvalidParams(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("quests/definitions"));
        Files.createDirectories(dir.resolve("challenges/tiers"));
        Files.createDirectories(dir.resolve("challenges/items"));

        Files.writeString(dir.resolve("quests/definitions/q_unified.yml"), """
                id: q_unified
                atomic-submit: true
                stages:
                  - id: s_atomic
                    objectives:
                      - { trigger: 'interactive:submit_item', item: 'minecraft:emerald', target: 4 }
                      - { trigger: 'interactive:submit_currency', currency: 'coins', target: 100 }
                      - { trigger: 'interactive:nearby_scan', blocks: { diamond_block: 2 }, radius: 6 }
                  - id: s_override
                    atomic-submit: false
                    objectives:
                      - { trigger: 'spatial:reach_location', world: 'world', x: 10, y: 64, z: -5, radius: 4 }
                      - { trigger: 'spatial:enter_region', world: 'world', region: 'spawn_plaza' }
                      - { trigger: 'builtin:papi', placeholder: '%player_level%', operator: '>=', target: 5 }
                      - { trigger: 'interactive:checkmark' }
                """, StandardCharsets.UTF_8);

        Files.writeString(dir.resolve("quests/definitions/q_bad_spatial.yml"), """
                id: q_bad_spatial
                stages:
                  - id: s_bad
                    objectives:
                      - { trigger: 'spatial:reach_location', world: 'world', radius: 5 }
                """, StandardCharsets.UTF_8);

        Files.writeString(dir.resolve("challenges/tiers/t1.yml"), "id: t1\n", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("challenges/items/c_bad_interactive.yml"), """
                id: c_bad_interactive
                tier: t1
                objectives:
                  - { trigger: 'interactive:submit_item', target: 5 }
                """, StandardCharsets.UTF_8);

        var actions = testActionRegistry();
        var defs = new ProgressDefinitions(actions, new com.aether.objective.ObjectiveParser(actions));
        var loaded = defs.read(dir, "aetherquests", GroupDefinitions.EMPTY, ZoneOffset.UTC);
        // Invalid interactive:submit_item (missing item) is caught at YAML parse time
        assertEquals(1, loaded.errors().size(), () -> "Expected only c_bad_interactive error, got: " + loaded.errors());
        assertTrue(loaded.errors().getFirst().source().contains("c_bad_interactive"),
                () -> "Unexpected error source: " + loaded.errors().getFirst());

        var unified = loaded.quests().quests().stream().filter(q -> q.id().equals("q_unified")).findFirst().orElseThrow();
        assertTrue(unified.stages().get(0).atomicSubmit(), "Stage should inherit quest-level atomic-submit=true");
        assertFalse(unified.stages().get(1).atomicSubmit(), "Stage-level atomic-submit=false should override quest default");

        // Validating unified quest objectives via ObjectiveValidator succeeds cleanly
        var okErrors = new java.util.ArrayList<ValidationDiagnostic>();
        var scanners = new java.util.HashMap<com.aether.objective.ObjectiveSpec, com.aether.objective.NearbyBlockScanner>();
        for (var stage : unified.stages()) {
            for (var obj : stage.objectives()) {
                ObjectiveValidator.validate("q_unified", stage.id(), obj, _ -> true, okErrors, scanners);
            }
        }
        assertTrue(okErrors.isEmpty(), () -> "Unexpected errors: " + okErrors);
        assertEquals(1, scanners.size(), "NearbyBlockScanner must be compiled for interactive:nearby_scan");

        // Invalid spatial params rejected by unified ObjectiveValidator
        var badQuest = loaded.quests().quests().stream().filter(q -> q.id().equals("q_bad_spatial")).findFirst().orElseThrow();
        var spatialErrors = new java.util.ArrayList<ValidationDiagnostic>();
        ObjectiveValidator.validate("q_bad_spatial", "s_bad", badQuest.stages().getFirst().objectives().getFirst(),
                _ -> true, spatialErrors, null);
        assertFalse(spatialErrors.isEmpty(), "Missing x/y/z in spatial:reach_location must be rejected");

        // Invalid programmatic interactive:submit_item (missing item) also rejected by ObjectiveValidator
        var badItemObj = new com.aether.objective.ObjectiveSpec(
                com.aether.objective.InteractiveTriggerChannel.SUBMIT_ITEM,
                com.aether.action.ConditionExpr.ALWAYS_TRUE, 5,
                com.aether.objective.ObjectiveMode.INCREMENTAL, Map.of(),
                com.aether.trigger.filter.AntiAbusePolicy.DEFAULT);
        var itemErrors = new java.util.ArrayList<ValidationDiagnostic>();
        ObjectiveValidator.validate("c_bad_interactive", "objectives[0]", badItemObj, _ -> true, itemErrors, null);
        assertFalse(itemErrors.isEmpty(), "Missing item in interactive:submit_item must be rejected");
    }
}
