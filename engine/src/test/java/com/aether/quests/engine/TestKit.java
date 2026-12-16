package com.aether.quests.engine;

import com.aether.advancement.AdvancementService;
import com.aether.action.delivery.DeliveryRouter;
import com.aether.objective.ObjectiveRegistry;
import com.aether.advancement.scope.TeamPolicyRegistry;
import com.aether.database.AetherDatabase;
import com.aether.database.DatabaseConfig;
import com.aether.economy.ledger.AccountType;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencyRegistry;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyError;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.LedgerLeg;
import com.aether.economy.ledger.MultiLegTransfer;
import com.aether.economy.ledger.TransferReceipt;
import com.aether.item.ItemComponents;
import com.aether.runtime.hub.AetherServiceHub;
import com.aether.trigger.action.TriggerActionLibrary;
import com.aether.trigger.builtin.RepetitiveChannel;
import com.aether.trigger.builtin.SpatialRegionChannel;
import com.aether.trigger.bus.TriggerBus;
import com.aether.trigger.filter.AntiAbusePolicy;
import com.aether.trigger.scope.ScopeRegistry;
import com.aether.trigger.state.ScopedStateStore;
import com.aether.trigger.variable.VariableRegistry;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicesManager;
import org.jetbrains.annotations.Nullable;
import org.slf4j.helpers.NOPLogger;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Headless JUnit test kit (no live CraftBukkit/Paper server required). */
final class TestKit {
    static final AntiAbusePolicy NO_ABUSE = AntiAbusePolicy.NONE;

    private TestKit() {}

    static final class MutableClock extends Clock {
        private final AtomicLong millis;
        private final ZoneId zone;

        MutableClock(long initialMillis, ZoneId zone) {
            this.millis = new AtomicLong(initialMillis);
            this.zone = zone;
        }

        void advanceMillis(long delta) { millis.addAndGet(delta); }
        void setMillis(long value) { millis.set(value); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new MutableClock(millis.get(), zone); }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
        @Override public long millis() { return millis.get(); }
    }

    /** Lightweight ItemStack subclass avoiding Bukkit.getItemFactory() in headless unit tests. */
    static final class StubItemStack extends ItemStack {
        private final Material type;
        private int amount;
        private final int maxStack;

        StubItemStack(Material type, int amount) {
            this(type, amount, 64);
        }

        StubItemStack(Material type, int amount, int maxStack) {
            this.type = type;
            this.amount = amount;
            this.maxStack = maxStack;
        }

        @Override public Material getType() { return type; }
        @Override public int getAmount() { return amount; }
        @Override public void setAmount(int amount) { this.amount = amount; }
        @Override public int getMaxStackSize() { return maxStack; }
        @Override public boolean isEmpty() { return ItemComponents.isAir(type) || amount <= 0; }
        @Override public boolean hasItemMeta() { return false; }
        @Override public @Nullable ItemMeta getItemMeta() { return null; }

        @Override
        public ItemStack clone() {
            return new StubItemStack(type, amount, maxStack);
        }

        @Override
        public ItemStack asQuantity(int qty) {
            return new StubItemStack(type, qty, maxStack);
        }

        @Override
        public boolean isSimilar(@Nullable ItemStack stack) {
            return stack != null && stack.getType() == type && !stack.hasItemMeta();
        }

        @Override
        public String toString() {
            return "StubItemStack[" + type + " x" + amount + "]";
        }
    }

    static final ProgressStorage.ItemCodec STUB_CODEC = new ProgressStorage.ItemCodec() {
        @Override
        public byte[] serialize(ItemStack stack) {
            return (stack.getType().name() + ":" + stack.getAmount() + ":" + stack.getMaxStackSize())
                    .getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public ItemStack deserialize(byte[] bytes) {
            String[] parts = new String(bytes, StandardCharsets.UTF_8).split(":");
            return new StubItemStack(Material.valueOf(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        }
    };

    static final class MockInventory {
        final ItemStack[] slots;
        final int maxStackSize;
        final AtomicBoolean failAdd = new AtomicBoolean();
        final AtomicBoolean throwOnAdd = new AtomicBoolean();
        final PlayerInventory proxy;

        MockInventory(int size) {
            this(size, 64);
        }

        MockInventory(int size, int maxStackSize) {
            this.slots = new ItemStack[size];
            this.maxStackSize = maxStackSize;
            this.proxy = (PlayerInventory) Proxy.newProxyInstance(
                    PlayerInventory.class.getClassLoader(), new Class<?>[]{PlayerInventory.class},
                    (_, method, args) -> switch (method.getName()) {
                        case "getStorageContents", "getContents" -> {
                            ItemStack[] copy = new ItemStack[slots.length];
                            for (int i = 0; i < slots.length; i++) {
                                copy[i] = slots[i] == null ? null : slots[i].clone();
                            }
                            yield copy;
                        }
                        case "setStorageContents", "setContents" -> {
                            ItemStack[] incoming = (ItemStack[]) args[0];
                            for (int i = 0; i < slots.length; i++) {
                                slots[i] = (incoming != null && i < incoming.length && incoming[i] != null)
                                        ? incoming[i].clone() : null;
                            }
                            yield null;
                        }
                        case "getMaxStackSize" -> maxStackSize;
                        case "addItem" -> {
                            if (throwOnAdd.get()) throw new IllegalStateException("Simulated addItem failure");
                            ItemStack[] toAdd = (ItemStack[]) args[0];
                            if (failAdd.get()) {
                                var failedMap = new HashMap<Integer, ItemStack>();
                                failedMap.put(0, toAdd[0]);
                                yield failedMap;
                            }
                            var overflow = new HashMap<Integer, ItemStack>();
                            for (int idx = 0; idx < toAdd.length; idx++) {
                                ItemStack item = toAdd[idx];
                                if (item == null || item.isEmpty()) continue;
                                int rem = item.getAmount();
                                int limit = Math.min(maxStackSize, item.getMaxStackSize());
                                for (int s = 0; s < slots.length && rem > 0; s++) {
                                    if (slots[s] != null && slots[s].isSimilar(item) && slots[s].getAmount() < limit) {
                                        int add = Math.min(rem, limit - slots[s].getAmount());
                                        slots[s] = slots[s].asQuantity(slots[s].getAmount() + add);
                                        rem -= add;
                                    }
                                }
                                for (int s = 0; s < slots.length && rem > 0; s++) {
                                    if (slots[s] == null || slots[s].isEmpty()) {
                                        int add = Math.min(rem, limit);
                                        slots[s] = item.asQuantity(add);
                                        rem -= add;
                                    }
                                }
                                if (rem > 0) overflow.put(idx, item.asQuantity(rem));
                            }
                            yield overflow;
                        }
                        default -> null;
                    });
        }

        int count(Material mat) {
            int total = 0;
            for (ItemStack slot : slots) {
                if (slot != null && slot.getType() == mat) total += slot.getAmount();
            }
            return total;
        }
    }

    static final class MockPlayer {
        final UUID id;
        final String name;
        final MockInventory inventory;
        final AtomicInteger expPoints = new AtomicInteger();
        final AtomicInteger level = new AtomicInteger();
        final Set<String> permissions = ConcurrentHashMap.newKeySet();
        final AtomicBoolean online = new AtomicBoolean(true);
        final AtomicReference<Location> location = new AtomicReference<>();
        final List<Component> actionBars = new ArrayList<>();
        final List<BossBar> shownBars = new ArrayList<>();
        final List<BossBar> hiddenBars = new ArrayList<>();
        final Player proxy;

        MockPlayer(UUID id, String name, int invSize) {
            this.id = id;
            this.name = name;
            this.inventory = new MockInventory(invSize);
            this.proxy = (Player) Proxy.newProxyInstance(
                    Player.class.getClassLoader(), new Class<?>[]{Player.class},
                    (_, method, args) -> switch (method.getName()) {
                        case "getUniqueId" -> id;
                        case "getName" -> name;
                        case "getGameMode" -> GameMode.SURVIVAL;
                        case "isOnline" -> online.get();
                        case "getInventory" -> inventory.proxy;
                        case "hasPermission" -> permissions.contains(String.valueOf(args[0]));
                        case "calculateTotalExperiencePoints" -> expPoints.get();
                        case "setExperienceLevelAndProgress" -> {
                            expPoints.set((Integer) args[0]);
                            yield null;
                        }
                        case "getLevel" -> level.get();
                        case "setLevel" -> {
                            level.set((Integer) args[0]);
                            yield null;
                        }
                        case "getLocation" -> location.get();
                        case "getWorld" -> location.get() == null ? null : location.get().getWorld();
                        case "sendActionBar" -> {
                            if (args[0] instanceof Component c) actionBars.add(c);
                            yield null;
                        }
                        case "showBossBar" -> {
                            if (args[0] instanceof BossBar b) shownBars.add(b);
                            yield null;
                        }
                        case "hideBossBar" -> {
                            if (args[0] instanceof BossBar b) hiddenBars.add(b);
                            yield null;
                        }
                        case "hashCode" -> id.hashCode();
                        case "equals" -> args[0] instanceof Player p && p.getUniqueId().equals(id);
                        case "toString" -> "MockPlayer[" + name + "]";
                        default -> null;
                    });
        }
    }

    static final class Harness implements AutoCloseable {
        final Plugin plugin;
        final AetherDatabase db;
        final ScopedStateStore stateStore;
        final TriggerBus bus;
        final ScopeRegistry scopes;
        final TriggerActionLibrary actions;
        final TeamPolicyRegistry teamPolicies = new TeamPolicyRegistry();
        final DeliveryRouter deliveryRouter = new DeliveryRouter();
        final ObjectiveRegistry objectiveRegistry;
        final Map<UUID, String> pinnedRefs = new ConcurrentHashMap<>();
        final Map<String, AdvancementService.NodeView> advViews = new ConcurrentHashMap<>();
        final AdvancementService advancements;
        final ProgressModes modes;
        final MutableClock clock;
        final Map<String, AtomicLong> balances = new ConcurrentHashMap<>();

        Harness(Path dir, ProgressModes.Config config, long initialMillis) throws Exception {
            this.clock = new MutableClock(initialMillis, config.zoneId());
            balances.put("coins", new AtomicLong(0L));
            balances.put("gems", new AtomicLong(0L));

            var coinsSpec = new CurrencySpec(new CurrencyId(0, "coins"), "Coins", "$", 2, 0, Long.MAX_VALUE, true, true, 0, true, "");
            var gemsSpec = new CurrencySpec(new CurrencyId(1, "gems"), "Gems", "G", 0, 0, Long.MAX_VALUE, false, true, 0, true, "");
            var currencyRegistry = new CurrencyRegistry(List.of(coinsSpec, gemsSpec));

            var ledger = (EconomyLedgerService) Proxy.newProxyInstance(
                    EconomyLedgerService.class.getClassLoader(), new Class<?>[]{EconomyLedgerService.class},
                    (_, method, args) -> switch (method.getName()) {
                        case "currencies" -> currencyRegistry;
                        case "balanceMinor" -> {
                            CurrencyId cid = (CurrencyId) args[1];
                            yield balances.getOrDefault(cid.key(), new AtomicLong()).get();
                        }
                        case "executeAtomic" -> {
                            MultiLegTransfer tx = (MultiLegTransfer) args[0];
                            // Pre-verify all player debits
                            var deltas = new HashMap<String, Long>();
                            for (LedgerLeg leg : tx.legs()) {
                                if (leg.account().type() == AccountType.PLAYER) {
                                    deltas.merge(leg.currency().key(), leg.deltaMinor(), Long::sum);
                                }
                            }
                            for (var entry : deltas.entrySet()) {
                                long cur = balances.getOrDefault(entry.getKey(), new AtomicLong()).get();
                                if (cur + entry.getValue() < 0L) {
                                    yield TransferReceipt.rejected(tx.txId(), EconomyError.INSUFFICIENT_FUNDS);
                                }
                            }
                            for (var entry : deltas.entrySet()) {
                                balances.computeIfAbsent(entry.getKey(), _ -> new AtomicLong()).addAndGet(entry.getValue());
                            }
                            yield TransferReceipt.ok(tx.txId(), new long[]{0L});
                        }
                        default -> null;
                    });
            var services = (ServicesManager) Proxy.newProxyInstance(
                    ServicesManager.class.getClassLoader(), new Class<?>[]{ServicesManager.class},
                    (_, method, args) -> "load".equals(method.getName()) && args[0] == EconomyLedgerService.class ? ledger : null);
            var server = (Server) Proxy.newProxyInstance(
                    Server.class.getClassLoader(), new Class<?>[]{Server.class},
                    (_, method, _) -> "getServicesManager".equals(method.getName()) ? services : null);
            this.plugin = (Plugin) Proxy.newProxyInstance(
                    Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getName" -> "AetherQuestsTest";
                        case "getSLF4JLogger" -> NOPLogger.NOP_LOGGER;
                        case "getServer" -> server;
                        case "isEnabled" -> true;
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> null;
                    });

            this.db = AetherDatabase.builder(dir, DatabaseConfig.sqlite("quests_test.db", "")).build();
            this.db.initialize();
            this.stateStore = new ScopedStateStore(db, clock);
            var hub = AetherServiceHub.forPlugin(plugin);
            this.bus = new TriggerBus(hub, plugin);
            this.scopes = new ScopeRegistry();
            var variables = new VariableRegistry();
            this.actions = new TriggerActionLibrary(plugin, bus, scopes, () -> stateStore, variables);
            bus.contextBridge(actions.contextBridge());
            var reg = bus.registrar(plugin);
            reg.declare("vanilla:block_break");
            reg.declare("vanilla:entity_kill");
            reg.declare("vanilla:fish_catch");
            reg.declare("vanilla:smelt_item");
            reg.declare("external:signal");
            reg.declare(RepetitiveChannel.PLAYER);
            reg.declare(RepetitiveChannel.SERVER);
            reg.declare(SpatialRegionChannel.REACH);
            reg.declare(SpatialRegionChannel.ENTER);
            reg.declare(SpatialRegionChannel.LEAVE);

            this.objectiveRegistry = new ObjectiveRegistry(hub);
            this.advancements = (AdvancementService) Proxy.newProxyInstance(
                    AdvancementService.class.getClassLoader(), new Class<?>[]{AdvancementService.class},
                    (_, method, args) -> switch (method.getName()) {
                        case "delivery" -> deliveryRouter;
                        case "teamPolicies" -> teamPolicies;
                        case "objectives" -> objectiveRegistry;
                        case "pinnedRef" -> pinnedRefs.get((UUID) args[0]);
                        case "setPinnedRef" -> {
                            UUID id = ((Player) args[0]).getUniqueId();
                            String ref = (String) args[1];
                            if (ref == null) pinnedRefs.remove(id);
                            else pinnedRefs.put(id, ref);
                            yield true;
                        }
                        case "view" -> advViews.get(String.valueOf(args[1]));
                        default -> null;
                    });
            this.modes = new ProgressModes(plugin, null, bus, scopes, actions, () -> stateStore,
                    db, advancements, config, clock, STUB_CODEC, false);
        }

        void setCoins(double amount) {
            balances.get("coins").set(Math.round(amount * 100.0));
        }

        long coinsMinor() {
            return balances.get("coins").get();
        }

        void setGems(long amount) {
            balances.get("gems").set(amount);
        }

        @Override
        public void close() throws Exception {
            modes.close();
            stateStore.close();
            bus.close();
            db.close();
            AetherServiceHub.closePluginScope(plugin);
        }
    }
}
