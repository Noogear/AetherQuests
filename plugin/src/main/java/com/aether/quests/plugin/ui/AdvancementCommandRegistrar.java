package com.aether.quests.plugin.ui;

import com.aether.advancement.AdvancementEngine;
import com.aether.advancement.model.ResetOptions;
import com.aether.config.paper.MessageBundle;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.ProgressUiOpener;
import com.aether.quests.api.QuestService;
import com.aether.quests.api.ValidationReport;
import com.aether.quests.engine.ProgressModes;
import com.aether.quests.engine.ProgressStorage.Period;
import com.aether.quests.plugin.ProgressReloader;
import com.aether.quests.plugin.ReloadScope;
import com.aether.quests.plugin.SavedItems;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.text.TagArgs;
import com.aether.trigger.action.TriggerActionLibrary;
import com.aether.trigger.builtin.ExternalSignalChannel;
import com.aether.trigger.scope.ScopeRegistry;
import com.aether.trigger.scope.ScopeType;
import com.aether.trigger.state.ScopedStateStore;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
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
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public final class AdvancementCommandRegistrar {
    private static final DateTimeFormatter FIRST_CLEAR_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String SIGNAL_REGEX = "[a-zA-Z0-9_.:/-]{1,96}";

    // ---------- Pure Parser Models (unit-tested in CommandArgumentTest) ----------

    enum TargetKind { ADV, CHL, QST }
    enum GroupKind { TAB, TIER, CATEGORY }
    enum PinKind { CLEAR, ADV, CHL, QST, ADV_IMPLICIT }

    record ParsedPinRef(PinKind kind, String id) {}
    record ParsedSetAdd(@Nullable Integer objectiveIndex, double amount) {}
    record ParsedResetTail(@Nullable TargetKind kind, @Nullable String id, boolean includeClaims) {}
    record ScopeTarget(ScopeType scope, String rawSubject) {}
    record ParsedStateCommand(String mode, ScopeTarget scope, String key, @Nullable String value, long ttlMillis) {}
    record ParsedTriggerEmit(String signal, Map<String, String> variables) {}

    private record ResolvedPlayer(UUID uuid, String name, @Nullable Player online) {}

    private final JavaPlugin host;
    private final AdvancementEngine engine;
    private final AchievementUiHost ui;
    private final MessageBundle messages;
    private final AetherScheduler scheduler;
    private final Path root;
    private final SavedItems savedItems;
    private final ChallengeService challenges;
    private final QuestService quests;
    private final ProgressModes modes;
    private final ProgressReloader reloader;

    public AdvancementCommandRegistrar(
            JavaPlugin host,
            AdvancementEngine engine,
            AchievementUiHost ui,
            Path root,
            SavedItems savedItems,
            ProgressModes modes,
            ProgressReloader reloader
    ) {
        this.host = Objects.requireNonNull(host, "host");
        this.engine = Objects.requireNonNull(engine, "engine");
        this.ui = Objects.requireNonNull(ui, "ui");
        this.root = Objects.requireNonNull(root, "root");
        this.savedItems = Objects.requireNonNull(savedItems, "savedItems");
        this.modes = Objects.requireNonNull(modes, "modes");
        this.challenges = modes.challenges();
        this.quests = modes.quests();
        this.reloader = Objects.requireNonNull(reloader, "reloader");
        this.messages = Objects.requireNonNull(engine.messages(), "messages");
        this.scheduler = new AetherScheduler(host);
    }

    public void register() {
        host.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            event.registrar().register(buildRoot("aq").build());
            for (String alias : reloader.currentConfig().aliases()) {
                String clean = alias == null ? "" : alias.trim().toLowerCase(Locale.ROOT);
                if (clean.matches("[a-z0-9_-]+") && !clean.equals("aq")) {
                    event.registrar().register(buildRoot(clean).build());
                }
            }
        });
    }

    // ---------- Pure Static Parsers (Package-Private for Tests) ----------

    static ArgumentType<String> tokenArgument() {
        return new CustomArgumentType<String, String>() {
            @Override
            public String parse(StringReader reader) throws CommandSyntaxException {
                if (!reader.canRead()) {
                    throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.readerExpectedSymbol().createWithContext(reader, "token");
                }
                if (StringReader.isQuotedStringStart(reader.peek())) {
                    return reader.readString();
                }
                int start = reader.getCursor();
                while (reader.canRead() && !Character.isWhitespace(reader.peek())) {
                    reader.skip();
                }
                return reader.getString().substring(start, reader.getCursor());
            }

            @Override
            public ArgumentType<String> getNativeType() {
                return StringArgumentType.string();
            }
        };
    }

    static TargetKind parseTargetKind(String raw) {
        if (raw == null) throw new IllegalArgumentException("Missing target kind");
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "adv", "advancement", "achievement" -> TargetKind.ADV;
            case "chl", "challenge" -> TargetKind.CHL;
            case "qst", "quest" -> TargetKind.QST;
            default -> throw new IllegalArgumentException("Expected adv|chl|qst, got: " + raw);
        };
    }

    static GroupKind parseGroupKind(String raw) {
        if (raw == null) throw new IllegalArgumentException("Missing group kind");
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "tab" -> GroupKind.TAB;
            case "tier" -> GroupKind.TIER;
            case "category", "cat" -> GroupKind.CATEGORY;
            default -> throw new IllegalArgumentException("Expected tab|tier|category, got: " + raw);
        };
    }

    static ParsedPinRef parsePinRef(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Missing pin reference");
        String trimmed = raw.trim();
        if (trimmed.equalsIgnoreCase("clear")) {
            return new ParsedPinRef(PinKind.CLEAR, "");
        }
        if (trimmed.regionMatches(true, 0, "adv:", 0, 4)) {
            String id = trimmed.substring(4).trim();
            if (id.isEmpty()) throw new IllegalArgumentException("Missing advancement ID");
            return new ParsedPinRef(PinKind.ADV, id);
        }
        if (trimmed.regionMatches(true, 0, "chl:", 0, 4)) {
            String id = trimmed.substring(4).trim();
            if (id.isEmpty()) throw new IllegalArgumentException("Missing challenge ID");
            return new ParsedPinRef(PinKind.CHL, id);
        }
        if (trimmed.regionMatches(true, 0, "qst:", 0, 4)) {
            String id = trimmed.substring(4).trim();
            if (id.isEmpty()) throw new IllegalArgumentException("Missing quest ID");
            return new ParsedPinRef(PinKind.QST, id);
        }
        return new ParsedPinRef(PinKind.ADV_IMPLICIT, trimmed);
    }

    static ParsedSetAdd parseSetAddArgs(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Missing amount");
        String[] parts = raw.trim().split("\\s+");
        if (parts.length == 1) {
            double amount = parseFiniteDouble(parts[0]);
            return new ParsedSetAdd(null, amount);
        }
        if (parts.length == 2) {
            int idx;
            try {
                idx = Integer.parseInt(parts[0]);
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException("Invalid objectiveIndex: " + parts[0]);
            }
            if (idx < 0) throw new IllegalArgumentException("objectiveIndex must be >= 0");
            double amount = parseFiniteDouble(parts[1]);
            return new ParsedSetAdd(idx, amount);
        }
        throw new IllegalArgumentException("Expected [objectiveIndex] <amount>");
    }

    static ParsedResetTail parseResetTail(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return new ParsedResetTail(null, null, false);
        }
        List<String> tokens = tokenize(raw);
        boolean includeClaims = false;
        var remaining = new ArrayList<String>(tokens.size());
        for (String token : tokens) {
            if ("--include-claims".equalsIgnoreCase(token)) {
                if (includeClaims) throw new IllegalArgumentException("Duplicate --include-claims");
                includeClaims = true;
            } else {
                remaining.add(token);
            }
        }
        if (remaining.isEmpty()) {
            return new ParsedResetTail(null, null, includeClaims);
        }
        if (remaining.size() == 2) {
            TargetKind kind = parseTargetKind(remaining.get(0));
            String id = remaining.get(1);
            if (id.isBlank()) throw new IllegalArgumentException("Missing ID");
            return new ParsedResetTail(kind, id, includeClaims);
        }
        throw new IllegalArgumentException("Expected [<adv|chl|qst> <id>] [--include-claims]");
    }

    static ScopeTarget parseScopeTarget(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Missing scope target");
        String trimmed = raw.trim();
        if (trimmed.equalsIgnoreCase("server") || trimmed.equalsIgnoreCase("server:global")) {
            return new ScopeTarget(ScopeType.SERVER, ScopeRegistry.SERVER_SCOPE_KEY);
        }
        int colon = trimmed.indexOf(':');
        if (colon <= 0) {
            return new ScopeTarget(ScopeType.PLAYER, trimmed);
        }
        String prefix = trimmed.substring(0, colon).toLowerCase(Locale.ROOT);
        String subject = trimmed.substring(colon + 1).trim();
        if (subject.isEmpty()) {
            throw new IllegalArgumentException("Missing subject after " + prefix + ":");
        }
        return switch (prefix) {
            case "player" -> new ScopeTarget(ScopeType.PLAYER, subject);
            case "island" -> new ScopeTarget(ScopeType.ISLAND, subject);
            case "team" -> new ScopeTarget(ScopeType.TEAM, subject);
            case "server" -> {
                if (!ScopeRegistry.SERVER_SCOPE_KEY.equalsIgnoreCase(subject)) {
                    throw new IllegalArgumentException("Server scope subject must be global");
                }
                yield new ScopeTarget(ScopeType.SERVER, ScopeRegistry.SERVER_SCOPE_KEY);
            }
            default -> throw new IllegalArgumentException("Unknown scope prefix: " + prefix);
        };
    }

    static ParsedStateCommand parseStateArgs(String mode, String raw) {
        String normMode = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
        if (!normMode.equals("get") && !normMode.equals("set") && !normMode.equals("add") && !normMode.equals("clear")) {
            throw new IllegalArgumentException("Invalid state mode: " + mode);
        }
        List<String> tokens = tokenize(raw);
        if (normMode.equals("get") || normMode.equals("clear")) {
            if (tokens.size() != 2) {
                throw new IllegalArgumentException("Expected <scope> <key>");
            }
            return new ParsedStateCommand(normMode, parseScopeTarget(tokens.get(0)), tokens.get(1), null, 0L);
        }
        if (tokens.size() < 3 || tokens.size() > 4) {
            throw new IllegalArgumentException("Expected <scope> <key> <value> [ttl]");
        }
        ScopeTarget scope = parseScopeTarget(tokens.get(0));
        String key = tokens.get(1);
        String value = tokens.get(2);
        if (normMode.equals("add")) {
            parseFiniteDouble(value);
        }
        long ttl = tokens.size() == 4 ? TriggerActionLibrary.ttlMillis(tokens.get(3)) : 0L;
        return new ParsedStateCommand(normMode, scope, key, value, ttl);
    }

    static ParsedTriggerEmit parseTriggerEmitArgs(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Missing signal");
        }
        String trimmed = raw.trim();
        int space = -1;
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                space = i;
                break;
            }
        }
        String signal = space < 0 ? trimmed : trimmed.substring(0, space);
        if (!signal.matches(SIGNAL_REGEX)) {
            throw new IllegalArgumentException("Invalid signal ID: " + signal);
        }
        String rest = space < 0 ? "" : trimmed.substring(space + 1).trim();
        Map<String, String> vars = rest.isEmpty() ? Map.of() : TriggerActionLibrary.signalVariables(rest);
        return new ParsedTriggerEmit(signal, vars);
    }

    private static List<String> tokenize(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        var out = new ArrayList<String>();
        int i = 0;
        int len = raw.length();
        while (i < len) {
            while (i < len && Character.isWhitespace(raw.charAt(i))) i++;
            if (i >= len) break;
            char c = raw.charAt(i);
            if (c == '"' || c == '\'') {
                char quote = c;
                i++;
                var sb = new StringBuilder();
                boolean closed = false;
                while (i < len) {
                    char ch = raw.charAt(i++);
                    if (ch == '\\' && i < len) {
                        sb.append(raw.charAt(i++));
                    } else if (ch == quote) {
                        closed = true;
                        break;
                    } else {
                        sb.append(ch);
                    }
                }
                if (!closed) throw new IllegalArgumentException("Unterminated quoted argument");
                out.add(sb.toString());
            } else {
                int start = i;
                while (i < len && !Character.isWhitespace(raw.charAt(i))) i++;
                out.add(raw.substring(start, i));
            }
        }
        return out;
    }

    private static double parseFiniteDouble(String raw) {
        double value;
        try {
            value = Double.parseDouble(raw);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("Expected number, got: " + raw);
        }
        if (!Double.isFinite(value)) throw new IllegalArgumentException("Expected finite number");
        return value;
    }

    // ---------- Command Tree Construction ----------

    private LiteralArgumentBuilder<CommandSourceStack> buildRoot(String label) {
        return Commands.literal(label)
                .executes(ctx -> self(ctx, ui::open))
                .then(buildOpen())
                .then(Commands.literal("claim-all").executes(ctx -> self(ctx, ui::claimAllCombined)))
                .then(buildSubmit())
                .then(buildQuest())
                .then(buildPin())
                .then(buildToggle())
                .then(buildTop())
                .then(buildStats())
                .then(buildAdmin());
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildOpen() {
        var open = Commands.literal("open").executes(ctx -> self(ctx, ui::open));
        List<String> views = List.of("overview", "achievements", "challenges", "quests", "daily", "claim-box", "leaderboard");
        for (String view : views) {
            var viewNode = Commands.literal(view)
                    .executes(ctx -> self(ctx, player -> ui.open(player, view, null)));
            if (view.equals("achievements") || view.equals("challenges") || view.equals("quests") || view.equals("daily")) {
                viewNode.then(Commands.argument("group", tokenArgument())
                        .suggests((_, builder) -> suggestGroupsForView(view, builder))
                        .executes(ctx -> self(ctx, player -> ui.open(player, view, string(ctx, "group")))));
            }
            open.then(viewNode);
        }
        return open;
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildSubmit() {
        return Commands.literal("submit")
                .then(Commands.argument("id", tokenArgument())
                        .suggests((_, builder) -> suggestStrings(
                                challenges.definitions().stream().map(ChallengeService.Definition::id).toList(), builder))
                        .executes(ctx -> executeSubmit(ctx, 1))
                        .then(Commands.argument("times", tokenArgument())
                                .suggests((_, builder) -> suggestStrings(List.of("1", "5", "10", "max"), builder))
                                .executes(ctx -> {
                                    String raw = string(ctx, "times").trim();
                                    if ("max".equalsIgnoreCase(raw)) return executeSubmit(ctx, 0);
                                    try {
                                        int count = Integer.parseInt(raw);
                                        if (count < 1) throw new NumberFormatException();
                                        return executeSubmit(ctx, count);
                                    } catch (NumberFormatException error) {
                                        messages.sendArgs(ctx.getSource().getSender(), "advancement.invalid-command");
                                        return 0;
                                    }
                                })));
    }

    private int executeSubmit(CommandContext<CommandSourceStack> ctx, int times) {
        String id = string(ctx, "id");
        return self(ctx, player -> ui.sendChallengeSubmitFeedback(player, challenges.submit(player, id, times)));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildQuest() {
        var suggestQuests = (com.mojang.brigadier.suggestion.SuggestionProvider<CommandSourceStack>) (_, builder) ->
                suggestStrings(quests.definitions().stream().map(QuestService.Definition::id).toList(), builder);
        return Commands.literal("quest")
                .then(Commands.literal("start")
                        .then(Commands.argument("id", tokenArgument()).suggests(suggestQuests)
                                .executes(ctx -> self(ctx, player -> {
                                    boolean ok = quests.start(player, string(ctx, "id"));
                                    messages.sendArgs(player, ok ? "quest.started" : "quest.denied");
                                }))))
                .then(Commands.literal("cancel")
                        .then(Commands.argument("id", tokenArgument()).suggests(suggestQuests)
                                .executes(ctx -> self(ctx, player -> {
                                    boolean ok = quests.cancel(player, string(ctx, "id"));
                                    messages.sendArgs(player, ok ? "quest.cancelled" : "quest.denied");
                                }))));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildPin() {
        return Commands.literal("pin")
                .then(Commands.argument("ref", StringArgumentType.greedyString())
                        .suggests((_, builder) -> {
                            var choices = new ArrayList<String>();
                            choices.add("clear");
                            for (String id : engine.catalog().nodes().keySet()) choices.add("adv:" + id);
                            for (var def : challenges.definitions()) choices.add("chl:" + def.id());
                            for (var def : quests.definitions()) choices.add("qst:" + def.id());
                            return suggestStrings(choices, builder);
                        })
                        .executes(ctx -> self(ctx, player -> {
                            ParsedPinRef parsed;
                            try {
                                parsed = parsePinRef(string(ctx, "ref"));
                            } catch (IllegalArgumentException invalid) {
                                messages.sendArgs(player, "advancement.invalid-command");
                                return;
                            }
                            switch (parsed.kind()) {
                                case CLEAR -> {
                                    engine.setPinnedRef(player, null);
                                    messages.sendArgs(player, "advancement.unpinned");
                                }
                                case ADV, ADV_IMPLICIT -> {
                                    boolean ok = engine.catalog().nodes().containsKey(parsed.id())
                                            && engine.setPinnedRef(player, "adv:" + parsed.id());
                                    messages.sendArgs(player, ok ? "advancement.pinned" : "advancement.unknown-node");
                                }
                                case CHL -> {
                                    boolean ok = challenges.definition(parsed.id()) != null
                                            && engine.setPinnedRef(player, "chl:" + parsed.id());
                                    messages.sendArgs(player, ok ? "advancement.pinned" : "challenge.unknown");
                                }
                                case QST -> {
                                    boolean ok = quests.definition(parsed.id()) != null
                                            && engine.setPinnedRef(player, "qst:" + parsed.id());
                                    messages.sendArgs(player, ok ? "advancement.pinned" : "quest.unknown");
                                }
                            }
                        })));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildToggle() {
        return Commands.literal("toggle")
                .then(Commands.literal("toast").executes(ctx -> self(ctx, player -> {
                    boolean muted = engine.setToastMuted(player, !engine.isToastMuted(player.getUniqueId()));
                    messages.sendArgs(player, muted ? "advancement.toast-muted" : "advancement.toast-enabled");
                })))
                .then(Commands.literal("hud").executes(ctx -> self(ctx, player -> {
                    boolean muted = !modes.isHudMuted(player.getUniqueId());
                    modes.setHudMuted(player, muted);
                    messages.sendArgs(player, muted ? "hud.muted" : "hud.enabled");
                })));
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildTop() {
        var top = Commands.literal("top").executes(ctx -> {
            if (ctx.getSource().getSender() instanceof Player player) {
                scheduler.runHereOrForEntity(player, () -> ui.openTop(player), null);
                return 1;
            }
            return printRanking(ctx.getSource().getSender(), Period.ALL, ScopeType.PLAYER);
        });
        for (Period period : Period.values()) {
            var node = Commands.literal(period.name().toLowerCase(Locale.ROOT))
                    .executes(ctx -> printRanking(ctx.getSource().getSender(), period, ScopeType.PLAYER));
            for (ScopeType scope : List.of(ScopeType.PLAYER, ScopeType.ISLAND)) {
                node.then(Commands.literal(scope.name().toLowerCase(Locale.ROOT))
                        .executes(ctx -> printRanking(ctx.getSource().getSender(), period, scope)));
            }
            top.then(node);
        }
        return top;
    }

    private int printRanking(CommandSender sender, Period period, ScopeType scope) {
        var rows = modes.top(period, scope, 10);
        if (!rows.isEmpty()) {
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                messages.sendArgs(sender, "progress.rank", "rank", i + 1, "name", row.displayName(), "points", row.points());
            }
            return 1;
        }
        if (period == Period.ALL) {
            if (scope == ScopeType.PLAYER) {
                var advTop = engine.top();
                if (!advTop.isEmpty()) {
                    for (int i = 0; i < Math.min(10, advTop.size()); i++) {
                        var p = advTop.get(i);
                        String name = p.name().isBlank() ? p.player().toString() : p.name();
                        messages.sendArgs(sender, "progress.rank", "rank", i + 1, "name", name, "points", p.points());
                    }
                    return 1;
                }
            } else if (scope == ScopeType.ISLAND) {
                var teamTop = engine.teamTop(ScopeType.ISLAND);
                if (!teamTop.isEmpty()) {
                    for (int i = 0; i < Math.min(10, teamTop.size()); i++) {
                        var t = teamTop.get(i);
                        String name = t.displayName().isBlank() ? t.scopeKey().toString() : t.displayName();
                        messages.sendArgs(sender, "progress.rank", "rank", i + 1, "name", name, "points", t.points());
                    }
                    return 1;
                }
            }
        }
        messages.sendArgs(sender, "progress.empty-ranking");
        return 1;
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildStats() {
        return Commands.literal("stats")
                .executes(ctx -> self(ctx, player -> sendStats(player, player.getUniqueId(), player.getName())))
                .then(Commands.argument("player", tokenArgument())
                        .suggests((_, builder) -> suggestOnlinePlayers(builder))
                        .executes(ctx -> withResolvedPlayer(ctx.getSource().getSender(), string(ctx, "player"),
                                resolved -> sendStats(ctx.getSource().getSender(), resolved.uuid(), resolved.name()))));
    }

    private void sendStats(CommandSender sender, UUID targetId, String name) {
        var advSnap = engine.snapshot(targetId);
        var stats = advSnap.global();
        int advCompleted = stats.completed();
        int advTotal = stats.total();
        int advPoints = stats.points();
        int advUnclaimed = stats.unclaimed();
        if (advTotal == 0) {
            var nodes = engine.nodes(targetId);
            for (var v : nodes) {
                if (!engine.isEnabled(v.node())) continue;
                advTotal++;
                if (v.done()) {
                    advCompleted++;
                    advPoints += v.node().points();
                }
                if (v.pending()) advUnclaimed++;
            }
        }
        int chlCompleted = 0;
        int chlTotal = 0;
        for (var def : challenges.definitions()) {
            if (!challenges.isEnabled(def)) continue;
            chlTotal++;
            var cv = challenges.view(targetId, def.id());
            if (cv != null && cv.completions() > 0) chlCompleted++;
        }
        int qstActive = quests.activeCount(targetId);
        int qstLimit = quests.questLimit(targetId, null);
        int qstCompleted = quests.completedCount(targetId);
        int boxCount = modes.pendingClaimCount(targetId);

        messages.sendArgs(sender, "progress.stats-header", "name", name);
        messages.sendArgs(sender, "progress.stats-adv",
                "completed", advCompleted, "total", advTotal, "points", advPoints, "unclaimed", advUnclaimed);
        messages.sendArgs(sender, "progress.stats-chl", "completed", chlCompleted, "total", chlTotal);
        messages.sendArgs(sender, "progress.stats-qst", "active", qstActive, "limit", qstLimit, "completed", qstCompleted);
        messages.sendArgs(sender, "progress.stats-box", "count", boxCount);
    }

    // ---------- Admin Command Subtree ----------

    private LiteralArgumentBuilder<CommandSourceStack> buildAdmin() {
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
                        .suggests((_, b) -> suggestOnlinePlayers(b))
                        .then(Commands.argument("kind", tokenArgument())
                                .suggests((_, b) -> suggestStrings(List.of("adv", "chl", "qst"), b))
                                .then(Commands.argument("id", tokenArgument())
                                        .suggests((ctx, b) -> suggestIdsForKind(string(ctx, "kind"), b))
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
                                            return withResolvedPlayer(sender, string(ctx, "target"), resolved -> {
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
                        .suggests((_, b) -> suggestOnlinePlayers(b))
                        .then(Commands.argument("kind", tokenArgument())
                                .suggests((_, b) -> suggestStrings(List.of("adv", "chl", "qst"), b))
                                .then(Commands.argument("id", tokenArgument())
                                        .suggests((ctx, b) -> suggestIdsForKind(string(ctx, "kind"), b))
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
                                                    return withResolvedPlayer(sender, string(ctx, "target"), resolved -> {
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
                        .suggests((_, b) -> suggestOnlinePlayers(b))
                        .then(Commands.argument("groupKind", tokenArgument())
                                .suggests((_, b) -> suggestStrings(List.of("tab", "tier", "category"), b))
                                .then(Commands.argument("groupId", tokenArgument())
                                        .suggests((ctx, b) -> suggestGroupsForKind(string(ctx, "groupKind"), b))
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
                                            return withResolvedPlayer(sender, string(ctx, "target"), resolved ->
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
                        Object scopeKey = resolveScopeKeyForPlayer(def.scope(), targetId);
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
                        Object scopeKey = resolveScopeKeyForPlayer(def.scope(), targetId);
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
                                .suggests((ctx, b) -> suggestToggleIdsForKind(string(ctx, "kind"), b))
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
                                .executes(ctx -> self(ctx, player -> {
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
                        .suggests((_, b) -> suggestOnlinePlayers(b))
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
        return withResolvedPlayer(sender, targetRaw, resolved -> {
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
                    Object key = def == null ? null : resolveScopeKeyForPlayer(def.scope(), id);
                    yield key == null ? null : challenges.resetScope(def.scope(), key, entryId);
                }
                case QST -> {
                    var def = quests.definition(entryId);
                    Object key = def == null ? null : resolveScopeKeyForPlayer(def.scope(), id);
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
                            .suggests((_, b) -> suggestOnlinePlayers(b))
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
        resolveScopeKeyAsync(scope, subject).whenComplete((scopeKey, err) -> {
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
                        .suggests((_, b) -> suggestOnlinePlayers(b))
                        .executes(ctx -> executeResetClaims(ctx.getSource().getSender(), string(ctx, "target"), null))
                        .then(Commands.argument("nodeId", tokenArgument())
                                .suggests((_, b) -> suggestStrings(engine.catalog().nodes().keySet(), b))
                                .executes(ctx -> executeResetClaims(ctx.getSource().getSender(), string(ctx, "target"), string(ctx, "nodeId")))));
    }

    private int executeResetClaims(CommandSender sender, String targetRaw, @Nullable String nodeId) {
        return withResolvedPlayer(sender, targetRaw, resolved -> {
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
                        .suggests((_, b) -> suggestOnlinePlayers(b))
                        .then(Commands.argument("kind", tokenArgument())
                                .suggests((_, b) -> suggestStrings(List.of("adv", "chl", "qst"), b))
                                .then(Commands.argument("id", tokenArgument())
                                        .suggests((ctx, b) -> suggestIdsForKind(string(ctx, "kind"), b))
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
                                            return withResolvedPlayer(sender, string(ctx, "target"), resolved ->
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
        return withResolvedPlayer(sender, targetRaw, resolved -> {
            Object scopeKey = resolveScopeKeyForPlayer(pool.scope(), resolved.uuid());
            boolean ok = scopeKey != null && quests.rerollPool(poolId, scopeKey);
            messages.sendArgs(sender, ok ? "quest.rerolled" : "quest.denied", "pool", poolId);
        });
    }

    private LiteralArgumentBuilder<CommandSourceStack> buildAdminOpen() {
        List<String> views = List.of("overview", "achievements", "challenges", "quests", "daily", "claim-box", "leaderboard");
        return Commands.literal("open")
                .then(Commands.argument("player", tokenArgument())
                        .suggests((_, b) -> suggestOnlinePlayers(b))
                        .then(Commands.argument("view", tokenArgument())
                                .suggests((_, b) -> suggestStrings(views, b))
                                .executes(ctx -> executeAdminOpen(ctx, null))
                                .then(Commands.argument("group", tokenArgument())
                                        .suggests((ctx, b) -> suggestGroupsForView(string(ctx, "view"), b))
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
                                .suggests((_, b) -> suggestOnlinePlayers(b))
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
        resolveScopeKeyAsync(parsed.scope().scope(), parsed.scope().rawSubject()).whenComplete((scopeKey, err) -> {
            if (err != null || scopeKey == null) {
                messages.sendArgs(sender, "advancement.invalid-command");
                return;
            }
            // Execute state store I/O off region thread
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

    // ---------- Player & Scope Resolution (Non-Blocking) ----------

    private CompletableFuture<@Nullable ResolvedPlayer> resolvePlayerAsync(String raw) {
        if (raw == null || raw.isBlank()) return CompletableFuture.completedFuture(null);
        String trimmed = raw.trim();
        Player online = Bukkit.getPlayerExact(trimmed);
        if (online != null) {
            return CompletableFuture.completedFuture(new ResolvedPlayer(online.getUniqueId(), online.getName(), online));
        }
        UUID parsedUuid = tryParseUuid(trimmed);
        if (parsedUuid != null) {
            Player byId = Bukkit.getPlayer(parsedUuid);
            if (byId != null) {
                return CompletableFuture.completedFuture(new ResolvedPlayer(byId.getUniqueId(), byId.getName(), byId));
            }
            OfflinePlayer cached = Bukkit.getOfflinePlayer(parsedUuid);
            String name = cached.getName() != null ? cached.getName() : parsedUuid.toString();
            return CompletableFuture.completedFuture(new ResolvedPlayer(parsedUuid, name, null));
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(trimmed);
        if (cached != null) {
            String name = cached.getName() != null ? cached.getName() : trimmed;
            return CompletableFuture.completedFuture(new ResolvedPlayer(cached.getUniqueId(), name, cached.getPlayer()));
        }
        var future = new CompletableFuture<@Nullable ResolvedPlayer>();
        scheduler.runAsync(() -> {
            try {
                OfflinePlayer offline = Bukkit.getOfflinePlayer(trimmed);
                if (!offline.hasPlayedBefore() && !offline.isOnline()) {
                    future.complete(null);
                } else {
                    String name = offline.getName() != null ? offline.getName() : trimmed;
                    future.complete(new ResolvedPlayer(offline.getUniqueId(), name, offline.getPlayer()));
                }
            } catch (RuntimeException ex) {
                future.completeExceptionally(ex);
            }
        });
        return future;
    }

    private CompletableFuture<@Nullable Object> resolveScopeKeyAsync(ScopeType scope, String rawSubject) {
        if (scope == ScopeType.SERVER) {
            return CompletableFuture.completedFuture(ScopeRegistry.SERVER_SCOPE_KEY);
        }
        if (scope == ScopeType.PLAYER) {
            return resolvePlayerAsync(rawSubject).thenApply(resolved -> resolved == null ? null : resolved.uuid());
        }
        // ISLAND / TEAM: try resolving via player first (online/UUID/cached), else parse directly as scope key
        Player online = Bukkit.getPlayerExact(rawSubject);
        if (online != null) {
            Object key = engine.triggers().scopes().resolveScopeKey(scope, online.getUniqueId());
            if (key != null) return CompletableFuture.completedFuture(key);
        }
        UUID uuid = tryParseUuid(rawSubject);
        if (uuid != null) {
            Object viaPlayer = engine.triggers().scopes().resolveScopeKey(scope, uuid);
            return CompletableFuture.completedFuture(viaPlayer != null ? viaPlayer : uuid);
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(rawSubject);
        if (cached != null) {
            Object key = engine.triggers().scopes().resolveScopeKey(scope, cached.getUniqueId());
            if (key != null) return CompletableFuture.completedFuture(key);
        }
        try {
            return CompletableFuture.completedFuture(ScopedStateStore.parseScopeKey(scope, rawSubject));
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.completedFuture(null);
        }
    }

    private @Nullable Object resolveScopeKeyForPlayer(ScopeType scope, UUID playerId) {
        return switch (scope) {
            case SERVER -> ScopeRegistry.SERVER_SCOPE_KEY;
            case PLAYER -> playerId;
            case ISLAND, TEAM -> engine.triggers().scopes().resolveScopeKey(scope, playerId);
        };
    }

    private int withResolvedPlayer(CommandSender sender, String targetRaw, Consumer<ResolvedPlayer> action) {
        resolvePlayerAsync(targetRaw).whenComplete((resolved, err) -> {
            if (err != null || resolved == null) {
                messages.sendArgs(sender, "advancement.player-unavailable");
                return;
            }
            action.accept(resolved);
        });
        return 1;
    }

    private int self(CommandContext<CommandSourceStack> ctx, Consumer<Player> action) {
        if (ctx.getSource().getSender() instanceof Player player) {
            scheduler.runHereOrForEntity(player, () -> action.accept(player), null);
            return 1;
        }
        messages.sendArgs(ctx.getSource().getSender(), "advancement.player-required");
        return 0;
    }

    // ---------- Suggestion Helpers ----------

    private CompletableFuture<Suggestions> suggestOnlinePlayers(SuggestionsBuilder builder) {
        return suggestStrings(Bukkit.getOnlinePlayers().stream().map(Player::getName).toList(), builder);
    }

    private CompletableFuture<Suggestions> suggestGroupsForView(String view, SuggestionsBuilder builder) {
        String norm = view.toLowerCase(Locale.ROOT).replace('-', '_');
        return switch (norm) {
            case ProgressUiOpener.VIEW_ACHIEVEMENTS -> suggestStrings(engine.catalog().tabs().keySet(), builder);
            case ProgressUiOpener.VIEW_CHALLENGES -> suggestStrings(
                    challenges.tiers().stream().map(ChallengeService.Tier::id).toList(), builder);
            case ProgressUiOpener.VIEW_QUESTS -> suggestStrings(
                    quests.categories().stream().map(QuestService.Category::id).toList(), builder);
            case ProgressUiOpener.VIEW_DAILY -> suggestStrings(
                    quests.pools().stream().map(QuestService.Pool::id).toList(), builder);
            default -> builder.buildFuture();
        };
    }

    private CompletableFuture<Suggestions> suggestIdsForKind(String kindRaw, SuggestionsBuilder builder) {
        TargetKind kind;
        try {
            kind = parseTargetKind(kindRaw);
        } catch (IllegalArgumentException ignored) {
            return builder.buildFuture();
        }
        return switch (kind) {
            case ADV -> suggestStrings(engine.catalog().nodes().keySet(), builder);
            case CHL -> suggestStrings(challenges.definitions().stream().map(ChallengeService.Definition::id).toList(), builder);
            case QST -> suggestStrings(quests.definitions().stream().map(QuestService.Definition::id).toList(), builder);
        };
    }

    private CompletableFuture<Suggestions> suggestToggleIdsForKind(String kindRaw, SuggestionsBuilder builder) {
        TargetKind kind;
        try {
            kind = parseTargetKind(kindRaw);
        } catch (IllegalArgumentException ignored) {
            return builder.buildFuture();
        }
        var out = new ArrayList<String>();
        switch (kind) {
            case ADV -> {
                out.addAll(engine.catalog().nodes().keySet());
                out.addAll(engine.catalog().tabs().keySet());
            }
            case CHL -> {
                challenges.definitions().forEach(d -> out.add(d.id()));
                challenges.tiers().forEach(t -> out.add(t.id()));
            }
            case QST -> {
                quests.definitions().forEach(d -> out.add(d.id()));
                quests.categories().forEach(c -> out.add(c.id()));
                quests.pools().forEach(p -> out.add(p.id()));
            }
        }
        return suggestStrings(out, builder);
    }

    private CompletableFuture<Suggestions> suggestGroupsForKind(String kindRaw, SuggestionsBuilder builder) {
        GroupKind kind;
        try {
            kind = parseGroupKind(kindRaw);
        } catch (IllegalArgumentException ignored) {
            return builder.buildFuture();
        }
        return switch (kind) {
            case TAB -> suggestStrings(engine.catalog().tabs().keySet(), builder);
            case TIER -> suggestStrings(challenges.tiers().stream().map(ChallengeService.Tier::id).toList(), builder);
            case CATEGORY -> suggestStrings(quests.categories().stream().map(QuestService.Category::id).toList(), builder);
        };
    }

    private static CompletableFuture<Suggestions> suggestStrings(Collection<String> choices, SuggestionsBuilder builder) {
        String remaining = builder.getRemainingLowerCase();
        for (String choice : choices) {
            if (choice != null && choice.toLowerCase(Locale.ROOT).startsWith(remaining)) {
                builder.suggest(choice);
            }
        }
        return builder.buildFuture();
    }

    private static @Nullable UUID tryParseUuid(String raw) {
        if (raw.length() != 36) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String string(CommandContext<CommandSourceStack> ctx, String key) {
        return ctx.getArgument(key, Object.class).toString();
    }

    private static String format(double amount) {
        return amount == (long) amount ? Long.toString((long) amount) : Double.toString(amount);
    }

    private static boolean isAdmin(CommandSourceStack source) {
        return source.getSender().hasPermission("aetherquests.admin");
    }
}
