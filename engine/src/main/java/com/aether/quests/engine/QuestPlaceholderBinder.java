package com.aether.quests.engine;

import com.aether.quests.api.QuestService.Status;
import com.aether.text.placeholder.registry.CachePolicy;
import com.aether.text.placeholder.registry.PlaceholderModuleBuilder;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/**
 * Lock-free PlaceholderAPI binder extracted from {@link QuestEngine}.
 */
final class QuestPlaceholderBinder {

    private QuestPlaceholderBinder() {}

    static void populate(
            String ownerId,
            boolean includeGlobal,
            PlaceholderModuleBuilder builder,
            String prefix,
            int defaultLimit,
            Function<UUID, QuestEngine.Snapshot> snapshotLookup,
            RotationScheduler rotations,
            Clock clock
    ) {
        builder.player(prefix + "active_count", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return "0";
            QuestEngine.Snapshot snap = snapshotLookup.apply(ctx.player().getUniqueId());
            if (includeGlobal) return Integer.toString(snap.activeCount);
            var counts = snap.byOwner.get(ownerId);
            return counts == null ? "0" : Integer.toString(counts.active());
        });
        builder.player(prefix + "limit", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return Integer.toString(defaultLimit);
            return Integer.toString(snapshotLookup.apply(ctx.player().getUniqueId()).limit);
        });
        builder.player(prefix + "completed", CachePolicy.none(), ctx -> {
            if (ctx.player() == null) return "0";
            QuestEngine.Snapshot snap = snapshotLookup.apply(ctx.player().getUniqueId());
            if (includeGlobal) return Integer.toString(snap.completedCount);
            var counts = snap.byOwner.get(ownerId);
            return counts == null ? "0" : Integer.toString(counts.completed());
        });
        for (String metric : List.of("status", "stage", "cur", "target", "pct", "bar", "remaining_time")) {
            builder.pattern(prefix + "node_{id}_" + metric, CachePolicy.none(), (ctx, args) -> {
                if (ctx.player() == null) return "status".equals(metric) ? Status.LOCKED.name() : "0";
                QuestEngine.Snapshot snap = snapshotLookup.apply(ctx.player().getUniqueId());
                String qid = args.stringAt(0);
                QuestEngine.Snapshot.NodeMetrics nm = includeGlobal
                        ? snap.nodes.get(qid)
                        : ChallengePlaceholderBinder.lookupNested(snap.nodesByOwner, ownerId, qid);
                if (nm == null) return "status".equals(metric) ? Status.LOCKED.name() : "0";
                return switch (metric) {
                    case "status" -> nm.status().name();
                    case "stage" -> Integer.toString(nm.stageIndex() >= 0 ? nm.stageIndex() + 1 : 0);
                    case "cur" -> ProgressFormatting.number(nm.current());
                    case "target" -> ProgressFormatting.number(nm.target());
                    case "pct" -> ProgressFormatting.percent(nm.current(), nm.target());
                    case "bar" -> ProgressFormatting.bar(nm.current(), nm.target());
                    case "remaining_time" -> nm.expiresAt() <= 0L
                            ? ""
                            : ProgressFormatting.durationShort(Math.max(0L, nm.expiresAt() - clock.millis()));
                    default -> "0";
                };
            });
        }
        builder.pattern(prefix + "pool_{pool}_reset_in", CachePolicy.none(), (_, args) -> {
            long ms = rotations.resetInMillis(args.stringAt(0), clock.millis());
            return ProgressFormatting.durationShort(ms);
        });
    }
}
