package com.aether.quests.plugin;

import com.aether.action.Action;
import com.aether.advancement.AdvancementService;
import com.aether.advancement.config.AdvancementPack;
import com.aether.advancement.config.AdvancementValidator;
import com.aether.advancement.config.DeclarativeAdvancementLoader;
import com.aether.objective.ValidationDiagnostic;
import com.aether.config.core.ConfigManager;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.item.ItemComponents;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.ValidationReport;
import com.aether.quests.plugin.ui.AchievementUiHost;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.helpers.NOPLogger;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AtomicReloadTest {
    private static final class StubItemStack extends ItemStack {
        private final Material type;
        private int amount;

        StubItemStack(Material type, int amount) {
            this.type = type;
            this.amount = amount;
        }

        @Override public Material getType() { return type; }
        @Override public int getAmount() { return amount; }
        @Override public void setAmount(int amount) { this.amount = amount; }
        @Override public boolean isEmpty() { return ItemComponents.isAir(type) || amount <= 0; }
        @Override public boolean hasItemMeta() { return false; }
        @Override public @Nullable ItemMeta getItemMeta() { return null; }
        @Override public ItemStack clone() { return new StubItemStack(type, amount); }
        @Override public ItemStack asQuantity(int qty) { return new StubItemStack(type, qty); }
        @Override public boolean isSimilar(@Nullable ItemStack other) { return other != null && other.getType() == type; }
    }

    private static final SavedItems.ItemSerializer STUB_SERIALIZER = new SavedItems.ItemSerializer() {
        @Override public byte[] serialize(ItemStack stack) {
            return (stack.getType().name() + ":" + stack.getAmount()).getBytes(StandardCharsets.UTF_8);
        }
        @Override public ItemStack deserialize(byte[] bytes) {
            String[] p = new String(bytes, StandardCharsets.UTF_8).split(":");
            return new StubItemStack(Material.valueOf(p[0]), Integer.parseInt(p[1]));
        }
    };

    private static void copyDefaults(Path targetRoot) throws IOException {
        Path src = Path.of("src/main/resources");
        try (var stream = Files.walk(src)) {
            for (Path file : stream.filter(Files::isRegularFile).toList()) {
                Path rel = src.relativize(file);
                if (rel.toString().equals("paper-plugin.yml")) continue;
                Path dest = targetRoot.resolve(rel);
                Files.createDirectories(dest.getParent());
                Files.copy(file, dest);
            }
        }
    }

    @Test
    void failedReloadPreservesPreviousLiveSnapshotUntouchedAndCollectsAllErrors(@TempDir Path root) throws Exception {
        copyDefaults(root);

        var configManager = ConfigManager.builder().format(YamlFormat.create()).build();
        var liveMessages = MessageBundle.builder(configManager, root.resolve("lang"))
                .defaultLocale(Locale.SIMPLIFIED_CHINESE)
                .load();

        var actions = com.aether.action.ActionRegistry.createDefault();
        actions.register(com.aether.action.ConditionType.of(com.aether.action.ActionKeys.of("test", "gamemode"), "player", (_, _) -> true));
        actions.register(com.aether.action.ActionType.reward(com.aether.action.ActionKeys.of("test", "give_item"), _ -> _ -> com.aether.action.ActionResult.CONTINUE));

        var advLoader = new DeclarativeAdvancementLoader(actions);
        var progressDefs = new ProgressDefinitions(actions, new com.aether.objective.ObjectiveParser(actions));

        var host = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "AetherQuests";
                    case "getSLF4JLogger" -> NOPLogger.NOP_LOGGER;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });

        var liveAdvCatalog = new AtomicReference<>(AdvancementValidator.validate(List.of(), _ -> true));
        var liveAdvSettings = new AtomicReference<>(DeclarativeAdvancementLoader.Settings.DEFAULT);
        var liveChallengePack = new AtomicReference<>(new ChallengeService.Pack(List.of(), List.of()));
        var liveQuestPack = new AtomicReference<>(new QuestService.Pack(List.of(), List.of(), List.of()));
        var uiReloads = new AtomicInteger();

        var advService = (AdvancementService) Proxy.newProxyInstance(
                AdvancementService.class.getClassLoader(), new Class<?>[]{AdvancementService.class},
                (_, method, args) -> switch (method.getName()) {
                    case "catalog" -> liveAdvCatalog.get();
                    case "settings" -> liveAdvSettings.get();
                    case "validatePacks" -> {
                        @SuppressWarnings("unchecked")
                        Map<Object, AdvancementPack> map = (Map<Object, AdvancementPack>) args[0];
                        yield AdvancementValidator.validateDetailed(map.values(), _ -> true);
                    }
                    case "registerPack" -> {
                        AdvancementPack pack = (AdvancementPack) args[1];
                        DeclarativeAdvancementLoader.Settings settings = (DeclarativeAdvancementLoader.Settings) args[2];
                        var assets = new ArrayList<AdvancementPack>();
                        assets.add(pack);
                        if (!settings.milestones().isEmpty()) {
                            assets.add(new AdvancementPack(List.of(), List.of(), settings.milestones()));
                        }
                        liveAdvCatalog.set(AdvancementValidator.validate(assets, _ -> true));
                        liveAdvSettings.set(settings);
                        yield (AutoCloseable) () -> {};
                    }
                    default -> null;
                });

        var chlService = (ChallengeService) Proxy.newProxyInstance(
                ChallengeService.class.getClassLoader(), new Class<?>[]{ChallengeService.class},
                (_, method, args) -> switch (method.getName()) {
                    case "tiers" -> liveChallengePack.get().tiers();
                    case "definitions" -> liveChallengePack.get().challenges();
                    case "validatePack" -> {
                        ChallengeService.Pack pack = (ChallengeService.Pack) args[0];
                        var errs = new ArrayList<ValidationDiagnostic>();
                        Set<String> tierIds = new HashSet<>();
                        pack.tiers().forEach(t -> tierIds.add(t.id()));
                        for (var c : pack.challenges()) {
                            if (!c.tierId().isEmpty() && !tierIds.contains(c.tierId())) {
                                errs.add(ValidationDiagnostic.error("challenges", "challenge:" + c.id(),
                                        "Unknown tier: " + c.tierId()));
                            }
                        }
                        yield new ValidationReport(errs, List.of());
                    }
                    case "registerPack" -> {
                        liveChallengePack.set((ChallengeService.Pack) args[2]);
                        yield (AutoCloseable) () -> {};
                    }
                    default -> null;
                });

        var qstService = (QuestService) Proxy.newProxyInstance(
                QuestService.class.getClassLoader(), new Class<?>[]{QuestService.class},
                (_, method, args) -> switch (method.getName()) {
                    case "categories" -> liveQuestPack.get().categories();
                    case "definitions" -> liveQuestPack.get().quests();
                    case "pools" -> liveQuestPack.get().pools();
                    case "validatePack" -> {
                        QuestService.Pack pack = (QuestService.Pack) args[0];
                        var errs = new ArrayList<ValidationDiagnostic>();
                        Set<String> catIds = new HashSet<>();
                        Set<String> qIds = new HashSet<>();
                        pack.categories().forEach(c -> catIds.add(c.id()));
                        pack.quests().forEach(q -> qIds.add(q.id()));
                        for (var q : pack.quests()) {
                            if (!q.category().isEmpty() && !catIds.contains(q.category())) {
                                errs.add(ValidationDiagnostic.error("quests", "quest:" + q.id(),
                                        "Unknown category: " + q.category()));
                            }
                        }
                        for (var p : pack.pools()) {
                            for (var e : p.entries()) {
                                if (!qIds.contains(e.questId())) {
                                    errs.add(ValidationDiagnostic.error("quests", "pool:" + p.id(),
                                            "Unknown quest: " + e.questId()));
                                }
                            }
                        }
                        yield new ValidationReport(errs, List.of());
                    }
                    case "registerPack" -> {
                        liveQuestPack.set((QuestService.Pack) args[2]);
                        yield (AutoCloseable) () -> {};
                    }
                    default -> null;
                });

        try (var savedItems = new SavedItems(root, STUB_SERIALIZER)) {
            savedItems.save("initial_relic", new StubItemStack(Material.GOLD_INGOT, 1));

            var reloader = new ProgressReloader(
                    host, root, configManager, liveMessages, savedItems, advLoader, progressDefs,
                    advService, chlService, qstService, null,
                    new ProgressReloader.UiBridge() {
                        @Override public ValidationReport validate(Path rootDir, MessageBundle candidateMessages) {
                            return AchievementUiHost.validateUiStatic(rootDir, configManager, candidateMessages);
                        }
                        @Override public void reload() {
                            uiReloads.incrementAndGet();
                        }
                    },
                    null,
                    ProgressDefinitions.PluginConfig.DEFAULT
            );

            // 1. Initial valid reload commits everything
            ValidationReport initial = reloader.reload(ReloadScope.ALL);
            assertTrue(initial.ok(), () -> initial.formatSummary());
            assertEquals(1, uiReloads.get());
            assertEquals(1, liveChallengePack.get().challenges().size());
            assertEquals(2, liveQuestPack.get().quests().size());
            assertTrue(liveAdvCatalog.get().nodes().containsKey("aether:welcome"));
            var snapshotConfig = reloader.currentConfig();
            var snapshotAdv = liveAdvCatalog.get();
            var snapshotChl = liveChallengePack.get();
            var snapshotQst = liveQuestPack.get();

            // 2. Introduce MULTIPLE simultaneous errors + a valid change to another file
            Files.writeString(root.resolve("challenges/items/broken_chl.yml"), """
                    id: broken_chl
                    tier: missing_tier
                    objectives:
                      - { trigger: 'interactive:checkmark' }
                    """, StandardCharsets.UTF_8);
            Files.writeString(root.resolve("quests/definitions/broken_qst.yml"), """
                    id: broken_qst
                    category: missing_category
                    stages:
                      - objectives:
                          - { trigger: 'vanilla:block_break', target: 5 }
                    """, StandardCharsets.UTF_8);
            Files.writeString(root.resolve("saved_items.yml"), "bad id!!: not_base64\n", StandardCharsets.UTF_8);

            ValidationReport failed = reloader.reload(ReloadScope.ALL);
            assertFalse(failed.ok());
            assertTrue(failed.errors().size() >= 3, () -> "Expected >= 3 errors collected, got:\n" + failed.formatSummary());

            // Verify ZERO live mutation occurred!
            assertSame(snapshotConfig, reloader.currentConfig());
            assertSame(snapshotAdv, liveAdvCatalog.get());
            assertSame(snapshotChl, liveChallengePack.get());
            assertSame(snapshotQst, liveQuestPack.get());
            assertEquals(1, uiReloads.get(), "UI must NOT reload when validation fails");
            assertEquals(List.of("initial_relic"), savedItems.ids(), "SavedItems must NOT mutate when validation fails");

            // 3. Dry-run validateAll() leaves live state untouched even after fixing errors and adding new quest
            Files.delete(root.resolve("challenges/items/broken_chl.yml"));
            Files.delete(root.resolve("quests/definitions/broken_qst.yml"));
            Files.delete(root.resolve("saved_items.yml"));
            savedItems.save("initial_relic", new StubItemStack(Material.GOLD_INGOT, 1));
            Files.writeString(root.resolve("quests/definitions/miner.yml"), """
                    id: miner
                    category: daily
                    stages:
                      - objectives:
                          - { trigger: 'vanilla:block_break', blocks: [stone], target: 10 }
                    """, StandardCharsets.UTF_8);

            ValidationReport dryRun = reloader.validateAll();
            assertTrue(dryRun.ok(), () -> dryRun.formatSummary());
            assertEquals(2, liveQuestPack.get().quests().size(), "Dry-run validateAll() must not mutate live quests");
            assertEquals(1, uiReloads.get(), "Dry-run validateAll() must not reload UI");

            // 4. Real reload commits cleanly
            ValidationReport recovered = reloader.reload(ReloadScope.ALL);
            assertTrue(recovered.ok(), () -> recovered.formatSummary());
            assertEquals(3, liveQuestPack.get().quests().size());
            assertEquals(2, uiReloads.get());
        }
    }
}
