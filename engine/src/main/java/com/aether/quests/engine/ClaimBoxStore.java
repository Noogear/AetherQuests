package com.aether.quests.engine;

import com.aether.advancement.delivery.RewardDisplay;
import com.aether.database.AetherDatabase;
import com.aether.database.SqlReadSession;
import com.aether.item.InventoryOps;
import com.aether.quests.api.event.ClaimBoxClaimEvent;
import com.aether.quests.api.event.ClaimBoxQueueEvent;
import com.aether.runtime.PaperRuntime;
import com.aether.trigger.scope.ScopeType;
import com.aether.trigger.state.ScopedStateStore;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Per-recipient overflow claim box cache, atomic inventory delivery with rollback,
 * and ordered async persistence extracted from {@link ProgressStorage}.
 */
final class ClaimBoxStore {

    private static final Logger LOG = LoggerFactory.getLogger(ClaimBoxStore.class);

    private final AetherDatabase database;
    private final ProgressStorage.ItemCodec itemCodec;
    private final ExecutorService ioExecutor;
    private final Function<Object, Object> lockFor;
    private final BooleanSupplier closedSupplier;

    private final ConcurrentHashMap<UUID, ConcurrentHashMap<String, ProgressStorage.ClaimBoxEntry>> pendingClaims = new ConcurrentHashMap<>();
    private final Set<UUID> loadedClaimRecipients = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, CompletableFuture<Void>> inFlightClaimLoads = new ConcurrentHashMap<>();
    private final Set<String> mutatedClaimIds = ConcurrentHashMap.newKeySet();
    private final Set<String> inFlightClaims = ConcurrentHashMap.newKeySet();

    ClaimBoxStore(
            AetherDatabase database,
            ProgressStorage.ItemCodec itemCodec,
            ExecutorService ioExecutor,
            Function<Object, Object> lockFor,
            BooleanSupplier closedSupplier
    ) {
        this.database = database;
        this.itemCodec = itemCodec;
        this.ioExecutor = ioExecutor;
        this.lockFor = lockFor;
        this.closedSupplier = closedSupplier;
    }

    CompletableFuture<Void> loadPlayerClaimsAsync(UUID recipientId) {
        Objects.requireNonNull(recipientId, "recipientId");
        synchronized (lockFor.apply(recipientId)) {
            if (closedSupplier.getAsBoolean()) {
                return CompletableFuture.failedFuture(new IllegalStateException("Progress storage closed"));
            }
            if (loadedClaimRecipients.contains(recipientId)) return CompletableFuture.completedFuture(null);
            var active = inFlightClaimLoads.get(recipientId);
            if (active != null) return active.copy();
            var result = new CompletableFuture<Void>();
            inFlightClaimLoads.put(recipientId, result);
            try {
                database.readAsync(session -> readClaims(session, recipientId))
                        .whenComplete((merge, error) -> finishLoad(recipientId, result, merge, error));
            } catch (RuntimeException error) {
                finishLoad(recipientId, result, null, error);
            }
            return result.copy();
        }
    }

    private void finishLoad(UUID key, CompletableFuture<Void> result, @Nullable Runnable merge, @Nullable Throwable error) {
        synchronized (lockFor.apply(key)) {
            if (inFlightClaimLoads.get(key) != result) {
                result.complete(null);
                return;
            }
            inFlightClaimLoads.remove(key, result);
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            if (merge != null) merge.run();
            result.complete(null);
        }
    }

    private Runnable readClaims(SqlReadSession session, UUID id) throws SQLException {
        var loaded = new ArrayList<ProgressStorage.ClaimBoxEntry>();
        session.sql("""
                SELECT entry_id,owner_type,owner_id,source_type,source_id,title_json,display_json,payload_json,created_at,claimed_at
                FROM {{prg_claim_box}}
                WHERE recipient_uuid=:recipient AND claimed_at=0
                ORDER BY created_at, entry_id
                """).bind("recipient", id.toString()).forEach(row -> {
            ScopeType ownerType = ScopeType.valueOf(row.getString(2));
            Object ownerKey = ScopedStateStore.parseScopeKey(ownerType, row.getString(3));
            loaded.add(new ProgressStorage.ClaimBoxEntry(
                    row.getString(1), ownerType, ownerKey, id,
                    row.getString(4), row.getString(5), row.getString(6),
                    row.getString(7), row.getString(8), row.getLong(9), row.getLong(10)
            ));
        });
        return () -> {
            var map = pendingClaims.computeIfAbsent(id, _ -> new ConcurrentHashMap<>());
            for (var entry : loaded) {
                if (!mutatedClaimIds.contains(entry.entryId())) {
                    map.putIfAbsent(entry.entryId(), entry);
                }
            }
            loadedClaimRecipients.add(id);
        };
    }

    ProgressStorage.ClaimBoxEntry enqueueClaim(
            ScopeType ownerType,
            Object ownerKey,
            UUID recipientId,
            String sourceType,
            String sourceId,
            @Nullable String title,
            List<RewardDisplay> displays,
            List<ItemStack> items
    ) {
        String entryId = UUID.randomUUID().toString();
        String titleJson = ProgressStorageCodecs.encodeTitle(title);
        String displayJson = ProgressStorageCodecs.encodeDisplays(displays);
        String payloadJson = ProgressStorageCodecs.encodeItems(items, itemCodec);
        long now = System.currentTimeMillis();
        var entry = new ProgressStorage.ClaimBoxEntry(entryId, ownerType, ownerKey, recipientId,
                sourceType, sourceId, titleJson, displayJson, payloadJson, now, 0L);
        enqueueClaimEntry(entry);
        return entry;
    }

    List<ProgressStorage.ClaimBoxEntry> enqueueSplitItems(
            ScopeType ownerType,
            Object ownerKey,
            UUID recipientId,
            String sourceType,
            String sourceId,
            @Nullable String title,
            List<RewardDisplay> displays,
            List<ItemStack> items
    ) {
        if (items == null || items.isEmpty()) return List.of();
        var created = new ArrayList<ProgressStorage.ClaimBoxEntry>();
        long now = System.currentTimeMillis();
        String titleJson = ProgressStorageCodecs.encodeTitle(title);
        for (ItemStack item : items) {
            if (item == null || item.isEmpty()) continue;
            int maxStack = Math.max(1, item.getMaxStackSize());
            int remaining = item.getAmount();
            while (remaining > 0) {
                int qty = Math.min(remaining, maxStack);
                ItemStack piece = item.asQuantity(qty);
                List<RewardDisplay> entryDisplays = displays != null && !displays.isEmpty()
                        ? displays
                        : List.of(RewardDisplay.forItem(piece));
                var entry = new ProgressStorage.ClaimBoxEntry(
                        UUID.randomUUID().toString(), ownerType, ownerKey, recipientId,
                        sourceType, sourceId, titleJson, ProgressStorageCodecs.encodeDisplays(entryDisplays),
                        ProgressStorageCodecs.encodeItems(List.of(piece), itemCodec), now, 0L
                );
                enqueueClaimEntry(entry);
                created.add(entry);
                remaining -= qty;
            }
        }
        return List.copyOf(created);
    }

    void enqueueClaimEntry(ProgressStorage.ClaimBoxEntry entry) {
        Objects.requireNonNull(entry, "entry");
        synchronized (lockFor.apply(entry.recipientId())) {
            mutatedClaimIds.add(entry.entryId());
            pendingClaims.computeIfAbsent(entry.recipientId(), _ -> new ConcurrentHashMap<>())
                    .put(entry.entryId(), entry);
        }
        if (!closedSupplier.getAsBoolean()) {
            ioExecutor.execute(() -> {
                try {
                    database.transaction(session -> session.exec("""
                            INSERT INTO {{prg_claim_box}}
                                (entry_id,owner_type,owner_id,recipient_uuid,source_type,source_id,
                                 title_json,display_json,payload_json,created_at,claimed_at)
                            VALUES (:entry,:type,:owner,:recipient,:sourceType,:sourceId,:title,:display,:payload,:created,:claimed)
                            """)
                            .bind("entry", entry.entryId())
                            .bind("type", entry.ownerType().name())
                            .bind("owner", ScopedStateStore.formatScopeKey(entry.ownerKey()))
                            .bind("recipient", entry.recipientId().toString())
                            .bind("sourceType", entry.sourceType())
                            .bind("sourceId", entry.sourceId())
                            .bind("title", entry.titleJson())
                            .bind("display", entry.displayJson())
                            .bind("payload", entry.payloadJson())
                            .bind("created", entry.createdAt())
                            .bind("claimed", entry.claimedAt())
                            .execute());
                } catch (SQLException | RuntimeException error) {
                    LOG.warn("Failed to persist claim box entry {}", entry.entryId(), error);
                }
            });
        }
        PaperRuntime.callEvent(new ClaimBoxQueueEvent(
                entry.recipientId(), entry.entryId(), entry.sourceType(), entry.sourceId(),
                PaperRuntime.isCurrentThreadAsync()));
    }

    List<ProgressStorage.ClaimBoxEntry> pendingClaimsSnapshot(UUID recipientId) {
        if (!loadedClaimRecipients.contains(recipientId)) {
            loadPlayerClaimsAsync(recipientId);
        }
        var map = pendingClaims.get(recipientId);
        if (map == null || map.isEmpty()) return List.of();
        return map.values().stream()
                .sorted(Comparator.comparingLong(ProgressStorage.ClaimBoxEntry::createdAt)
                        .thenComparing(ProgressStorage.ClaimBoxEntry::entryId))
                .toList();
    }

    List<ProgressStorage.ClaimBoxEntry> pendingClaimsPage(UUID recipientId, int page, int pageSize) {
        if (page < 0 || pageSize <= 0) return List.of();
        var all = pendingClaimsSnapshot(recipientId);
        int from = page * pageSize;
        if (from >= all.size()) return List.of();
        return all.subList(from, Math.min(all.size(), from + pageSize));
    }

    int pendingClaimCount(UUID recipientId) {
        if (!loadedClaimRecipients.contains(recipientId)) {
            loadPlayerClaimsAsync(recipientId);
        }
        var map = pendingClaims.get(recipientId);
        return map == null ? 0 : map.size();
    }

    @Nullable ProgressStorage.ClaimBoxEntry findPendingClaim(UUID recipientId, String entryId) {
        if (!loadedClaimRecipients.contains(recipientId)) {
            loadPlayerClaimsAsync(recipientId);
        }
        var map = pendingClaims.get(recipientId);
        return map == null ? null : map.get(entryId);
    }

    ProgressStorage.ClaimBoxResult claimEntry(Player player, String entryId) {
        Objects.requireNonNull(player, "player");
        if (entryId == null || entryId.isBlank()) return ProgressStorage.ClaimBoxResult.fail("NOT_FOUND", 0);
        UUID playerId = player.getUniqueId();
        ProgressStorage.ClaimBoxEntry claimed;
        long now = System.currentTimeMillis();
        synchronized (lockFor.apply(playerId)) {
            var map = pendingClaims.get(playerId);
            ProgressStorage.ClaimBoxEntry entry = map == null ? null : map.get(entryId);
            if (entry == null || !inFlightClaims.add(entryId)) {
                return ProgressStorage.ClaimBoxResult.fail("NOT_FOUND", 0);
            }
            try {
                if (!deliverEntryToInventory(player, entry)) {
                    return ProgressStorage.ClaimBoxResult.fail("INVENTORY_FULL", 1);
                }
                map.remove(entryId, entry);
                mutatedClaimIds.add(entryId);
                claimed = entry;
            } finally {
                inFlightClaims.remove(entryId);
            }
        }
        persistClaimedAsync(playerId, List.of(claimed.entryId()), now);
        PaperRuntime.callEvent(new ClaimBoxClaimEvent(
                player, claimed.entryId(), claimed.sourceType(), claimed.sourceId(),
                PaperRuntime.isCurrentThreadAsync()));
        return ProgressStorage.ClaimBoxResult.ok(1, 0);
    }

    ProgressStorage.ClaimBoxResult claimAll(Player player) {
        Objects.requireNonNull(player, "player");
        UUID playerId = player.getUniqueId();
        var claimedEntries = new ArrayList<ProgressStorage.ClaimBoxEntry>();
        int overflow = 0;
        long now = System.currentTimeMillis();
        synchronized (lockFor.apply(playerId)) {
            var map = pendingClaims.get(playerId);
            if (map == null || map.isEmpty()) {
                return ProgressStorage.ClaimBoxResult.ok(0, 0);
            }
            var ordered = map.values().stream()
                    .sorted(Comparator.comparingLong(ProgressStorage.ClaimBoxEntry::createdAt)
                            .thenComparing(ProgressStorage.ClaimBoxEntry::entryId))
                    .toList();
            for (var entry : ordered) {
                if (!inFlightClaims.add(entry.entryId())) continue;
                try {
                    if (!deliverEntryToInventory(player, entry)) {
                        overflow++;
                        continue;
                    }
                    map.remove(entry.entryId(), entry);
                    mutatedClaimIds.add(entry.entryId());
                    claimedEntries.add(entry);
                } finally {
                    inFlightClaims.remove(entry.entryId());
                }
            }
        }
        if (!claimedEntries.isEmpty()) {
            persistClaimedAsync(playerId, claimedEntries.stream().map(ProgressStorage.ClaimBoxEntry::entryId).toList(), now);
            boolean async = PaperRuntime.isCurrentThreadAsync();
            for (var entry : claimedEntries) {
                PaperRuntime.callEvent(new ClaimBoxClaimEvent(
                        player, entry.entryId(), entry.sourceType(), entry.sourceId(), async));
            }
        }
        return ProgressStorage.ClaimBoxResult.ok(claimedEntries.size(), overflow);
    }

    void evictPlayer(UUID playerId) {
        synchronized (lockFor.apply(playerId)) {
            inFlightClaimLoads.remove(playerId);
            loadedClaimRecipients.remove(playerId);
            pendingClaims.remove(playerId);
        }
    }

    private boolean deliverEntryToInventory(Player player, ProgressStorage.ClaimBoxEntry entry) {
        List<ItemStack> items = ProgressStorageCodecs.decodeItems(entry.payloadJson(), itemCodec);
        if (items.isEmpty()) return true;
        var inventory = player.getInventory();
        ItemStack[] current = inventory.getStorageContents();
        if (!InventoryOps.fits(current, inventory.getMaxStackSize(), items)) {
            return false;
        }
        ItemStack[] backup = cloneContents(current);
        boolean modified = false;
        try {
            for (ItemStack item : items) {
                if (item == null || item.isEmpty()) continue;
                modified = true;
                var leftover = inventory.addItem(item.clone());
                if (leftover != null && !leftover.isEmpty()) {
                    inventory.setStorageContents(backup);
                    return false;
                }
            }
            return true;
        } catch (RuntimeException failure) {
            if (modified) {
                inventory.setStorageContents(backup);
            }
            throw failure;
        }
    }

    private static ItemStack[] cloneContents(ItemStack[] source) {
        ItemStack[] copy = new ItemStack[source.length];
        for (int i = 0; i < source.length; i++) {
            copy[i] = source[i] == null ? null : source[i].clone();
        }
        return copy;
    }

    private void persistClaimedAsync(UUID recipientId, List<String> entryIds, long claimedAt) {
        if (closedSupplier.getAsBoolean() || entryIds.isEmpty()) return;
        ioExecutor.execute(() -> {
            try {
                database.transaction(session -> {
                    for (String entryId : entryIds) {
                        session.exec("""
                                UPDATE {{prg_claim_box}} SET claimed_at=:now
                                WHERE entry_id=:entry AND recipient_uuid=:recipient AND claimed_at=0
                                """)
                                .bind("now", claimedAt)
                                .bind("entry", entryId)
                                .bind("recipient", recipientId.toString())
                                .execute();
                    }
                    return null;
                });
            } catch (SQLException | RuntimeException error) {
                LOG.warn("Failed to mark claim box entries claimed for {}", recipientId, error);
            }
        });
    }
}
