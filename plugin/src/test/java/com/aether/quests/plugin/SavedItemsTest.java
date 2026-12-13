package com.aether.quests.plugin;

import com.aether.item.CustomItemRegistry;
import com.aether.item.ItemComponents;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SavedItemsTest {
    private static final class StubItemStack extends ItemStack {
        private final Material type;
        private int amount;

        StubItemStack(Material type, int amount) {
            this.type = type;
            this.amount = amount;
        }

        @Override public Material getType() { return type; }
        @Override public int getAmount() { return amount; }
        @Override public void setAmount(int amount) { this.amount = amount; }
        @Override public boolean isEmpty() { return ItemComponents.isAir(type) || amount <= 0; }
        @Override public boolean hasItemMeta() { return false; }
        @Override public @Nullable ItemMeta getItemMeta() { return null; }
        @Override public ItemStack clone() { return new StubItemStack(type, amount); }
        @Override public ItemStack asQuantity(int qty) { return new StubItemStack(type, qty); }
        @Override public boolean isSimilar(@Nullable ItemStack other) {
            return other != null && other.getType() == type && !other.hasItemMeta();
        }
    }

    private static final SavedItems.ItemSerializer STUB_SERIALIZER = new SavedItems.ItemSerializer() {
        @Override
        public byte[] serialize(ItemStack stack) {
            return (stack.getType().name() + ":" + stack.getAmount()).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public ItemStack deserialize(byte[] bytes) {
            String[] parts = new String(bytes, StandardCharsets.UTF_8).split(":");
            return new StubItemStack(Material.valueOf(parts[0]), Integer.parseInt(parts[1]));
        }
    };

    @Test
    void saveRemoveReloadAndCloseRefreshCustomItemRegistryEpochAndCreateParentDirs(@TempDir Path tempDir) throws Exception {
        Path nestedRoot = tempDir.resolve("nested/data/root");
        assertFalse(Files.exists(nestedRoot));

        long epoch0 = CustomItemRegistry.epoch();
        try (var saved = new SavedItems(nestedRoot, STUB_SERIALIZER)) {
            long epochAfterInit = CustomItemRegistry.epoch();
            assertTrue(epochAfterInit > epoch0, "Initial load must register provider and bump epoch");
            assertEquals(List.of(), saved.ids());

            // Save creates missing parent directories and persists atomically
            saved.save("Emerald_Gem", new StubItemStack(Material.EMERALD, 16));
            long epochAfterSave = CustomItemRegistry.epoch();
            assertTrue(epochAfterSave > epochAfterInit, "save must bump CustomItemRegistry epoch");
            assertTrue(Files.isRegularFile(nestedRoot.resolve("saved_items.yml")));
            assertEquals(List.of("emerald_gem"), saved.ids());

            var built = saved.buildItem("emerald_gem");
            assertNotNull(built);
            assertEquals(Material.EMERALD, built.getType());
            assertEquals(1, built.getAmount());
            assertTrue(CustomItemRegistry.hasPrefix("saved:emerald_gem"));
            assertNotNull(CustomItemRegistry.build("saved:emerald_gem"));
            assertTrue(saved.matchesItem(new StubItemStack(Material.EMERALD, 64), "emerald_gem"));

            // Async save & reload
            saved.saveAsync("diamond_relic", new StubItemStack(Material.DIAMOND, 3)).get(5, TimeUnit.SECONDS);
            long epochAfterAsyncSave = CustomItemRegistry.epoch();
            assertTrue(epochAfterAsyncSave > epochAfterSave);
            assertEquals(List.of("diamond_relic", "emerald_gem"), saved.ids());

            saved.reloadAsync().get(5, TimeUnit.SECONDS);
            long epochAfterReload = CustomItemRegistry.epoch();
            assertTrue(epochAfterReload > epochAfterAsyncSave);
            assertEquals(List.of("diamond_relic", "emerald_gem"), saved.ids());

            // Remove
            assertTrue(saved.removeAsync("emerald_gem").get(5, TimeUnit.SECONDS));
            long epochAfterRemove = CustomItemRegistry.epoch();
            assertTrue(epochAfterRemove > epochAfterReload);
            assertEquals(List.of("diamond_relic"), saved.ids());
            assertFalse(saved.remove("nonexistent"));
        }

        long epochAfterClose = CustomItemRegistry.epoch();
        assertFalse(CustomItemRegistry.hasPrefix("saved:diamond_relic"));
        assertTrue(epochAfterClose > epoch0);
    }
}
