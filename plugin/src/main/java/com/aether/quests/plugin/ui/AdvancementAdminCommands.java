package com.aether.quests.plugin.ui;

import com.aether.advancement.AdvancementEngine;
import com.aether.advancement.model.ResetOptions;
import com.aether.command.annotation.Arg;
import com.aether.command.annotation.Perm;
import com.aether.command.annotation.Sub;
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
import com.aether.quests.plugin.ui.AdvancementCommandRegistrar.Token;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.text.TagArgs;
import com.aether.trigger.action.TriggerActionLibrary;
import com.aether.trigger.builtin.ExternalSignalChannel;
import com.aether.trigger.meta.StudioManifestExporter;
import com.aether.trigger.scope.ScopeType;
import com.aether.trigger.state.ScopedStateStore;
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
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseGroupKind;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseResetTail;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseSetAddArgs;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseStateArgs;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseTargetKind;
import static com.aether.quests.plugin.ui.AdvancementCommandRegistrar.parseTriggerEmitArgs;

/**
 * Declarative {@code aether-command} administrative command group under {@code /aq admin ...}.
 */
@Perm("aetherquests.admin")
public final class AdvancementAdminCommands {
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

    List<String> savedItemIds() {
        return savedItems.ids();
    }

    @Sub("admin grant")
    public void grant(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "kind", suggest = "kinds") Token kindToken,
            @Arg(value = "id", suggest = "all-ids") Token id
    ) {
        executeGrantRevoke(sender, target.value(), kindToken.value(), id.value(), true);
    }

    @Sub("admin revoke")
    public void revoke(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "kind", suggest = "kinds") Token kindToken,
            @Arg(value = "id", suggest = "all-ids") Token id
    ) {
        executeGrantRevoke(sender, target.value(), kindToken.value(), id.value(), false);
    }

    private void executeGrantRevoke(CommandSender sender, String targetRaw, String kindRaw, String id, boolean grant) {
        TargetKind kind;
        try {
            kind = parseTargetKind(kindRaw);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        parent.withResolvedPlayer(sender, targetRaw, resolved -> {
            boolean ok = switch (kind) {
                case ADV -> grant ? engine.grant(resolved.uuid(), id) : engine.revoke(resolved.uuid(), id);
                case CHL -> grant ? challenges.complete(resolved.uuid(), id) : challenges.revoke(resolved.uuid(), id);
                case QST -> grant ? quests.complete(resolved.uuid(), id) : quests.revoke(resolved.uuid(), id);
            };
            messages.sendArgs(sender, ok ? "advancement.admin-updated" : "advancement.unknown-node");
        });
    }

    @Sub("admin set")
    public void setProgress(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "kind", suggest = "kinds") Token kindToken,
            @Arg(value = "id", suggest = "all-ids") Token id,
            @Arg(value = "args", greedy = true) String args
    ) {
        executeSetAdd(sender, target.value(), kindToken.value(), id.value(), args, false);
    }

    @Sub("admin add")
    public void addProgress(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "kind", suggest = "kinds") Token kindToken,
            @Arg(value = "id", suggest = "all-ids") Token id,
            @Arg(value = "args", greedy = true) String args
    ) {
        executeSetAdd(sender, target.value(), kindToken.value(), id.value(), args, true);
    }

    private void executeSetAdd(CommandSender sender, String targetRaw, String kindRaw, String id, String args, boolean relative) {
        TargetKind kind;
        ParsedSetAdd parsed;
        try {
            kind = parseTargetKind(kindRaw);
            parsed = parseSetAddArgs(args);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        parent.withResolvedPlayer(sender, targetRaw, resolved -> {
            boolean ok = switch (kind) {
                case ADV -> engine.setProgress(resolved.uuid(), id, parsed.objectiveIndex(), parsed.amount(), relative);
                case CHL -> challenges.setProgress(resolved.uuid(), id, parsed.objectiveIndex(), parsed.amount(), relative);
                case QST -> quests.setProgress(resolved.uuid(), id, parsed.objectiveIndex(), parsed.amount(), relative);
            };
            messages.sendArgs(sender, ok ? "advancement.admin-updated" : "advancement.unknown-node");
        });
    }

    @Sub("admin grant-group")
    public void grantGroup(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "groupKind", suggest = "group-kinds") Token groupKind,
            @Arg(value = "groupId", suggest = "all-groups") Token groupId
    ) {
        dispatchGroupOp(sender, target.value(), "grant-group", groupKind.value(), groupId.value());
    }

    @Sub("admin revoke-group")
    public void revokeGroup(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "groupKind", suggest = "group-kinds") Token groupKind,
            @Arg(value = "groupId", suggest = "all-groups") Token groupId
    ) {
        dispatchGroupOp(sender, target.value(), "revoke-group", groupKind.value(), groupId.value());
    }

    @Sub("admin reset-group")
    public void resetGroup(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "groupKind", suggest = "group-kinds") Token groupKind,
            @Arg(value = "groupId", suggest = "all-groups") Token groupId
    ) {
        dispatchGroupOp(sender, target.value(), "reset-group", groupKind.value(), groupId.value());
    }

    private void dispatchGroupOp(CommandSender sender, String targetRaw, String op, String groupKindRaw, String groupId) {
        GroupKind kind;
        try {
            kind = parseGroupKind(groupKindRaw);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        parent.withResolvedPlayer(sender, targetRaw, resolved ->
                executeGroupOp(sender, resolved.uuid(), op, kind, groupId));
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

    @Sub("admin enable")
    public void enable(
            CommandSender sender,
            @Arg(value = "kind", suggest = "kinds") Token kindToken,
            @Arg(value = "id", suggest = "all-toggle-ids") Token id
    ) {
        executeEnableDisable(sender, kindToken.value(), id.value(), true);
    }

    @Sub("admin disable")
    public void disable(
            CommandSender sender,
            @Arg(value = "kind", suggest = "kinds") Token kindToken,
            @Arg(value = "id", suggest = "all-toggle-ids") Token id
    ) {
        executeEnableDisable(sender, kindToken.value(), id.value(), false);
    }

    private void executeEnableDisable(CommandSender sender, String kindRaw, String id, boolean enabled) {
        TargetKind kind;
        try {
            kind = parseTargetKind(kindRaw);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        boolean exists = switch (kind) {
            case ADV -> engine.catalog().nodes().containsKey(id) || engine.catalog().tabs().containsKey(id);
            case CHL -> challenges.definition(id) != null || challenges.tier(id) != null;
            case QST -> quests.definition(id) != null || quests.category(id) != null || quests.pool(id) != null;
        };
        if (!exists) {
            messages.sendArgs(sender, "advancement.unknown-node");
            return;
        }
        switch (kind) {
            case ADV -> engine.setEnabledOverride(id, enabled);
            case CHL -> challenges.setEnabledOverride(id, enabled);
            case QST -> quests.setEnabledOverride(id, enabled);
        }
        messages.sendArgs(sender, enabled ? "admin.toggle-enabled" : "admin.toggle-disabled",
                "kind", kind.name().toLowerCase(Locale.ROOT), "id", id);
    }

    @Sub("admin item save")
    public void itemSave(CommandSender sender, @Arg("id") Token idToken) {
        String id = idToken.value();
        parent.self(sender, player -> {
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
        });
    }

    @Sub("admin item remove")
    public void itemRemove(CommandSender sender, @Arg(value = "id", suggest = "saved-items") Token idToken) {
        String id = idToken.value();
        savedItems.removeAsync(id).whenComplete((removed, err) -> {
            if (err != null) {
                messages.sendArgs(sender, "advancement.invalid-command");
            } else if (Boolean.TRUE.equals(removed)) {
                messages.sendArgs(sender, "advancement.item-removed", "id", id);
            } else {
                messages.sendArgs(sender, "advancement.item-not-found", "id", id);
            }
        });
    }

    @Sub("admin item list")
    public void itemList(CommandSender sender) {
        var ids = savedItems.ids();
        if (ids.isEmpty()) messages.sendArgs(sender, "advancement.saved-items-empty");
        else messages.sendArgs(sender, "advancement.saved-items", "items", String.join(", ", ids));
    }

    @Sub("admin reset")
    public void reset(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "tail", optional = true, greedy = true, suggest = "reset-tails") @Nullable String tailRaw
    ) {
        ParsedResetTail tail;
        try {
            tail = parseResetTail(tailRaw);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        parent.withResolvedPlayer(sender, target.value(), resolved -> {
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

    @Sub("admin reset-scope")
    public void resetScope(
            CommandSender sender,
            @Arg(value = "scope", suggest = "scope-types") Token scopeToken,
            @Arg(value = "subject", suggest = "players") Token subject,
            @Arg(value = "tail", optional = true, greedy = true, suggest = "reset-tails") @Nullable String tailRaw
    ) {
        ScopeType scope;
        String norm = scopeToken.value().trim().toLowerCase(Locale.ROOT);
        if ("island".equals(norm)) scope = ScopeType.ISLAND;
        else if ("team".equals(norm)) scope = ScopeType.TEAM;
        else {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        ParsedResetTail tail;
        try {
            tail = parseResetTail(tailRaw);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        parent.resolveScopeKeyAsync(scope, subject.value()).whenComplete((scopeKey, err) -> {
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
    }

    @Sub("admin reset-claims")
    public void resetClaims(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "nodeId", optional = true, suggest = "nodes") @Nullable Token nodeId
    ) {
        String id = nodeId == null || nodeId.value().isBlank() ? null : nodeId.value();
        parent.withResolvedPlayer(sender, target.value(), resolved -> {
            CompletableFuture<Void> future = id == null
                    ? CompletableFuture.allOf(
                            engine.resetClaims("PLAYER", resolved.uuid(), null),
                            engine.resetClaims("MILESTONE", resolved.uuid(), null))
                    : engine.resetClaims("PLAYER", resolved.uuid(), id);
            future.whenComplete((_, err) ->
                    messages.sendArgs(sender, err == null ? "admin.claims-reset" : "advancement.invalid-command"));
        });
    }

    @Sub("admin inspect")
    public void inspect(
            CommandSender sender,
            @Arg(value = "target", suggest = "players") Token target,
            @Arg(value = "kind", suggest = "kinds") Token kindToken,
            @Arg(value = "id", suggest = "all-ids") Token id
    ) {
        TargetKind kind;
        try {
            kind = parseTargetKind(kindToken.value());
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        parent.withResolvedPlayer(sender, target.value(), resolved ->
                executeInspect(sender, resolved.uuid(), kind, id.value()));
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

    @Sub("admin first-clear")
    public void firstClear(
            CommandSender sender,
            @Arg(value = "nodeId", suggest = "nodes") Token nodeIdToken,
            @Arg(value = "action", optional = true) @Nullable Token action
    ) {
        String nodeId = nodeIdToken.value();
        if (action != null && "clear".equalsIgnoreCase(action.value())) {
            engine.clearFirstClear(nodeId).whenComplete((cleared, err) -> {
                if (err != null) {
                    messages.sendArgs(sender, "advancement.invalid-command");
                } else if (Boolean.TRUE.equals(cleared)) {
                    messages.sendArgs(sender, "advancement.first-clear-cleared", "node", nodeId);
                } else {
                    messages.sendArgs(sender, "advancement.first-clear-none", "node", nodeId);
                }
            });
            return;
        }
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
    }

    @Sub("admin pool reroll")
    public void poolReroll(
            CommandSender sender,
            @Arg(value = "poolId", suggest = "pools") Token poolIdToken,
            @Arg(value = "target", optional = true, suggest = "pool-targets") @Nullable Token targetToken
    ) {
        String poolId = poolIdToken.value();
        String targetRaw = targetToken == null || targetToken.value().isBlank() ? "all" : targetToken.value();
        var pool = quests.pool(poolId);
        if (pool == null) {
            messages.sendArgs(sender, "quest.denied");
            return;
        }
        if ("all".equalsIgnoreCase(targetRaw) || pool.scope() == ScopeType.SERVER) {
            boolean ok = quests.rerollPool(poolId, null);
            messages.sendArgs(sender, ok ? "quest.rerolled" : "quest.denied", "pool", poolId);
            return;
        }
        parent.withResolvedPlayer(sender, targetRaw, resolved -> {
            Object scopeKey = parent.resolveScopeKeyForPlayer(pool.scope(), resolved.uuid());
            boolean ok = scopeKey != null && quests.rerollPool(poolId, scopeKey);
            messages.sendArgs(sender, ok ? "quest.rerolled" : "quest.denied", "pool", poolId);
        });
    }

    @Sub("admin open")
    public void adminOpen(
            CommandSender sender,
            @Arg(value = "player", suggest = "players") Token playerToken,
            @Arg(value = "view", suggest = "views") Token viewToken,
            @Arg(value = "group", optional = true, suggest = "all-groups") @Nullable Token groupToken
    ) {
        Player target = Bukkit.getPlayerExact(playerToken.value());
        if (target == null) {
            messages.sendArgs(sender, "advancement.player-unavailable");
            return;
        }
        String view = viewToken.value();
        String group = groupToken == null ? null : groupToken.value();
        scheduler.runHereOrForEntity(target, () -> ui.open(target, view, group), null);
        messages.sendArgs(sender, "admin.opened-for-player", "player", target.getName(), "view", view);
    }

    @Sub("admin trigger emit")
    public void triggerEmit(
            CommandSender sender,
            @Arg(value = "player", suggest = "players") Token playerToken,
            @Arg(value = "rest", greedy = true, suggest = "signals") String rest
    ) {
        ParsedTriggerEmit parsed;
        try {
            parsed = parseTriggerEmitArgs(rest);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
        }
        Player target = Bukkit.getPlayerExact(playerToken.value());
        if (target == null) {
            messages.sendArgs(sender, "advancement.player-unavailable");
            return;
        }
        scheduler.runHereOrForEntity(target, () -> {
            ExternalSignalChannel.emit(engine.triggers().bus(), target, parsed.signal(), parsed.variables());
            messages.sendArgs(sender, "advancement.signal-emitted", "signal", parsed.signal());
        }, null);
    }

    @Sub("admin state")
    public void state(
            CommandSender sender,
            @Arg(value = "mode", suggest = "state-modes") Token modeToken,
            @Arg(value = "rest", greedy = true, suggest = "state-scopes") String rest
    ) {
        var store = engine.triggers().state();
        if (store == null) {
            messages.sendArgs(sender, "advancement.state-unavailable");
            return;
        }
        ParsedStateCommand parsed;
        try {
            parsed = parseStateArgs(modeToken.value(), rest);
        } catch (IllegalArgumentException invalid) {
            messages.sendArgs(sender, "advancement.invalid-command");
            return;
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
    }

    @Sub("admin validate")
    public void validate(CommandSender sender) {
        scheduler.runAsync(() -> {
            ValidationReport report = reloader.validateAll();
            sendValidationReport(sender, report, false, null);
        });
    }

    @Sub("admin reload")
    public void reload(
            CommandSender sender,
            @Arg(value = "scope", optional = true, suggest = "reload-scopes") @Nullable Token scopeToken
    ) {
        ReloadScope scope = (scopeToken == null || scopeToken.value().isBlank())
                ? ReloadScope.ALL
                : ReloadScope.parse(scopeToken.value());
        scheduler.runAsync(() -> {
            ValidationReport report = reloader.reload(scope);
            sendValidationReport(sender, report, true, scope);
        });
    }

    @Sub("admin schema")
    public void schema(CommandSender sender) {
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
    }

    @Sub("admin studio-export")
    public void studioExport(CommandSender sender) {
        scheduler.runAsync(() -> {
            try {
                StudioManifestExporter.export(host, root, engine.triggers(), b -> {
                    savedItems.snapshot().forEach(b::addSavedItem);
                    b.addDialogIds(ui.dialogIds());
                    b.addMenuIds(ui.menuIds());
                    b.addDialogActions(ui.dialogActionIds());
                    b.putExtra("scopes", List.of("PLAYER", "ISLAND", "TEAM", "SERVER"));
                });
                messages.sendArgs(sender, "admin.studio-exported");
            } catch (Exception error) {
                host.getSLF4JLogger().warn("Failed to export Aether Studio manifest", error);
                messages.sendArgs(sender, "admin.studio-failed", "error",
                        error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
            }
        });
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
}
