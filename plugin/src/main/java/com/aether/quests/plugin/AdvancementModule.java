package com.aether.quests.plugin;

import com.aether.action.ActionKeys;
import com.aether.action.ActionResult;
import com.aether.action.ActionType;
import com.aether.action.meta.ParamSpec;
import com.aether.advancement.AdvancementEngine;
import com.aether.advancement.AdvancementService;
import com.aether.advancement.AdvancementUiOpener;
import com.aether.advancement.config.DeclarativeAdvancementLoader;
import com.aether.config.core.ConfigManager;
import com.aether.config.paper.MessageBundle;
import com.aether.database.AetherDatabase;
import com.aether.database.DatabaseConfig;
import com.aether.extension.ResourceScope;
import com.aether.hook.placeholder.AetherPlaceholders;
import com.aether.kernel.ReloadCoordinator;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.ProgressUiOpener;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.ValidationReport;
import com.aether.quests.engine.ProgressFeedbackHud;
import com.aether.quests.engine.ProgressModes;
import com.aether.quests.plugin.ui.AchievementUiHost;
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar;
import com.aether.runtime.hub.AetherServiceHub;
import com.aether.runtime.studio.StudioDevBridgeRegistry;
import com.aether.text.TagArgs;
import com.aether.trigger.TriggerService;
import com.aether.trigger.meta.StudioManifestExporter;
import net.kyori.adventure.text.Component;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

final class AdvancementModule {
    private static final List<String> DEFAULT_RESOURCES = List.of(
            "achievements/tabs/server_journey.yml",
            "challenges/tiers/starter.yml",
            "challenges/items/wheat_bundle.yml",
            "quests/categories/daily.yml",
            "quests/definitions/angler.yml",
            "quests/definitions/gatherer.yml",
            "quests/pools/daily.yml",
            "menus/overview.yml",
            "menus/achievements.yml",
            "menus/challenges.yml",
            "menus/quests.yml",
            "menus/daily.yml",
            "menus/claim_box.yml",
            "menus/leaderboard.yml",
            "dialogs/node_detail.yml",
            "dialogs/challenge_submit.yml",
            "dialogs/quest_detail.yml",
            "dialogs/confirm_cancel.yml"
    );

    private AdvancementModule() {}

    static void install(
            JavaPlugin host,
            ResourceScope scope,
            ReloadCoordinator reloadCoordinator,
            AetherServiceHub hub,
            ConfigManager config,
            MessageBundle messages
    ) throws Exception {
        Path root = host.getDataPath();
        for (String file : DEFAULT_RESOURCES) {
            if (Files.notExists(root.resolve(file))) {
                host.saveResource(file, false);
            }
        }

        AetherDatabase db = hub.track(host, database(host));
        TriggerService triggers = TriggerService.sharedOrLocal(host);
        var state = triggers.installState(host, db);
        SavedItems savedItems = hub.track(host, new SavedItems(root));
        var actions = triggers.actions().registry();
        var probeDefs = new ProgressDefinitions(actions, new com.aether.objective.ObjectiveParser(actions, triggers.bus()));
        var initialConfigResult = probeDefs.readConfig(root.resolve("config.yml"));
        if (initialConfigResult.hasErrors()) {
            host.getSLF4JLogger().warn("Errors in config.yml (falling back to defaults where needed):\n{}",
                    new ValidationReport(initialConfigResult.errors(), List.of()).formatSummary());
        }
        ProgressDefinitions.PluginConfig initialConfig = initialConfigResult.config();
        var advLoader = new DeclarativeAdvancementLoader(actions, triggers.bus(), initialConfig.ignoredGameModes());
        var progressDefs = new ProgressDefinitions(actions,
                new com.aether.objective.ObjectiveParser(actions, triggers.bus(), initialConfig.ignoredGameModes()));

        AdvancementEngine engine = hub.track(host, new AdvancementEngine(host, db, messages));
        hub.bindEngine(host, AdvancementService.class, engine);

        ProgressModes modes = hub.track(host, new ProgressModes(host, triggers, db, engine, initialConfig.modesConfig()));
        modes.hud().setRenderer(hudRenderer(messages));
        hub.bindEngine(host, ChallengeService.class, modes.challenges());
        hub.bindEngine(host, QuestService.class, modes.quests());

        AchievementUiHost ui = hub.track(host, new AchievementUiHost(host, engine, modes, config, root));
        hub.bindEngine(host, AdvancementUiOpener.class, ui);
        hub.bindEngine(host, ProgressUiOpener.class, ui);

        hub.track(host, actions.register(ActionType.feedback(ActionKeys.of(host, "open_dialog"), payload ->
                ctx -> ctx.player() != null && ui.openDialog(ctx.player(), ctx.expand(payload), ctx.variables())
                        ? ActionResult.CONTINUE : ActionResult.fail("DIALOG_MISSING", null),
                ParamSpec.ref("dialog", true, "dialog"))));

        ProgressReloader reloader = new ProgressReloader(
                host,
                root,
                config,
                messages,
                savedItems,
                advLoader,
                progressDefs,
                engine,
                modes.challenges(),
                modes.quests(),
                modes,
                new ProgressReloader.UiBridge() {
                    @Override public ValidationReport validate(Path rootDir, MessageBundle candidateMessages) {
                        return ui.validateUi(rootDir, candidateMessages);
                    }
                    @Override public void reload() {
                        ui.reload();
                    }
                },
                host::reloadConfig,
                initialConfig
        );

        scope.track(reloader.attachCoordinator(reloadCoordinator, "advancement"));

        ValidationReport startupReport = reloader.reload(ReloadScope.ALL);
        if (!startupReport.ok()) {
            host.getSLF4JLogger().warn("Progress definitions failed initial validation; will retry after ServerLoadEvent:\n{}",
                    startupReport.formatSummary());
            Listener retryListener = new Listener() {
                @EventHandler
                public void afterStartup(ServerLoadEvent event) {
                    HandlerList.unregisterAll(this);
                    ValidationReport retry = reloader.reload(ReloadScope.ALL);
                    if (!retry.ok()) {
                        host.getSLF4JLogger().warn("Progress definitions remain invalid after startup:\n{}",
                                retry.formatSummary());
                    } else if (retry.hasWarnings()) {
                        host.getSLF4JLogger().warn("Progress definitions loaded with warnings:\n{}",
                                retry.formatSummary());
                    }
                }
            };
            host.getServer().getPluginManager().registerEvents(retryListener, host);
            scope.track(() -> HandlerList.unregisterAll(retryListener));
        } else if (startupReport.hasWarnings()) {
            host.getSLF4JLogger().warn("Progress definitions loaded with warnings:\n{}", startupReport.formatSummary());
        }

        var expansion = AetherPlaceholders.register(host, "aetherquests", true);
        hub.track(host, ProgressPlaceholders.bind(host, expansion, state, triggers.scopes(), engine, modes));

        new AdvancementCommandRegistrar(host, engine, ui, root, savedItems, modes, reloader).register();

        scope.track(StudioDevBridgeRegistry.sharedOrLocal(host).register(host,
                StudioDevBridgeRegistry.PluginEndpoint.builder(host.getName())
                        .reloadHandler(scopeArg -> {
                            ReloadScope parsedScope = (scopeArg == null || scopeArg.isBlank())
                                    ? ReloadScope.ALL : ReloadScope.parse(scopeArg);
                            ValidationReport report = reloader.reload(parsedScope);
                            return report.ok()
                                    ? StudioDevBridgeRegistry.ReloadOutcome.success("Reloaded " + parsedScope.name().toLowerCase(Locale.ROOT)
                                    + " (warnings=" + report.warnings().size() + ")")
                                    : StudioDevBridgeRegistry.ReloadOutcome.failure(report.formatSummary());
                        })
                        .dialogPreviewer(ui::previewDialogYaml)
                        .menuPreviewer(ui::previewMenuYaml)
                        .dialogIds(ui::dialogIds)
                        .menuIds(ui::menuIds)
                        .build()));

        Listener manifestListener = new Listener() {
            @EventHandler
            public void onServerLoaded(ServerLoadEvent event) {
                HandlerList.unregisterAll(this);
                new com.aether.runtime.scheduler.AetherScheduler(host).runAsync(() -> {
                    try {
                        StudioManifestExporter.export(host, root, triggers, b -> {
                            savedItems.snapshot().forEach(b::addSavedItem);
                            b.addDialogIds(ui.dialogIds());
                            b.addMenuIds(ui.menuIds());
                            b.addDialogActions(ui.dialogActionIds());
                            b.putExtra("scopes", List.of("PLAYER", "ISLAND", "TEAM", "SERVER"));
                        });
                    } catch (Exception error) {
                        host.getSLF4JLogger().warn("Failed to export .aether-studio/manifest.json", error);
                    }
                });
            }
        };
        host.getServer().getPluginManager().registerEvents(manifestListener, host);
        scope.track(() -> HandlerList.unregisterAll(manifestListener));
    }

    private static ProgressFeedbackHud.HudRenderer hudRenderer(MessageBundle messages) {
        return (player, entry) -> {
            Locale locale = messages.resolveLocale(player);
            Component typeLabel = messages.render(locale, "hud.type." + entry.type());
            Component titleComponent = messages.deserialize(entry.title(), messages.asLangTagResolver(locale));
            String key = entry.completed() ? "hud.completed" : "hud.progress";
            return messages.render(locale, key, TagArgs.of(
                    "type", typeLabel,
                    "title", titleComponent,
                    "cur", formatNumber(entry.current()),
                    "target", formatNumber(entry.target()),
                    "pct", entry.percent(),
                    "bar", entry.bar()
            ));
        };
    }

    private static String formatNumber(double value) {
        return value == (long) value ? Long.toString((long) value) : Double.toString(value);
    }

    private static AetherDatabase database(JavaPlugin host) {
        var settings = host.getConfig();
        var config = new DatabaseConfig(
                settings.getString("database.type", "sqlite"),
                settings.getString("database.file", "quests.db"),
                settings.getString("database.host", "localhost"),
                settings.getInt("database.port", 3306),
                settings.getString("database.database", "aetherquests"),
                settings.getString("database.username", ""),
                settings.getString("database.password", ""),
                settings.getString("database.table-prefix", ""),
                settings.getBoolean("database.use-ssl", false),
                settings.getBoolean("database.allow-public-key-retrieval", false),
                settings.getInt("database.max-pool-size", 4),
                100L
        );
        var database = new AetherDatabase(host.getDataPath(), config, "AetherQuests");
        try {
            database.initialize();
            return database;
        } catch (SQLException | RuntimeException error) {
            database.close();
            throw new IllegalStateException("Cannot initialize AetherQuests database", error);
        }
    }
}
