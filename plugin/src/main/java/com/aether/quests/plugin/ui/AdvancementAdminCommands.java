package com.aether.quests.plugin.ui;

import com.aether.advancement.AdvancementEngine;
import com.aether.advancement.model.ResetOptions;
import com.aether.config.paper.MessageBundle;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.ValidationReport;
import com.aether.quests.plugin.ProgressReloader;
import com.aether.quests.plugin.ReloadScope;
import com.aether.quests.plugin.SavedItems;
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.GroupKind;
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.ParsedResetTail;
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.ParsedSetAdd;
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.ParsedStateCommand;
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.ParsedTriggerEmit;
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.TargetKind;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.text.TagArgs;
import com.aether.trigger.action.TriggerActionLibrary;
import com.aether.trigger.builtin.ExternalSignalChannel;
import com.aether.trigger.scope.ScopeType;
import com.aether.trigger.state.ScopedStateStore;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.format;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.isAdmin;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseGroupKind;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseResetTail;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseSetAddArgs;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseStateArgs;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseTargetKind;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseTriggerEmitArgs;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.string;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.suggestStrings;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.tokenArgument;

/**
 * Administrative Brigadier command tree extracted from {@link AdvancementCommandRegistrar}.
 */
final class AdvancementAdminCommands {
    private static final DateTimeFormatter FIRST_CLEAR_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final AdvancementCommandRegistrar parent;
    private final JavaPlugin host;
    private final AdvancementEngine engine;
    private final AchievementUiHost ui;
    private final MessageBundle messages;
    private final AetherScheduler scheduler;
    private final Path root;
    private final SavedItems savedItems;
    private final ChallengeService challenges;
    private final QuestService quests;
    private final ProgressReloader reloader;

    AdvancementAdminCommands(
            AdvancementCommandRegistrar parent,
            JavaPlugin host,
            AdvancementEngine engine,
            AchievementUiHost ui,
            MessageBundle messages,
            AetherScheduler scheduler,
            Path root,
            SavedItems savedItems,
            ChallengeService challenges,
            QuestService quests,
            ProgressReloader reloader
    ) {
        this.parent = parent;
        this.host = host;
        this.engine = engine;
        this.ui = ui;
        this.messages = messages;
        this.scheduler = scheduler;
        this.root = root;
        this.savedItems = savedItems;
        this.challenges = challenges;
        this.quests = quests;
        this.reloader = reloader;
    }

    LiteralArgumentBuilder<CommandSourceStack> buildAdmin() {
        return Commands.literal("admin").requires(AdvancementCommandRegistrar::isAdmin)
                .then(buildAdminGrantRevoke("grant", true))
                .then(buildAdminGrantRevoke("revoke", false))
                .then(buildAdminSetAdd("set", false))
                .then(buildAdminSetAdd("add", true))
                .then(buildAdminGroup("grant-group"))
                .then(buildAdminGroup("revoke-group"))
                .then(buildAdminGroup("reset-group"))
                .then(buildAdminEnableDisable("enable", true))
                .then(buildAdminEnableDisable("disable", false))
                .then(buildAdminItem())
                .then(buildAdminReset())
                .then(buildAdminResetScope())
                .then(buildAdminResetClaims())
                .then(buildAdminInspect())
                .then(buildAdminFirstClear())
                .then(buildAdminPool())
                .then(buildAdminOpen())
                .then(buildAdminTrigger())
                .then(buildAdminState())
                .then(buildAdminValidate())
                .then(buildAdminReload())
                .then(buildAdminSchema());
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminGrantRevoke(String op, boolean grant) {
        return Commands.literal(op)
                .then(Commands.argument("target", tokenArgument())
                        .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                        .then(Commands.argument("kind", tokenArgument())
                                .suggests((_, b) -> suggestStrings(List.of("adv", "chl", "qst"), b))
                                .then(Commands.argument("id", tokenArgument())
                                        .suggests((ctx, b) -> parent.suggestIdsForKind(string(ctx, "kind"), b))
                                        .executes(ctx -> {
                                            CommandSender sender = ctx.getSource().getSender();
                                            TargetKind kind;
                                            try {
                                                kind = parseTargetKind(string(ctx, "kind"));
                                            } catch (IllegalArgumentException invalid) {
                                                messages.sendArgs(sender, "advancement.invalid-command");
                                                return 0;
                                            }
                                            String id = string(ctx, "id");
                                            return parent.withResolvedPlayer(sender, string(ctx, "target"), resolved -> {
                                                boolean ok = switch (kind) {
                                                    case ADV -> grant ? engine.grant(resolved.uuid(), id) : engine.revoke(resolved.uuid(), id);
                                                    case CHL -> grant ? challenges.complete(resolved.uuid(), id) : challenges.revoke(resolved.uuid(), id);
                                                    case QST -> grant ? quests.complete(resolved.uuid(), id) : quests.revoke(resolved.uuid(), id);
                                                };
                                                messages.sendArgs(sender, ok ? "advancement.admin-updated" : "advancement.unknown-node");
                                            });
                                        }))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminSetAdd(String op, boolean relative) {
        return Commands.literal(op)
                .then(Commands.argument("target", tokenArgument())
                        .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                        .then(Commands.argument("kind", tokenArgument())
                                .suggests((_, b) -> suggestStrings(List.of("adv", "chl", "qst"), b))
                                .then(Commands.argument("id", tokenArgument())
                                        .suggests((ctx, b) -> parent.suggestIdsForKind(string(ctx, "kind"), b))
                                        .then(Commands.argument("args", StringArgumentType.greedyString())
                                                .executes(ctx -> {
                                                    CommandSender sender = ctx.getSource().getSender();
                                                    TargetKind kind;
                                                    ParsedSetAdd parsed;
                                                    try {
                                                        kind = parseTargetKind(string(ctx, "kind"));
                                                        parsed = parseSetAddArgs(string(ctx, "args"));
                                                    } catch (IllegalArgumentException invalid) {
                                                        messages.sendArgs(sender, "advancement.invalid-command");
                                                        return 0;
                                                    }
                                                    String id = string(ctx, "id");
                                                    return parent.withResolvedPlayer(sender, string(ctx, "target"), resolved -> {
                                                        boolean ok = switch (kind) {
                                                            case ADV -> engine.setProgress(resolved.uuid(), id, parsed.objectiveIndex(), parsed.amount(), relative);
                                                            case CHL -> challenges.setProgress(resolved.uuid(), id, parsed.objectiveIndex(), parsed.amount(), relative);
                                                            case QST -> quests.setProgress(resolved.uuid(), id, parsed.objectiveIndex(), parsed.amount(), relative);
                                                        };
                                                        messages.sendArgs(sender, ok ? "advancement.admin-updated" : "advancement.unknown-node");
                                                    });
                                                })))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminGroup(String op) {
        return Commands.literal(op)
                .then(Commands.argument("target", tokenArgument())
                        .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                        .then(Commands.argument("groupKind", tokenArgument())
                                .suggests((_, b) -> suggestStrings(List.of("tab", "tier", "category"), b))
                                .then(Commands.argument("groupId", tokenArgument())
                                        .suggests((ctx, b) -> parent.suggestGroupsForKind(string(ctx, "groupKind"), b))
                                        .executes(ctx -> {
                                            CommandSender sender = ctx.getSource().getSender();
                                            GroupKind kind;
                                            try {
                                                kind = parseGroupKind(string(ctx, "groupKind"));
                                            } catch (IllegalArgumentException invalid) {
                                                messages.sendArgs(sender, "advancement.invalid-command");
                                                return 0;
                                            }
                                            String groupId = string(ctx, "groupId");
                                            return parent.withResolvedPlayer(sender, string(ctx, "target"), resolved ->
                                                    executeGroupOp(sender, resolved.uuid(), op, kind, groupId));
                                        }))));
    }

    private void executeGroupOp(CommandSender sender, UUID targetId, String op, GroupKind kind, String groupId) {
        int count = 0;
        var futures = new ArrayList<CompletableFuture<Void>>();
        switch (kind) {
            case TAB -> {
                var nodes = engine.catalog().tabNodes().get(groupId);
                if (nodes != null) {
                    for (var node : nodes) {
                        if ("grant-group".equals(op)) {
                            if (engine.grant(targetId, node.id())) count++;
                        } else if ("revoke-group".equals(op)) {
                            if (engine.revoke(targetId, node.id())) count++;
                        } else {
                            var owner = engine.owner(node, targetId);
                            if (owner != null) {
                                futures.add(engine.resetScope(owner.type(), owner.scopeKey(), ResetOptions.node(node.id(), false)));
                                count++;
                            }
                        }
                    }
                }
            }
            case TIER -> {
                for (var def : challenges.definitions()) {
                    if (!def.tierId().equalsIgnoreCase(groupId)) continue;
                    if ("grant-group".equals(op)) {
                        if (challenges.complete(targetId, def.id())) count++;
                    } else if ("revoke-group".equals(op)) {
                        if (challenges.revoke(targetId, def.id())) count++;
                    } else {
                        Object scopeKey = parent.resolveScopeKeyForPlayer(def.scope(), targetId);
                        if (scopeKey != null) {
                            futures.add(challenges.resetScope(def.scope(), scopeKey, def.id()));
                            count++;
                        }
                    }
                }
            }
            case CATEGORY -> {
                for (var def : quests.definitions()) {
                    if (!def.category().equalsIgnoreCase(groupId)) continue;
                    if ("grant-group".equals(op)) {
                        if (quests.complete(targetId, def.id())) count++;
                    } else if ("revoke-group".equals(op)) {
                        if (quests.revoke(targetId, def.id())) count++;
                    } else {
                        Object scopeKey = parent.resolveScopeKeyForPlayer(def.scope(), targetId);
                        if (scopeKey != null) {
                            futures.add(quests.resetScope(def.scope(), scopeKey, def.id()));
                            count++;
                        }
                    }
                }
            }
        }
        int finalCount = count;
        if (futures.isEmpty()) {
            messages.sendArgs(sender, finalCount > 0 ? "admin.group-updated" : "admin.group-empty",
                    "group", groupId, "count", finalCount);
        } else {
            CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).whenComplete((_, err) ->
                    messages.sendArgs(sender, err == null ? "admin.group-updated" : "advancement.invalid-command",
                            "group", groupId, "count", finalCount));
        }
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminEnableDisable(String op, boolean enabled) {
        return Commands.literal(op)
                .then(Commands.argument("kind", tokenArgument())
                        .suggests((_, b) -> suggestStrings(List.of("adv", "chl", "qst"), b))
                        .then(Commands.argument("id", tokenArgument())
                                .suggests((ctx, b) -> parent.suggestToggleIdsForKind(string(ctx, "kind"), b))
                                .executes(ctx -> {
                                    CommandSender sender = ctx.getSource().getSender();
                                    TargetKind kind;
                                    try {
                                        kind = parseTargetKind(string(ctx, "kind"));
                                    } catch (IllegalArgumentException invalid) {
                                        messages.sendArgs(sender, "advancement.invalid-command");
                                        return 0;
                                    }
                                    String id = string(ctx, "id");
                                    boolean exists = switch (kind) {
                                        case ADV -> engine.catalog().nodes().containsKey(id) || engine.catalog().tabs().containsKey(id);
                                        case CHL -> challenges.definition(id) != null || challenges.tier(id) != null;
                                        case QST -> quests.definition(id) != null || quests.category(id) != null || quests.pool(id) != null;
                                    };
                                    if (!exists) {
                                        messages.sendArgs(sender, "advancement.unknown-node");
                                        return 0;
                                    }
                                    switch (kind) {
                                        case ADV -> engine.setEnabledOverride(id, enabled);
                                        case CHL -> challenges.setEnabledOverride(id, enabled);
                                        case QST -> quests.setEnabledOverride(id, enabled);
                                    }
                                    messages.sendArgs(sender, enabled ? "admin.toggle-enabled" : "admin.toggle-disabled",
                                            "kind", kind.name().toLowerCase(Locale.ROOT), "id", id);
                                    return 1;
                                })));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminItem() {
        return Commands.literal("item")
                .then(Commands.literal("save")
                        .then(Commands.argument("id", tokenArgument())
                                .executes(ctx -> parent.self(ctx, player -> {
                                    String id = string(ctx, "id");
                                    ItemStack held = player.getInventory().getItemInMainHand();
                                    if (held.isEmpty()) {
                                        messages.sendArgs(player, "advancement.item-empty-hand");
                                        return;
                                    }
                                    ItemStack snapshot = held.clone();
                                    savedItems.saveAsync(id, snapshot).whenComplete((_, err) -> {
                                        if (err != null) {
                                            host.getSLF4JLogger().warn("Failed to save item {}", id, err);
                                            messages.sendArgs(player, "advancement.invalid-command");
                                        } else {
                                            messages.sendArgs(player, "advancement.item-saved", "id", SavedItems.normalize(id));
                                        }
                                    });
                                }))))
                .then(Commands.literal("remove")
                        .then(Commands.argument("id", tokenArgument())
                                .suggests((_, b) -> suggestStrings(savedItems.ids(), b))
                                .executes(ctx -> {
                                    CommandSender sender = ctx.getSource().getSender();
                                    String id = string(ctx, "id");
                                    savedItems.removeAsync(id).whenComplete((removed, err) -> {
                                        if (err != null) {
                                            messages.sendArgs(sender, "advancement.invalid-command");
                                        } else if (Boolean.TRUE.equals(removed)) {
                                            messages.sendArgs(sender, "advancement.item-removed", "id", id);
                                        } else {
                                            messages.sendArgs(sender, "advancement.item-not-found", "id", id);
                                        }
                                    });
                                    return 1;
                                })))
                .then(Commands.literal("list").executes(ctx -> {
                    var ids = savedItems.ids();
                    CommandSender sender = ctx.getSource().getSender();
                    if (ids.isEmpty()) messages.sendArgs(sender, "advancement.saved-items-empty");
                    else messages.sendArgs(sender, "advancement.saved-items", "items", String.join(", ", ids));
                    return 1;
                }));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminReset() {
        return Commands.literal("reset")
                .then(Commands.argument("target", tokenArgument())
                        .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                        .executes(ctx -> executeReset(ctx.getSource().getSender(), string(ctx, "target"), ""))
                        .then(Commands.argument("tail", StringArgumentType.greedyString())
                                .suggests((_, b) -> suggestStrings(List.of("--include-claims", "adv", "chl", "qst"), b))
                                .executes(ctx -> executeReset(ctx.getSource().getSender(), string(ctx, "target"), string(ctx, "tail")))));
    }

    private int executeReset(CommandSender sender, String targetRaw, String tailRaw) {
        ParsedResetTail tail;
        try {
            tail = parseResetTail(tailRaw);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return 0;
        }
        return parent.withResolvedPlayer(sender, targetRaw, resolved -> {
            UUID id = resolved.uuid();
            if (tail.kind() == null) {
                ResetOptions opts = tail.includeClaims() ? ResetOptions.allWithClaims() : ResetOptions.all();
                CompletableFuture.allOf(
                        engine.resetScope(ScopeType.PLAYER, id, opts),
                        challenges.resetScope(ScopeType.PLAYER, id, null),
                        quests.resetScope(ScopeType.PLAYER, id, null)
                ).whenComplete((_, err) ->
                        messages.sendArgs(sender, err == null ? "advancement.admin-updated" : "advancement.invalid-command"));
                return;
            }
            String entryId = tail.id();
            CompletableFuture<Void> future = switch (tail.kind()) {
                case ADV -> {
                    var node = engine.catalog().nodes().get(entryId);
                    var owner = node == null ? null : engine.owner(node, id);
                    yield owner == null ? null : engine.resetScope(owner.type(), owner.scopeKey(),
                            ResetOptions.node(entryId, tail.includeClaims()));
                }
                case CHL -> {
                    var def = challenges.definition(entryId);
                    Object key = def == null ? null : parent.resolveScopeKeyForPlayer(def.scope(), id);
                    yield key == null ? null : challenges.resetScope(def.scope(), key, entryId);
                }
                case QST -> {
                    var def = quests.definition(entryId);
                    Object key = def == null ? null : parent.resolveScopeKeyForPlayer(def.scope(), id);
                    yield key == null ? null : quests.resetScope(def.scope(), key, entryId);
                }
            };
            if (future == null) {
                messages.sendArgs(sender, "advancement.unknown-node");
                return;
            }
            future.whenComplete((_, err) ->
                    messages.sendArgs(sender, err == null ? "advancement.admin-updated" : "advancement.invalid-command"));
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminResetScope() {
        var cmd = Commands.literal("reset-scope");
        for (ScopeType scope : List.of(ScopeType.ISLAND, ScopeType.TEAM)) {
            cmd.then(Commands.literal(scope.name().toLowerCase(Locale.ROOT))
                    .then(Commands.argument("subject", tokenArgument())
                            .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                            .executes(ctx -> executeResetScope(ctx.getSource().getSender(), scope, string(ctx, "subject"), ""))
                            .then(Commands.argument("tail", StringArgumentType.greedyString())
                                    .suggests((_, b) -> suggestStrings(List.of("adv", "chl", "qst", "--include-claims"), b))
                                    .executes(ctx -> executeResetScope(ctx.getSource().getSender(), scope, string(ctx, "subject"), string(ctx, "tail"))))));
        }
        return cmd;
    }

    private int executeResetScope(CommandSender sender, ScopeType scope, String subject, String tailRaw) {
        ParsedResetTail tail;
        try {
            tail = parseResetTail(tailRaw);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return 0;
        }
        parent.resolveScopeKeyAsync(scope, subject).whenComplete((scopeKey, err) -> {
            if (err != null || scopeKey == null) {
                messages.sendArgs(sender, "advancement.invalid-command");
                return;
            }
            CompletableFuture<Void> future;
            if (tail.kind() == null) {
                ResetOptions opts = tail.includeClaims() ? ResetOptions.allWithClaims() : ResetOptions.all();
                future = CompletableFuture.allOf(
                        engine.resetScope(scope, scopeKey, opts),
                        challenges.resetScope(scope, scopeKey, null),
                        quests.resetScope(scope, scopeKey, null)
                );
            } else {
                future = switch (tail.kind()) {
                    case ADV -> engine.resetScope(scope, scopeKey, ResetOptions.node(tail.id(), tail.includeClaims()));
                    case CHL -> challenges.resetScope(scope, scopeKey, tail.id());
                    case QST -> quests.resetScope(scope, scopeKey, tail.id());
                };
            }
            future.whenComplete((_, resetErr) -> {
                if (resetErr != null) {
                    messages.sendArgs(sender, "advancement.invalid-command");
                } else {
                    messages.sendArgs(sender, "admin.scope-reset",
                            "scope", scope.name().toLowerCase(Locale.ROOT),
                            "id", ScopedStateStore.formatScopeKey(scopeKey));
                }
            });
        });
        return 1;
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminResetClaims() {
        return Commands.literal("reset-claims")
                .then(Commands.argument("target", tokenArgument())
                        .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                        .executes(ctx -> executeResetClaims(ctx.getSource().getSender(), string(ctx, "target"), null))
                        .then(Commands.argument("nodeId", tokenArgument())
                                .suggests((_, b) -> suggestStrings(engine.catalog().nodes().keySet(), b))
                                .executes(ctx -> executeResetClaims(ctx.getSource().getSender(), string(ctx, "target"), string(ctx, "nodeId")))));
    }

    private int executeResetClaims(CommandSender sender, String targetRaw, @Nullable String nodeId) {
        return parent.withResolvedPlayer(sender, targetRaw, resolved -> {
            CompletableFuture<Void> future = nodeId == null
                    ? CompletableFuture.allOf(
                            engine.resetClaims("PLAYER", resolved.uuid(), null),
                            engine.resetClaims("MILESTONE", resolved.uuid(), null))
                    : engine.resetClaims("PLAYER", resolved.uuid(), nodeId);
            future.whenComplete((_, err) ->
                    messages.sendArgs(sender, err == null ? "admin.claims-reset" : "advancement.invalid-command"));
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminInspect() {
        return Commands.literal("inspect")
                .then(Commands.argument("target", tokenArgument())
                        .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                        .then(Commands.argument("kind", tokenArgument())
                                .suggests((_, b) -> suggestStrings(List.of("adv", "chl", "qst"), b))
                                .then(Commands.argument("id", tokenArgument())
                                        .suggests((ctx, b) -> parent.suggestIdsForKind(string(ctx, "kind"), b))
                                        .executes(ctx -> {
                                            CommandSender sender = ctx.getSource().getSender();
                                            TargetKind kind;
                                            try {
                                                kind = parseTargetKind(string(ctx, "kind"));
                                            } catch (IllegalArgumentException invalid) {
                                                messages.sendArgs(sender, "advancement.invalid-command");
                                                return 0;
                                            }
                                            String id = string(ctx, "id");
                                            return parent.withResolvedPlayer(sender, string(ctx, "target"), resolved ->
                                                    executeInspect(sender, resolved.uuid(), kind, id));
                                        }))));
    }

    private void executeInspect(CommandSender sender, UUID targetId, TargetKind kind, String id) {
        switch (kind) {
            case ADV -> {
                var view = engine.view(targetId, id);
                if (view == null) {
                    messages.sendArgs(sender, "advancement.unknown-node");
                    return;
                }
                messages.sendArgs(sender, "advancement.admin-inspect",
                        "node", id, "current", format(view.current()), "target", format(view.target()),
                        "done", view.done(), "pending", view.pending());
            }
            case CHL -> {
                var view = challenges.view(targetId, id);
                if (view == null) {
                    messages.sendArgs(sender, "challenge.unknown");
                    return;
                }
                messages.sendArgs(sender, "challenge.admin-inspect",
                        "id", id, "count", view.completions(),
                        "max", view.definition().maxTimes(),
                        "current", format(view.current()), "target", format(view.target()),
                        "unlocked", view.unlocked(), "can_submit", view.canSubmit());
            }
            case QST -> {
                var view = quests.view(targetId, id);
                if (view == null) {
                    messages.sendArgs(sender, "quest.unknown");
                    return;
                }
                Locale locale = sender instanceof Player p ? messages.resolveLocale(p) : messages.defaultLocale();
                var stateComp = messages.render(locale, "status." + view.status().name().toLowerCase(Locale.ROOT));
                messages.send(sender, "quest.admin-inspect", TagArgs.of(
                        "id", id, "state", stateComp,
                        "stage", Math.max(0, view.stageIndex() + 1),
                        "current", format(view.current()), "target", format(view.target()),
                        "completed", view.completions()));
            }
        }
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminFirstClear() {
        return Commands.literal("first-clear")
                .then(Commands.argument("nodeId", tokenArgument())
                        .suggests((_, b) -> suggestStrings(engine.catalog().nodes().keySet(), b))
                        .executes(ctx -> {
                            CommandSender sender = ctx.getSource().getSender();
                            String nodeId = string(ctx, "nodeId");
                            var record = engine.firstClear(nodeId);
                            if (record.isEmpty()) {
                                messages.sendArgs(sender, "advancement.first-clear-none", "node", nodeId);
                            } else {
                                var r = record.get();
                                String formattedTime = Instant.ofEpochMilli(r.achievedAt())
                                        .atZone(ZoneId.systemDefault()).format(FIRST_CLEAR_TIME);
                                messages.sendArgs(sender, "advancement.first-clear-info",
                                        "node", nodeId, "name", r.displayName(), "time", formattedTime);
                            }
                            return 1;
                        })
                        .then(Commands.literal("clear").executes(ctx -> {
                            CommandSender sender = ctx.getSource().getSender();
                            String nodeId = string(ctx, "nodeId");
                            engine.clearFirstClear(nodeId).whenComplete((cleared, err) -> {
                                if (err != null) {
                                    messages.sendArgs(sender, "advancement.invalid-command");
                                } else if (Boolean.TRUE.equals(cleared)) {
                                    messages.sendArgs(sender, "advancement.first-clear-cleared", "node", nodeId);
                                } else {
                                    messages.sendArgs(sender, "advancement.first-clear-none", "node", nodeId);
                                }
                            });
                            return 1;
                        })));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminPool() {
        return Commands.literal("pool")
                .then(Commands.literal("reroll")
                        .then(Commands.argument("poolId", tokenArgument())
                                .suggests((_, b) -> suggestStrings(quests.pools().stream().map(QuestService.Pool::id).toList(), b))
                                .executes(ctx -> executePoolReroll(ctx.getSource().getSender(), string(ctx, "poolId"), "all"))
                                .then(Commands.argument("target", tokenArgument())
                                        .suggests((_, b) -> {
                                            var choices = new ArrayList<String>();
                                            choices.add("all");
                                            for (Player p : Bukkit.getOnlinePlayers()) choices.add(p.getName());
                                            return suggestStrings(choices, b);
                                        })
                                        .executes(ctx -> executePoolReroll(ctx.getSource().getSender(),
                                                string(ctx, "poolId"), string(ctx, "target"))))));
    }

    private int executePoolReroll(CommandSender sender, String poolId, String targetRaw) {
        var pool = quests.pool(poolId);
        if (pool == null) {
            messages.sendArgs(sender, "quest.denied");
            return 0;
        }
        if ("all".equalsIgnoreCase(targetRaw) || pool.scope() == ScopeType.SERVER) {
            boolean ok = quests.rerollPool(poolId, null);
            messages.sendArgs(sender, ok ? "quest.rerolled" : "quest.denied", "pool", poolId);
            return ok ? 1 : 0;
        }
        return parent.withResolvedPlayer(sender, targetRaw, resolved -> {
            Object scopeKey = parent.resolveScopeKeyForPlayer(pool.scope(), resolved.uuid());
            boolean ok = scopeKey != null && quests.rerollPool(poolId, scopeKey);
            messages.sendArgs(sender, ok ? "quest.rerolled" : "quest.denied", "pool", poolId);
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminOpen() {
        List<String> views = List.of("overview", "achievements", "challenges", "quests", "daily", "claim-box", "leaderboard");
        return Commands.literal("open")
                .then(Commands.argument("player", tokenArgument())
                        .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                        .then(Commands.argument("view", tokenArgument())
                                .suggests((_, b) -> suggestStrings(views, b))
                                .executes(ctx -> executeAdminOpen(ctx, null))
                                .then(Commands.argument("group", tokenArgument())
                                        .suggests((ctx, b) -> parent.suggestGroupsForView(string(ctx, "view"), b))
                                        .executes(ctx -> executeAdminOpen(ctx, string(ctx, "group"))))));
    }

    private int executeAdminOpen(CommandContext<CommandSourceStack> ctx, @Nullable String group) {
        CommandSender sender = ctx.getSource().getSender();
        Player target = Bukkit.getPlayerExact(string(ctx, "player"));
        if (target == null) {
            messages.sendArgs(sender, "advancement.player-unavailable");
            return 0;
        }
        String view = string(ctx, "view");
        scheduler.runHereOrForEntity(target, () -> ui.open(target, view, group), null);
        messages.sendArgs(sender, "admin.opened-for-player", "player", target.getName(), "view", view);
        return 1;
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminTrigger() {
        return Commands.literal("trigger")
                .then(Commands.literal("emit")
                        .then(Commands.argument("player", tokenArgument())
                                .suggests((_, b) -> parent.suggestOnlinePlayers(b))
                                .then(Commands.argument("rest", StringArgumentType.greedyString())
                                        .suggests((_, b) -> suggestStrings(List.of("npc:talk", "custom:event"), b))
                                        .executes(ctx -> {
                                            CommandSender sender = ctx.getSource().getSender();
                                            ParsedTriggerEmit parsed;
                                            try {
                                                parsed = parseTriggerEmitArgs(string(ctx, "rest"));
                                            } catch (IllegalArgumentException invalid) {
                                                messages.sendArgs(sender, "advancement.invalid-command");
                                                return 0;
                                            }
                                            Player target = Bukkit.getPlayerExact(string(ctx, "player"));
                                            if (target == null) {
                                                messages.sendArgs(sender, "advancement.player-unavailable");
                                                return 0;
                                            }
                                            scheduler.runHereOrForEntity(target, () -> {
                                                ExternalSignalChannel.emit(engine.triggers().bus(), target,
                                                        parsed.signal(), parsed.variables());
                                                messages.sendArgs(sender, "advancement.signal-emitted", "signal", parsed.signal());
                                            }, null);
                                            return 1;
                                        }))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminState() {
        var state = Commands.literal("state");
        for (String mode : List.of("get", "set", "add", "clear")) {
            state.then(Commands.literal(mode)
                    .then(Commands.argument("rest", StringArgumentType.greedyString())
                            .suggests((_, builder) -> {
                                String rem = builder.getRemaining();
                                if (!rem.contains(" ")) {
                                    var choices = new ArrayList<String>();
                                    choices.add("server");
                                    for (Player p : Bukkit.getOnlinePlayers()) {
                                        choices.add("player:" + p.getName());
                                        choices.add("island:" + p.getName());
                                        choices.add("team:" + p.getName());
                                    }
                                    return suggestStrings(choices, builder);
                                }
                                return builder.buildFuture();
                            })
                            .executes(ctx -> executeState(ctx.getSource().getSender(), mode, string(ctx, "rest")))));
        }
        return state;
    }

    private int executeState(CommandSender sender, String mode, String rest) {
        var store = engine.triggers().state();
        if (store == null) {
            messages.sendArgs(sender, "advancement.state-unavailable");
            return 0;
        }
        ParsedStateCommand parsed;
        try {
            parsed = parseStateArgs(mode, rest);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return 0;
        }
        parent.resolveScopeKeyAsync(parsed.scope().scope(), parsed.scope().rawSubject()).whenComplete((scopeKey, err) -> {
            if (err != null || scopeKey == null) {
                messages.sendArgs(sender, "advancement.invalid-command");
                return;
            }
            scheduler.runAsync(() -> {
                try {
                    var address = new ScopedStateStore.Address(parsed.scope().scope(), scopeKey, parsed.key());
                    ScopedStateStore.Value value = switch (parsed.mode()) {
                        case "get" -> store.get(address);
                        case "clear" -> {
                            store.clear(address);
                            yield null;
                        }
                        case "add" -> store.add(address, Double.parseDouble(parsed.value()), parsed.ttlMillis());
                        default -> store.set(address, TriggerActionLibrary.stateKind(parsed.value()),
                                parsed.value(), parsed.ttlMillis());
                    };
                    if (value == null) messages.sendArgs(sender, "advancement.state-empty");
                    else messages.sendArgs(sender, "advancement.state-value", "key", address.key(), "value", value.display());
                } catch (IllegalArgumentException | ArithmeticException ex) {
                    messages.sendArgs(sender, "advancement.invalid-command");
                }
            });
        });
        return 1;
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminValidate() {
        return Commands.literal("validate").executes(ctx -> {
            CommandSender sender = ctx.getSource().getSender();
            scheduler.runAsync(() -> {
                ValidationReport report = reloader.validateAll();
                sendValidationReport(sender, report, false, null);
            });
            return 1;
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminReload() {
        var cmd = Commands.literal("reload")
                .executes(ctx -> executeReload(ctx.getSource().getSender(), ReloadScope.ALL));
        for (String name : List.of("achievements", "challenges", "quests", "items", "ui", "lang")) {
            ReloadScope scope = ReloadScope.parse(name);
            cmd.then(Commands.literal(name).executes(ctx -> executeReload(ctx.getSource().getSender(), scope)));
        }
        return cmd;
    }

    private int executeReload(CommandSender sender, ReloadScope scope) {
        scheduler.runAsync(() -> {
            ValidationReport report = reloader.reload(scope);
            sendValidationReport(sender, report, true, scope);
        });
        return 1;
    }

    private void sendValidationReport(CommandSender sender, ValidationReport report, boolean isReload, @Nullable ReloadScope scope) {
        String scopeLabel = scope == null ? "all" : scope.name().toLowerCase(Locale.ROOT);
        if (report.ok()) {
            messages.sendArgs(sender, isReload ? "admin.reload-ok" : "admin.validate-ok",
                    "scope", scopeLabel, "warnings", report.warnings().size());
        } else {
            messages.sendArgs(sender, isReload ? "admin.reload-failed" : "admin.validate-failed",
                    "scope", scopeLabel, "errors", report.errors().size(), "warnings", report.warnings().size());
            for (var error : report.errors()) {
                messages.sendArgs(sender, "admin.diagnostic-error", "line", error.format());
            }
        }
        for (String warning : report.warnings()) {
            messages.sendArgs(sender, "admin.diagnostic-warn", "line", warning);
        }
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminSchema() {
        return Commands.literal("schema").executes(ctx -> {
            CommandSender sender = ctx.getSource().getSender();
            scheduler.runAsync(() -> {
                try {
                    ProgressSchemaExporter.export(root);
                    messages.sendArgs(sender, "admin.schema-exported");
                } catch (Exception error) {
                    host.getSLF4JLogger().warn("Failed to export JSON schemas", error);
                    messages.sendArgs(sender, "admin.schema-failed", "error",
                            error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
                }
            });
            return 1;
        });
    }
}
