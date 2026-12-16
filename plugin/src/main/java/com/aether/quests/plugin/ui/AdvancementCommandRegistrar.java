package com.aether.quests.plugin.ui;

import com.aether.advancement.AdvancementEngine;
import com.aether.command.AetherCommands;
import com.aether.command.annotation.Arg;
import com.aether.command.annotation.Sub;
import com.aether.command.argument.ArgumentTypeAdapter;
import com.aether.command.argument.SuggestionSource;
import com.aether.config.paper.MessageBundle;
import com.aether.quests.api.ChallengeService;
import com.aether.quests.api.ProgressUiOpener;
import com.aether.quests.api.QuestService;
import com.aether.quests.engine.ProgressModes;
import com.aether.quests.engine.ProgressStorage.Period;
import com.aether.quests.plugin.ProgressReloader;
import com.aether.quests.plugin.SavedItems;
import com.aether.runtime.PlayerIdentityCache;
import com.aether.runtime.scheduler.AetherScheduler;
import com.aether.trigger.action.TriggerActionLibrary;
import com.aether.trigger.scope.ScopeRegistry;
import com.aether.trigger.scope.ScopeType;
import com.aether.trigger.state.ScopedStateStore;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.papermc.paper.command.brigadier.argument.CustomArgumentType;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Declarative {@link AetherCommands} registration for {@code /aq} and configured aliases.
 */
public final class AdvancementCommandRegistrar {
    private static final String OWNER = "aetherquests";
    private static final String SIGNAL_REGEX = "[a-zA-Z0-9_.:/-]{1,96}";

    // ---------- Pure Parser Models (unit-tested in CommandArgumentTest) ----------

    enum TargetKind { ADV, CHL, QST }
    enum GroupKind { TAB, TIER, CATEGORY }
    enum PinKind { CLEAR, ADV, CHL, QST, ADV_IMPLICIT }

    record Token(String value) {}
    record ParsedPinRef(PinKind kind, String id) {}
    record ParsedSubmit(@Nullable TargetKind kind, String id, int times) {}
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
    private final PlayerIdentityCache identityCache;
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
        this.modes = Objects.requireNonNull(modes, "modes");
        this.challenges = modes.challenges();
        this.quests = modes.quests();
        this.reloader = Objects.requireNonNull(reloader, "reloader");
        this.messages = Objects.requireNonNull(engine.messages(), "messages");
        this.scheduler = new AetherScheduler(host);
        this.identityCache = PlayerIdentityCache.sharedOrLocal(host);
        this.adminCommands = new AdvancementAdminCommands(
                this, host, engine, ui, messages, scheduler, root, savedItems, challenges, quests, reloader);
    }

    public void register() {
        List<String> aliases = new ArrayList<>();
        for (String alias : reloader.currentConfig().aliases()) {
            String clean = alias == null ? "" : alias.trim().toLowerCase(Locale.ROOT);
            if (clean.matches("[a-z0-9_-]+") && !clean.equals("aq")) {
                aliases.add(clean);
            }
        }
        AetherCommands commands = AetherCommands.create(host);
        commands.types().register(Token.class, ArgumentTypeAdapter.nativeType(
                tokenArgument(),
                (ctx, name) -> new Token(ctx.getArgument(name, String.class)),
                null
        ));
        registerSuggesters(commands);
        commands.defineRootSlot("aq", "aq", aliases, "AetherQuests progress commands", null, false, 8, OWNER, Map.of());
        commands.attachToSlot("aq", OWNER, new PlayerCommands());
        commands.attachToSlot("aq", OWNER, adminCommands);
        commands.attachToLifecycle();
    }

    private void registerSuggesters(AetherCommands commands) {
        commands.registerSuggester(OWNER, "players", SuggestionSource.strings(_ ->
                Bukkit.getOnlinePlayers().stream().map(Player::getName).toList()));
        commands.registerSuggester(OWNER, "views", SuggestionSource.staticStrings(
                "overview", "achievements", "challenges", "quests", "daily", "claim-box", "leaderboard"));
        commands.registerSuggester(OWNER, "submit-refs", SuggestionSource.strings(_ -> {
            var choices = new ArrayList<String>();
            for (var def : challenges.definitions()) choices.add("chl:" + def.id());
            for (var def : quests.definitions()) choices.add("qst:" + def.id());
            for (String id : engine.catalog().nodes().keySet()) choices.add("adv:" + id);
            return choices;
        }));
        commands.registerSuggester(OWNER, "challenges", SuggestionSource.strings(_ ->
                challenges.definitions().stream().map(ChallengeService.Definition::id).toList()));
        commands.registerSuggester(OWNER, "submit-times", SuggestionSource.staticStrings("1", "5", "10", "max"));
        commands.registerSuggester(OWNER, "quests", SuggestionSource.strings(_ ->
                quests.definitions().stream().map(QuestService.Definition::id).toList()));
        commands.registerSuggester(OWNER, "pin-refs", SuggestionSource.strings(_ -> {
            var choices = new ArrayList<String>();
            choices.add("clear");
            for (String id : engine.catalog().nodes().keySet()) choices.add("adv:" + id);
            for (var def : challenges.definitions()) choices.add("chl:" + def.id());
            for (var def : quests.definitions()) choices.add("qst:" + def.id());
            return choices;
        }));
        commands.registerSuggester(OWNER, "periods", SuggestionSource.staticStrings("all", "week", "month"));
        commands.registerSuggester(OWNER, "top-scopes", SuggestionSource.staticStrings("player", "island"));
        commands.registerSuggester(OWNER, "kinds", SuggestionSource.staticStrings("adv", "chl", "qst"));
        commands.registerSuggester(OWNER, "group-kinds", SuggestionSource.staticStrings("tab", "tier", "category"));
        commands.registerSuggester(OWNER, "nodes", SuggestionSource.strings(_ -> engine.catalog().nodes().keySet()));
        commands.registerSuggester(OWNER, "all-ids", SuggestionSource.strings(_ -> {
            var out = new ArrayList<String>();
            out.addAll(engine.catalog().nodes().keySet());
            challenges.definitions().forEach(d -> out.add(d.id()));
            quests.definitions().forEach(d -> out.add(d.id()));
            return out;
        }));
        commands.registerSuggester(OWNER, "all-toggle-ids", SuggestionSource.strings(_ -> {
            var out = new ArrayList<String>();
            out.addAll(engine.catalog().nodes().keySet());
            out.addAll(engine.catalog().tabs().keySet());
            challenges.definitions().forEach(d -> out.add(d.id()));
            challenges.tiers().forEach(t -> out.add(t.id()));
            quests.definitions().forEach(d -> out.add(d.id()));
            quests.categories().forEach(c -> out.add(c.id()));
            quests.pools().forEach(p -> out.add(p.id()));
            return out;
        }));
        commands.registerSuggester(OWNER, "all-groups", SuggestionSource.strings(_ -> {
            var out = new ArrayList<String>();
            out.addAll(engine.catalog().tabs().keySet());
            challenges.tiers().forEach(t -> out.add(t.id()));
            quests.categories().forEach(c -> out.add(c.id()));
            quests.pools().forEach(p -> out.add(p.id()));
            return out;
        }));
        commands.registerSuggester(OWNER, "pools", SuggestionSource.strings(_ ->
                quests.pools().stream().map(QuestService.Pool::id).toList()));
        commands.registerSuggester(OWNER, "pool-targets", SuggestionSource.strings(_ -> {
            var choices = new ArrayList<String>();
            choices.add("all");
            for (Player p : Bukkit.getOnlinePlayers()) choices.add(p.getName());
            return choices;
        }));
        commands.registerSuggester(OWNER, "saved-items", SuggestionSource.strings(_ -> adminCommands.savedItemIds()));
        commands.registerSuggester(OWNER, "reset-tails", SuggestionSource.staticStrings("--include-claims", "adv", "chl", "qst"));
        commands.registerSuggester(OWNER, "scope-types", SuggestionSource.staticStrings("island", "team"));
        commands.registerSuggester(OWNER, "signals", SuggestionSource.staticStrings("npc:talk", "custom:event"));
        commands.registerSuggester(OWNER, "state-modes", SuggestionSource.staticStrings("get", "set", "add", "clear"));
        commands.registerSuggester(OWNER, "state-scopes", SuggestionSource.strings(_ -> {
            var choices = new ArrayList<String>();
            choices.add("server");
            for (Player p : Bukkit.getOnlinePlayers()) {
                choices.add("player:" + p.getName());
                choices.add("island:" + p.getName());
                choices.add("team:" + p.getName());
            }
            return choices;
        }));
        commands.registerSuggester(OWNER, "reload-scopes", SuggestionSource.staticStrings(
                "all", "achievements", "challenges", "quests", "items", "ui", "lang"));
    }

    public final class PlayerCommands {
        @Sub("")
        public void root(CommandSender sender) {
            self(sender, ui::open);
        }

        @Sub("open")
        public void open(
                CommandSender sender,
                @Arg(value = "view", optional = true, suggest = "views") @Nullable Token view,
                @Arg(value = "group", optional = true, suggest = "all-groups") @Nullable Token group
        ) {
            if (view == null || view.value().isBlank()) {
                self(sender, ui::open);
                return;
            }
            self(sender, player -> ui.open(player, view.value().toLowerCase(Locale.ROOT), group == null ? null : group.value()));
        }

        @Sub("claim-all")
        public void claimAll(CommandSender sender) {
            self(sender, ui::claimAllCombined);
        }

        @Sub("submit")
        public void submit(
                CommandSender sender,
                @Arg(value = "args", greedy = true, suggest = "submit-refs") String rawArgs
        ) {
            ParsedSubmit parsed;
            try {
                parsed = parseSubmitArgs(rawArgs);
            } catch (IllegalArgumentException invalid) {
                messages.sendArgs(sender, "advancement.invalid-command");
                return;
            }
            self(sender, player -> {
                TargetKind kind = parsed.kind();
                String id = parsed.id();
                if (kind == null) {
                    if (challenges.definition(id) != null) kind = TargetKind.CHL;
                    else if (quests.definition(id) != null) kind = TargetKind.QST;
                    else if (engine.catalog().nodes().containsKey(id)) kind = TargetKind.ADV;
                    else {
                        messages.sendArgs(player, "advancement.unknown-node");
                        return;
                    }
                }
                var outcome = switch (kind) {
                    case ADV -> engine.submit(player, id);
                    case CHL -> challenges.submit(player, id, parsed.times());
                    case QST -> quests.submit(player, id);
                };
                ui.sendSubmitFeedback(player, outcome);
            });
        }

        @Sub("quest start")
        public void questStart(CommandSender sender, @Arg(value = "id", suggest = "quests") Token id) {
            self(sender, player -> {
                boolean ok = quests.start(player, id.value());
                messages.sendArgs(player, ok ? "quest.started" : "quest.denied");
            });
        }

        @Sub("quest submit")
        public void questSubmit(CommandSender sender, @Arg(value = "id", suggest = "quests") Token id) {
            self(sender, player -> ui.sendSubmitFeedback(player, quests.submit(player, id.value())));
        }

        @Sub("quest cancel")
        public void questCancel(CommandSender sender, @Arg(value = "id", suggest = "quests") Token id) {
            self(sender, player -> {
                boolean ok = quests.cancel(player, id.value());
                messages.sendArgs(player, ok ? "quest.cancelled" : "quest.denied");
            });
        }

        @Sub("pin")
        public void pin(CommandSender sender, @Arg(value = "ref", greedy = true, suggest = "pin-refs") String ref) {
            self(sender, player -> {
                ParsedPinRef parsed;
                try {
                    parsed = parsePinRef(ref);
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
            });
        }

        @Sub("toggle toast")
        public void toggleToast(CommandSender sender) {
            self(sender, player -> {
                boolean muted = engine.setToastMuted(player, !engine.isToastMuted(player.getUniqueId()));
                messages.sendArgs(player, muted ? "advancement.toast-muted" : "advancement.toast-enabled");
            });
        }

        @Sub("toggle hud")
        public void toggleHud(CommandSender sender) {
            self(sender, player -> {
                boolean muted = !modes.isHudMuted(player.getUniqueId());
                modes.setHudMuted(player, muted);
                messages.sendArgs(player, muted ? "hud.muted" : "hud.enabled");
            });
        }

        @Sub("top")
        public void top(
                CommandSender sender,
                @Arg(value = "period", optional = true, suggest = "periods") @Nullable Token periodToken,
                @Arg(value = "scope", optional = true, suggest = "top-scopes") @Nullable Token scopeToken
        ) {
            if (periodToken == null || periodToken.value().isBlank()) {
                if (sender instanceof Player player) {
                    scheduler.runHereOrForEntity(player, () -> ui.openTop(player), null);
                    return;
                }
                printRanking(sender, Period.ALL, ScopeType.PLAYER);
                return;
            }
            Period period;
            try {
                period = Period.valueOf(periodToken.value().trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException invalid) {
                messages.sendArgs(sender, "advancement.invalid-command");
                return;
            }
            ScopeType scope = ScopeType.PLAYER;
            if (scopeToken != null && !scopeToken.value().isBlank()) {
                String rawScope = scopeToken.value().trim().toLowerCase(Locale.ROOT);
                if ("island".equals(rawScope)) scope = ScopeType.ISLAND;
                else if ("player".equals(rawScope)) scope = ScopeType.PLAYER;
                else {
                    messages.sendArgs(sender, "advancement.invalid-command");
                    return;
                }
            }
            printRanking(sender, period, scope);
        }

        @Sub("stats")
        public void stats(CommandSender sender, @Arg(value = "player", optional = true, suggest = "players") @Nullable Token target) {
            if (target == null || target.value().isBlank()) {
                self(sender, player -> sendStats(player, player.getUniqueId(), player.getName()));
                return;
            }
            withResolvedPlayer(sender, target.value(), resolved -> sendStats(sender, resolved.uuid(), resolved.name()));
        }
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

    static ParsedSubmit parseSubmitArgs(String raw) {
        List<String> tokens = tokenize(raw);
        if (tokens.isEmpty() || tokens.size() > 3) {
            throw new IllegalArgumentException("Expected [<adv|chl|qst>] <id> [times|max]");
        }
        TargetKind kind = null;
        String id;
        String timesRaw = null;

        String first = tokens.getFirst();
        TargetKind explicitKind = tryParseTargetKind(first);
        if (explicitKind != null && tokens.size() >= 2) {
            kind = explicitKind;
            id = tokens.get(1);
            if (tokens.size() == 3) timesRaw = tokens.get(2);
        } else {
            if (tokens.size() == 3) {
                throw new IllegalArgumentException("Unexpected extra argument in submit command");
            }
            if (first.regionMatches(true, 0, "adv:", 0, 4)) {
                kind = TargetKind.ADV;
                id = first.substring(4);
            } else if (first.regionMatches(true, 0, "chl:", 0, 4)) {
                kind = TargetKind.CHL;
                id = first.substring(4);
            } else if (first.regionMatches(true, 0, "qst:", 0, 4)) {
                kind = TargetKind.QST;
                id = first.substring(4);
            } else {
                id = first;
            }
            if (tokens.size() == 2) timesRaw = tokens.get(1);
        }
        id = id.trim();
        if (id.isEmpty()) throw new IllegalArgumentException("Missing submit target ID");

        int times = 1;
        if (timesRaw != null && !timesRaw.isBlank()) {
            String trimmed = timesRaw.trim();
            if ("max".equalsIgnoreCase(trimmed)) {
                times = 0;
            } else {
                try {
                    times = Integer.parseInt(trimmed);
                    if (times < 1) throw new NumberFormatException();
                } catch (NumberFormatException error) {
                    throw new IllegalArgumentException("Invalid submit count: " + timesRaw);
                }
            }
        }
        return new ParsedSubmit(kind, id, times);
    }

    private static @Nullable TargetKind tryParseTargetKind(String raw) {
        if (raw == null) return null;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "adv", "advancement", "achievement" -> TargetKind.ADV;
            case "chl", "challenge" -> TargetKind.CHL;
            case "qst", "quest" -> TargetKind.QST;
            default -> null;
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

    // ---------- Ranking & Stats ----------

    private void printRanking(CommandSender sender, Period period, ScopeType scope) {
        var rows = modes.top(period, scope, 10);
        if (!rows.isEmpty()) {
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                messages.sendArgs(sender, "progress.rank", "rank", i + 1, "name", row.displayName(), "points", row.points());
            }
            return;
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
                    return;
                }
            } else if (scope == ScopeType.ISLAND) {
                var teamTop = engine.teamTop(ScopeType.ISLAND);
                if (!teamTop.isEmpty()) {
                    for (int i = 0; i < Math.min(10, teamTop.size()); i++) {
                        var t = teamTop.get(i);
                        String name = t.displayName().isBlank() ? t.scopeKey().toString() : t.displayName();
                        messages.sendArgs(sender, "progress.rank", "rank", i + 1, "name", name, "points", t.points());
                    }
                    return;
                }
            }
        }
        messages.sendArgs(sender, "progress.empty-ranking");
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

    // ---------- Player & Scope Resolution (Non-Blocking via PlayerIdentityCache) ----------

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
            String name = identityCache.findName(parsedUuid).orElse(parsedUuid.toString());
            return CompletableFuture.completedFuture(new ResolvedPlayer(parsedUuid, name, null));
        }
        var cachedUuid = identityCache.findUuid(trimmed);
        if (cachedUuid.isPresent()) {
            UUID id = cachedUuid.get();
            String name = identityCache.findName(id).orElse(trimmed);
            return CompletableFuture.completedFuture(new ResolvedPlayer(id, name, Bukkit.getPlayer(id)));
        }
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(trimmed);
        if (cached != null) {
            String name = cached.getName() != null ? cached.getName() : trimmed;
            identityCache.record(cached.getUniqueId(), name);
            return CompletableFuture.completedFuture(new ResolvedPlayer(cached.getUniqueId(), name, cached.getPlayer()));
        }
        return CompletableFuture.completedFuture(null);
    }

    CompletableFuture<@Nullable Object> resolveScopeKeyAsync(ScopeType scope, String rawSubject) {
        if (scope == ScopeType.SERVER) {
            return CompletableFuture.completedFuture(ScopeRegistry.SERVER_SCOPE_KEY);
        }
        if (scope == ScopeType.PLAYER) {
            return resolvePlayerAsync(rawSubject).thenApply(resolved -> resolved == null ? null : resolved.uuid());
        }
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

    void withResolvedPlayer(CommandSender sender, String targetRaw, Consumer<ResolvedPlayer> action) {
        resolvePlayerAsync(targetRaw).whenComplete((resolved, err) -> {
            if (err != null || resolved == null) {
                messages.sendArgs(sender, "advancement.player-unavailable");
                return;
            }
            action.accept(resolved);
        });
    }

    void self(CommandSender sender, Consumer<Player> action) {
        if (sender instanceof Player player) {
            scheduler.runHereOrForEntity(player, () -> action.accept(player), null);
            return;
        }
        messages.sendArgs(sender, "advancement.player-required");
    }

    private static @Nullable UUID tryParseUuid(String raw) {
        if (raw.length() != 36) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    static String format(double amount) {
        return amount == (long) amount ? Long.toString((long) amount) : Double.toString(amount);
    }
}
