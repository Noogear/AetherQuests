package com.aether.quests.plugin;

import com.aether.advancement.AdvancementService;
import com.aether.advancement.config.AdvancementPack;
import com.aether.advancement.config.AdvancementValidator;
import com.aether.advancement.config.DeclarativeAdvancementLoader;
import com.aether.advancement.config.DeclarativeAdvancementLoader.Settings;
import com.aether.advancement.config.ValidationDiagnostic;
import com.aether.advancement.model.AdvancementNodeDef.ClaimMode;
import com.aether.config.core.ConfigManager;
import com.aether.config.diagnostic.DiagnosticSeverity;
import com.aether.config.paper.MessageBundle;
import com.aether.kernel.ReloadCoordinator;
import com.aether.kernel.ReloadPrepared;
import com.aether.kernel.ReloadReport;
import com.aether.kernel.Reloadable;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.ValidationReport;
import com.aether.quests.engine.ProgressModes;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Two-stage atomic reload and dry-run validation coordinator.
 *
 * <p>Stage 1 loads and validates all candidate artifacts in memory (config, lang, saved items,
 * achievements, challenges, quests, pools, menus, dialogs) without touching any live service.
 * Only if the merged {@link ValidationReport#ok()} is {@code true} does Stage 2 commit changes.</p>
 */
public final class ProgressReloader implements Reloadable {
    public interface UiBridge {
        ValidationReport validate(Path root, MessageBundle candidateMessages);
        void reload();
    }

    private static final class ReloadValidationException extends RuntimeException {
        private final ValidationReport report;

        ReloadValidationException(ValidationReport report) {
            super(report.formatSummary());
            this.report = report;
        }

        ValidationReport report() {
            return report;
        }
    }

    private record PreparedReload(ValidationReport report, Runnable commitAction, Runnable afterCommitAction) {
        void commit() { commitAction.run(); }
        void afterCommit() { afterCommitAction.run(); }
    }

    private final Plugin host;
    private final Path root;
    private final ConfigManager configManager;
    private final MessageBundle liveMessages;
    private final SavedItems savedItems;
    private final DeclarativeAdvancementLoader advLoader;
    private final ProgressDefinitions progressDefs;
    private final AdvancementService advancements;
    private final ChallengeService challenges;
    private final QuestService quests;
    private final @Nullable ProgressModes modes;
    private final @Nullable UiBridge ui;
    private final @Nullable Runnable onBukkitConfigReload;

    private volatile ProgressDefinitions.PluginConfig currentConfig;
    private volatile @Nullable ReloadCoordinator coordinator;
    private final ThreadLocal<ReloadScope> activeCoordinatorScope = new ThreadLocal<>();
    private final ThreadLocal<ValidationReport> lastPreparedReport = new ThreadLocal<>();

    public ProgressReloader(
            Plugin host,
            Path root,
            ConfigManager configManager,
            MessageBundle liveMessages,
            SavedItems savedItems,
            DeclarativeAdvancementLoader advLoader,
            ProgressDefinitions progressDefs,
            AdvancementService advancements,
            ChallengeService challenges,
            QuestService quests,
            @Nullable ProgressModes modes,
            @Nullable UiBridge ui,
            @Nullable Runnable onBukkitConfigReload,
            ProgressDefinitions.PluginConfig initialConfig
    ) {
        this.host = Objects.requireNonNull(host, "host");
        this.root = Objects.requireNonNull(root, "root");
        this.configManager = Objects.requireNonNull(configManager, "configManager");
        this.liveMessages = Objects.requireNonNull(liveMessages, "liveMessages");
        this.savedItems = Objects.requireNonNull(savedItems, "savedItems");
        this.advLoader = Objects.requireNonNull(advLoader, "advLoader");
        this.progressDefs = Objects.requireNonNull(progressDefs, "progressDefs");
        this.advancements = Objects.requireNonNull(advancements, "advancements");
        this.challenges = Objects.requireNonNull(challenges, "challenges");
        this.quests = Objects.requireNonNull(quests, "quests");
        this.modes = modes;
        this.ui = ui;
        this.onBukkitConfigReload = onBukkitConfigReload;
        this.currentConfig = initialConfig == null ? ProgressDefinitions.PluginConfig.DEFAULT : initialConfig;
    }

    public ProgressDefinitions.PluginConfig currentConfig() {
        return currentConfig;
    }

    /** Registers this reloader with the kernel {@link ReloadCoordinator} for unified two-phase hot reloads. */
    public AutoCloseable attachCoordinator(ReloadCoordinator coordinator, String moduleId) {
        Objects.requireNonNull(coordinator, "coordinator");
        Objects.requireNonNull(moduleId, "moduleId");
        this.coordinator = coordinator;
        AutoCloseable registration = coordinator.register(moduleId, this);
        return () -> {
            if (this.coordinator == coordinator) {
                this.coordinator = null;
            }
            registration.close();
        };
    }

    @Override
    public ReloadPrepared prepareReload() {
        ReloadScope scope = activeCoordinatorScope.get();
        if (scope == null) scope = ReloadScope.ALL;
        PreparedReload prepared = prepare(scope);
        lastPreparedReport.set(prepared.report());
        if (!prepared.report().ok()) {
            throw new ReloadValidationException(prepared.report());
        }
        return ReloadPrepared.of(prepared::commit, prepared::afterCommit);
    }

    /** Dry-run validation across all config, packs, items, lang, menus, and dialogs with zero live mutation. */
    public ValidationReport validateAll() {
        return prepare(ReloadScope.ALL).report();
    }

    /** Two-stage atomic reload for the given {@link ReloadScope}. */
    public synchronized ValidationReport reload(ReloadScope scope) {
        Objects.requireNonNull(scope, "scope");
        ReloadCoordinator coord = this.coordinator;
        if (coord == null) {
            PreparedReload prepared = prepare(scope);
            if (prepared.report().ok()) {
                prepared.commit();
                prepared.afterCommit();
            }
            return prepared.report();
        }
        activeCoordinatorScope.set(scope);
        lastPreparedReport.remove();
        try {
            ReloadReport outcome = coord.reloadSync();
            ValidationReport detailed = lastPreparedReport.get();
            if (detailed != null) {
                return detailed;
            }
            if (outcome instanceof ReloadReport.AlreadyRunning) {
                return new ValidationReport(
                        List.of(ValidationDiagnostic.error("reload", "", "Reload already in progress")),
                        List.of());
            }
            if (outcome instanceof ReloadReport.Failure failure) {
                if (failure.cause() instanceof ReloadValidationException rve) {
                    return rve.report();
                }
                return new ValidationReport(
                        List.of(ValidationDiagnostic.error(failure.failedModuleId(), "", failure.message())),
                        List.of());
            }
            return ValidationReport.EMPTY;
        } finally {
            activeCoordinatorScope.remove();
            lastPreparedReport.remove();
        }
    }

    private PreparedReload prepare(ReloadScope scope) {
        boolean doConfig = scope == ReloadScope.ALL
                || scope == ReloadScope.ACHIEVEMENTS
                || scope == ReloadScope.CHALLENGES
                || scope == ReloadScope.QUESTS;
        boolean doLang = scope == ReloadScope.ALL || scope == ReloadScope.LANG;
        boolean doItems = scope == ReloadScope.ALL || scope == ReloadScope.ITEMS;
        boolean doAdv = scope == ReloadScope.ALL || scope == ReloadScope.ACHIEVEMENTS;
        boolean doChl = scope == ReloadScope.ALL || scope == ReloadScope.CHALLENGES;
        boolean doQst = scope == ReloadScope.ALL || scope == ReloadScope.QUESTS;
        boolean doUi = scope == ReloadScope.ALL || scope == ReloadScope.UI || scope == ReloadScope.LANG;

        var errors = new ArrayList<ValidationDiagnostic>();
        var warnings = new ArrayList<String>();

        // 1. Config & reusable groups
        ProgressDefinitions.PluginConfig candidateConfig = this.currentConfig;
        if (doConfig) {
            var cfgRes = progressDefs.readConfig(root.resolve("config.yml"));
            errors.addAll(cfgRes.errors());
            if (!cfgRes.hasErrors()) {
                candidateConfig = cfgRes.config();
            }
        }

        // 2. Language bundle dry-run
        MessageBundle validationMessages = liveMessages;
        if (doLang) {
            Path langDir = root.resolve("lang");
            if (Files.isDirectory(langDir)) {
                try {
                    Locale locale = Locale.forLanguageTag(candidateConfig.locale().replace('_', '-'));
                    MessageBundle candidateBundle = MessageBundle.builder(configManager, langDir)
                            .defaultLocale(locale)
                            .load();
                    var diag = candidateBundle.diagnostics();
                    for (var entry : diag.entries()) {
                        if (entry.severity() == DiagnosticSeverity.ERROR) {
                            errors.add(ValidationDiagnostic.error("lang", entry.path(), entry.message()));
                        } else if (entry.severity() == DiagnosticSeverity.WARN) {
                            warnings.add("[lang] " + entry.path() + ": " + entry.message());
                        }
                    }
                    validationMessages = candidateBundle;
                } catch (Exception error) {
                    errors.add(ValidationDiagnostic.error("lang", "", error.getMessage()));
                }
            }
        }

        // 3. Saved items dry-run
        Map<String, ItemStack> candidateSavedItems = null;
        if (doItems) {
            try {
                candidateSavedItems = savedItems.parseFromDisk();
            } catch (Exception error) {
                errors.add(ValidationDiagnostic.error("saved_items.yml", "", error.getMessage()));
            }
        }

        // 4. Achievements dry-run
        DeclarativeAdvancementLoader.LoadResult advLoad = null;
        if (doAdv) {
            try {
                advLoad = advLoader.directoryDetailed(
                        root.resolve("achievements"),
                        ProgressDefinitions.LOCAL_OWNER,
                        candidateConfig.advancementSettings(),
                        candidateConfig.groups()
                );
                errors.addAll(advLoad.errors());
                AdvancementValidator.ValidationOutcome advOutcome = validateAdvancements(
                        advLoad.pack(), candidateConfig);
                errors.addAll(advOutcome.errors());
                warnings.addAll(advOutcome.warnings());
            } catch (IOException | RuntimeException error) {
                errors.add(ValidationDiagnostic.error("achievements", "", error.getMessage()));
            }
        }

        // 5. Challenges dry-run
        ProgressDefinitions.ChallengeLoadResult chlLoad = null;
        if (doChl) {
            chlLoad = progressDefs.readChallenges(
                    root, ProgressDefinitions.LOCAL_OWNER, candidateConfig.groups());
            errors.addAll(chlLoad.errors());
            ValidationReport chlReport = validateChallenges(chlLoad.pack());
            errors.addAll(chlReport.errors());
            warnings.addAll(chlReport.warnings());
        }

        // 6. Quests & Pools dry-run
        ProgressDefinitions.QuestLoadResult qstLoad = null;
        if (doQst) {
            qstLoad = progressDefs.readQuests(
                    root,
                    ProgressDefinitions.LOCAL_OWNER,
                    candidateConfig.groups(),
                    candidateConfig.modesConfig().zoneId()
            );
            errors.addAll(qstLoad.errors());
            ValidationReport qstReport = validateQuests(qstLoad.pack());
            errors.addAll(qstReport.errors());
            warnings.addAll(qstReport.warnings());
        }

        // 7. UI (Menus + Dialogs) dry-run
        if (doUi && ui != null) {
            try {
                ValidationReport uiReport = ui.validate(root, validationMessages);
                errors.addAll(uiReport.errors());
                warnings.addAll(uiReport.warnings());
            } catch (Exception error) {
                errors.add(ValidationDiagnostic.error("ui", "", error.getMessage()));
            }
        }

        ValidationReport report = new ValidationReport(errors, warnings);
        if (!report.ok()) {
            return new PreparedReload(report, () -> {}, () -> {});
        }

        final ProgressDefinitions.PluginConfig finalConfig = candidateConfig;
        final Map<String, ItemStack> finalSavedItems = candidateSavedItems;
        final DeclarativeAdvancementLoader.LoadResult finalAdvLoad = advLoad;
        final ProgressDefinitions.ChallengeLoadResult finalChlLoad = chlLoad;
        final ProgressDefinitions.QuestLoadResult finalQstLoad = qstLoad;

        Runnable commitAction = () -> {
            if (doConfig) {
                this.currentConfig = finalConfig;
                if (onBukkitConfigReload != null) {
                    onBukkitConfigReload.run();
                }
                if (modes != null) {
                    modes.hud().setMode(finalConfig.modesConfig().hudMode());
                    modes.hud().setThrottleMillis(finalConfig.modesConfig().hudThrottleMillis());
                }
            }
            if (doLang) {
                liveMessages.setDefaultLocale(Locale.forLanguageTag(this.currentConfig.locale().replace('_', '-')));
                liveMessages.reload();
            }
            if (doItems && finalSavedItems != null) {
                savedItems.commitParsed(finalSavedItems);
            }
            if (doAdv && finalAdvLoad != null) {
                if (this.currentConfig.advancementsEnabled()) {
                    advancements.registerPack(host, finalAdvLoad.pack(), this.currentConfig.advancementSettings());
                } else {
                    advancements.registerPack(host,
                            new AdvancementPack(List.of(), List.of(), List.of()),
                            new Settings(false, ClaimMode.AUTO, "claim_box", "GRAY_DYE", List.of()));
                }
            }
            if (doChl && finalChlLoad != null) {
                ChallengeService.Pack toCommit = this.currentConfig.challengesEnabled()
                        ? finalChlLoad.pack()
                        : new ChallengeService.Pack(List.of(), List.of());
                challenges.registerPack(host, "local", toCommit);
            }
            if (doQst && finalQstLoad != null) {
                QuestService.Pack toCommit = this.currentConfig.questsEnabled()
                        ? finalQstLoad.pack()
                        : new QuestService.Pack(List.of(), List.of(), List.of());
                quests.registerPack(host, "local", toCommit);
            }
        };

        Runnable afterCommitAction = () -> {
            if (doUi && ui != null) {
                ui.reload();
            }
        };

        return new PreparedReload(report, commitAction, afterCommitAction);
    }

    private AdvancementValidator.ValidationOutcome validateAdvancements(
            AdvancementPack localPack,
            ProgressDefinitions.PluginConfig candidateConfig
    ) {
        var candidateMap = new LinkedHashMap<Object, AdvancementPack>();
        // Include candidate milestones for validation (AdvancementEngine.install attaches them from Settings on commit)
        var localWithMilestones = new AdvancementPack(
                localPack.tabs(), localPack.nodes(), candidateConfig.advancementSettings().milestones());
        candidateMap.put(host, localWithMilestones);

        var catalog = advancements.catalog();
        if (catalog != null) {
            var extTabs = catalog.tabs().values().stream()
                    .filter(tab -> !ProgressDefinitions.LOCAL_OWNER.equals(tab.ownerPlugin()))
                    .toList();
            var extNodes = catalog.nodes().values().stream()
                    .filter(node -> !ProgressDefinitions.LOCAL_OWNER.equals(node.ownerPlugin()))
                    .toList();
            if (!extTabs.isEmpty() || !extNodes.isEmpty()) {
                candidateMap.put("__external__", new AdvancementPack(extTabs, extNodes, List.of()));
            }
        }
        return advancements.validatePacks(candidateMap);
    }

    private ValidationReport validateChallenges(ChallengeService.Pack localPack) {
        var allTiers = new ArrayList<ChallengeService.Tier>();
        var allDefs = new ArrayList<ChallengeService.Definition>();
        for (var tier : challenges.tiers()) {
            if (!ProgressDefinitions.LOCAL_OWNER.equals(tier.owner())) {
                allTiers.add(tier);
            }
        }
        for (var def : challenges.definitions()) {
            if (!ProgressDefinitions.LOCAL_OWNER.equals(def.owner())) {
                allDefs.add(def);
            }
        }
        allTiers.addAll(localPack.tiers());
        allDefs.addAll(localPack.challenges());
        return challenges.validatePack(new ChallengeService.Pack(allTiers, allDefs), Set.of());
    }

    private ValidationReport validateQuests(QuestService.Pack localPack) {
        var allCats = new ArrayList<QuestService.Category>();
        var allQuests = new ArrayList<QuestService.Definition>();
        var allPools = new ArrayList<QuestService.Pool>();
        for (var cat : quests.categories()) {
            if (!ProgressDefinitions.LOCAL_OWNER.equals(cat.owner())) {
                allCats.add(cat);
            }
        }
        for (var def : quests.definitions()) {
            if (!ProgressDefinitions.LOCAL_OWNER.equals(def.owner())) {
                allQuests.add(def);
            }
        }
        for (var pool : quests.pools()) {
            if (!ProgressDefinitions.LOCAL_OWNER.equals(pool.owner())) {
                allPools.add(pool);
            }
        }
        allCats.addAll(localPack.categories());
        allQuests.addAll(localPack.quests());
        allPools.addAll(localPack.pools());
        return quests.validatePack(new QuestService.Pack(allCats, allQuests, allPools), Set.of(), Set.of());
    }
}
