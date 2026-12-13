package com.aether.quests.engine;

import com.aether.text.placeholder.registry.CachePolicy;
import com.aether.text.placeholder.registry.PlaceholderModuleBuilder;
import org.jetbrains.annotations.Nullable;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * Lock-free PlaceholderAPI snapshot model and binder extracted from {@link ChallengeEngine}.
 */
final class ChallengePlaceholderBinder {

    private ChallengePlaceholderBinder() {}

    static void populate(
            String ownerId,
            boolean includeGlobal,
            PlaceholderModuleBuilder builder,
            String prefix,
            Function<UUID, ChallengeEngine.Snapshot> snapshotLookup,
            Clock clock
    ) {
        builder.player(prefix + "completed", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return "0";
            ChallengeEngine.Snapshot snap = snapshotLookup.apply(ctx.player().getUniqueId());
            if (includeGlobal) return Integer.toString(snap.completed);
            var counts = snap.byOwner.get(ownerId);
            return counts == null ? "0" : Integer.toString(counts.completed());
        });
        builder.player(prefix + "total", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return "0";
            ChallengeEngine.Snapshot snap = snapshotLookup.apply(ctx.player().getUniqueId());
            if (includeGlobal) return Integer.toString(snap.total);
            var counts = snap.byOwner.get(ownerId);
            return counts == null ? "0" : Integer.toString(counts.total());
        });
        for (String metric : List.of("completed", "total", "unlocked", "waiver_left")) {
            builder.pattern(prefix + "tier_{tier}_" + metric, CachePolicy.none(), (ctx, args) -> {
                if (ctx.player() == null) return "unlocked".equals(metric) ? "false" : "0";
                ChallengeEngine.Snapshot snap = snapshotLookup.apply(ctx.player().getUniqueId());
                String tierId = args.stringAt(0);
                ChallengeEngine.Snapshot.TierMetrics tm = includeGlobal
                        ? snap.tiers.get(tierId)
                        : lookupNested(snap.tiersByOwner, ownerId, tierId);
                if (tm == null) return "unlocked".equals(metric) ? "false" : "0";
                return switch (metric) {
                    case "completed" -> Integer.toString(tm.completed());
                    case "total" -> Integer.toString(tm.total());
                    case "unlocked" -> Boolean.toString(tm.unlocked());
                    case "waiver_left" -> Integer.toString(tm.waiverLeft());
                    default -> "0";
                };
            });
        }
        for (String metric : List.of("count", "max", "cooldown", "can_submit")) {
            builder.pattern(prefix + "node_{id}_" + metric, CachePolicy.none(), (ctx, args) -> {
                if (ctx.player() == null) return "can_submit".equals(metric) ? "false" : "0";
                ChallengeEngine.Snapshot snap = snapshotLookup.apply(ctx.player().getUniqueId());
                String nodeId = args.stringAt(0);
                ChallengeEngine.Snapshot.NodeMetrics nm = includeGlobal
                        ? snap.nodes.get(nodeId)
                        : lookupNested(snap.nodesByOwner, ownerId, nodeId);
                if (nm == null) return "can_submit".equals(metric) ? "false" : "0";
                return switch (metric) {
                    case "count" -> Integer.toString(nm.completions());
                    case "max" -> Integer.toString(nm.maxTimes());
                    case "cooldown" -> ProgressFormatting.durationShort(Math.max(0L, nm.cooldownUntil() - clock.millis()));
                    case "can_submit" -> Boolean.toString(nm.canSubmit());
                    default -> "0";
                };
            });
        }
    }

    static <V> void indexAliased(Map<String, Map<String, V>> grouped, String owner, String fullId, V val) {
        var map = grouped.computeIfAbsent(owner, _ -> new HashMap<>());
        map.put(fullId, val);
        int colon = fullId.indexOf(':');
        if (colon > 0 && fullId.regionMatches(0, owner, 0, colon) && owner.length() == colon) {
            map.putIfAbsent(fullId.substring(colon + 1), val);
        }
    }

    static <V> Map<String, Map<String, V>> freezeNested(Map<String, Map<String, V>> source) {
        var out = new HashMap<String, Map<String, V>>(source.size());
        source.forEach((k, v) -> out.put(k, Map.copyOf(v)));
        return Map.copyOf(out);
    }

    static <V> @Nullable V lookupNested(Map<String, Map<String, V>> grouped, String owner, String key) {
        var map = grouped.get(owner);
        return map == null ? null : map.get(key);
    }
}
