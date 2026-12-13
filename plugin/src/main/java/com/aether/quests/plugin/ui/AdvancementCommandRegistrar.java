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

    record ResolvedPlayer(UUID uuid, String name, @Nullable Player online) {}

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
    private final AdvancementAdminCommands adminCommands;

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
        this.adminCommands = new AdvancementAdminCommands(
                this, host, engine, ui, messages, scheduler, root, savedItems, challenges, quests, reloader);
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
        return adminCommands.buildAdmin();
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

    CompletableFuture<@Nullable Object> resolveScopeKeyAsync(ScopeType scope, String rawSubject) {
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

    @Nullable Object resolveScopeKeyForPlayer(ScopeType scope, UUID playerId) {
        return switch (scope) {
            case SERVER -> ScopeRegistry.SERVER_SCOPE_KEY;
            case PLAYER -> playerId;
            case ISLAND, TEAM -> engine.triggers().scopes().resolveScopeKey(scope, playerId);
        };
    }

    int withResolvedPlayer(CommandSender sender, String targetRaw, Consumer<ResolvedPlayer> action) {
        resolvePlayerAsync(targetRaw).whenComplete((resolved, err) -> {
            if (err != null || resolved == null) {
                messages.sendArgs(sender, "advancement.player-unavailable");
                return;
            }
            action.accept(resolved);
        });
        return 1;
    }

    int self(CommandContext<CommandSourceStack> ctx, Consumer<Player> action) {
        if (ctx.getSource().getSender() instanceof Player player) {
            scheduler.runHereOrForEntity(player, () -> action.accept(player), null);
            return 1;
        }
        messages.sendArgs(ctx.getSource().getSender(), "advancement.player-required");
        return 0;
    }

    // ---------- Suggestion Helpers ----------

    CompletableFuture<Suggestions> suggestOnlinePlayers(SuggestionsBuilder builder) {
        return suggestStrings(Bukkit.getOnlinePlayers().stream().map(Player::getName).toList(), builder);
    }

    CompletableFuture<Suggestions> suggestGroupsForView(String view, SuggestionsBuilder builder) {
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

    CompletableFuture<Suggestions> suggestIdsForKind(String kindRaw, SuggestionsBuilder builder) {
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

    CompletableFuture<Suggestions> suggestToggleIdsForKind(String kindRaw, SuggestionsBuilder builder) {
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

    CompletableFuture<Suggestions> suggestGroupsForKind(String kindRaw, SuggestionsBuilder builder) {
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

    static CompletableFuture<Suggestions> suggestStrings(Collection<String> choices, SuggestionsBuilder builder) {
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

    static String string(CommandContext<CommandSourceStack> ctx, String key) {
        return ctx.getArgument(key, Object.class).toString();
    }

    static String format(double amount) {
        return amount == (long) amount ? Long.toString((long) amount) : Double.toString(amount);
    }

    static boolean isAdmin(CommandSourceStack source) {
        return source.getSender().hasPermission("aetherquests.admin");
    }
}
