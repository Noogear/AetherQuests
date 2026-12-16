package com.aether.quests.plugin;

import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigDocument;
import com.aether.config.node.ConfigNode;
import com.aether.config.yaml.YamlFormat;
import com.aether.item.CustomItemProvider;
import com.aether.item.CustomItemRegistry;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public final class SavedItems implements CustomItemProvider, AutoCloseable {
    interface ItemSerializer {
        byte[] serialize(ItemStack stack);
        ItemStack deserialize(byte[] bytes);

        ItemSerializer PAPER = new ItemSerializer() {
            @Override public byte[] serialize(ItemStack stack) { return stack.serializeAsBytes(); }
            @Override public ItemStack deserialize(byte[] bytes) { return ItemStack.deserializeBytes(bytes); }
        };
    }

    private static final Pattern ID = Pattern.compile("[a-z0-9_-]{1,64}");
    private static final YamlFormat YAML = YamlFormat.create();

    private final Path file;
    private final ItemSerializer serializer;
    private final ExecutorService ioExecutor;
    private volatile Map<String, ItemStack> items = Map.of();
    private volatile boolean active;
    private volatile boolean closed;

    public SavedItems(Path root) throws IOException {
        this(root, ItemSerializer.PAPER);
    }

    SavedItems(Path root, ItemSerializer serializer) throws IOException {
        this.file = Objects.requireNonNull(root, "root").resolve("saved_items.yml");
        this.serializer = Objects.requireNonNull(serializer, "serializer");
        this.ioExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "aetherquests-saved-items-io");
            t.setDaemon(true);
            return t;
        });
        reload();
    }

    public Map<String, ItemStack> parseFromDisk() throws IOException {
        var map = new TreeMap<String, ItemStack>();
        if (Files.exists(file)) {
            ConfigDiagnostics diag = new ConfigDiagnostics();
            ConfigNode.MapNode rootNode;
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                rootNode = YAML.parse(file.getFileName().toString(), reader, diag);
            }
            if (diag.hasErrors()) {
                throw new IllegalArgumentException("Invalid saved_items.yml: " + diag.formatAll());
            }
            for (var entry : rootNode.entries().entrySet()) {
                String key = entry.getKey();
                String id = normalize(key);
                Object raw = entry.getValue().value().rawValue();
                String data = raw instanceof String s ? s : null;
                if (data == null || data.isBlank()) {
                    throw new IllegalArgumentException("Invalid saved item: " + key);
                }
                ItemStack item = serializer.deserialize(Base64.getDecoder().decode(data));
                if (item == null || item.isEmpty() || map.putIfAbsent(id, item.asQuantity(1)) != null) {
                    throw new IllegalArgumentException("Invalid or duplicate saved item: " + key);
                }
            }
        }
        return map;
    }

    public synchronized void commitParsed(Map<String, ItemStack> parsed) {
        if (closed) throw new IllegalStateException("SavedItems is closed");
        publish(parsed);
    }

    public synchronized void reload() throws IOException {
        if (closed) throw new IllegalStateException("SavedItems is closed");
        publish(parseFromDisk());
    }

    public CompletableFuture<Void> reloadAsync() {
        return CompletableFuture.runAsync(() -> {
            try {
                reload();
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    public synchronized void save(String id, ItemStack item) throws IOException {
        if (closed) throw new IllegalStateException("SavedItems is closed");
        String normalized = normalize(id);
        if (item == null || item.isEmpty()) throw new IllegalArgumentException("Cannot save an empty item");
        var next = new TreeMap<>(items);
        next.put(normalized, item.asQuantity(1));
        write(next);
    }

    public CompletableFuture<Void> saveAsync(String id, ItemStack clonedSnapshot) {
        String normalized = normalize(id);
        if (clonedSnapshot == null || clonedSnapshot.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Cannot save an empty item"));
        }
        ItemStack snapshot = clonedSnapshot.clone().asQuantity(1);
        return CompletableFuture.runAsync(() -> {
            try {
                save(normalized, snapshot);
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    public synchronized boolean remove(String id) throws IOException {
        if (closed) throw new IllegalStateException("SavedItems is closed");
        String normalized = normalize(id);
        var next = new TreeMap<>(items);
        if (next.remove(normalized) == null) return false;
        write(next);
        return true;
    }

    public CompletableFuture<Boolean> removeAsync(String id) {
        String normalized;
        try {
            normalized = normalize(id);
        } catch (IllegalArgumentException invalid) {
            return CompletableFuture.failedFuture(invalid);
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                return remove(normalized);
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        }, ioExecutor);
    }

    public List<String> ids() {
        return items.keySet().stream().sorted().toList();
    }

    public Map<String, ItemStack> snapshot() {
        return items;
    }

    private void write(Map<String, ItemStack> next) throws IOException {
        Map<String, Object> serialized = new LinkedHashMap<>();
        next.forEach((id, item) -> serialized.put(id, Base64.getEncoder().encodeToString(serializer.serialize(item))));
        ConfigNode.MapNode node = (ConfigNode.MapNode) ConfigDocument.toNode(serialized);
        StringWriter writer = new StringWriter(256);
        YAML.write(node, writer);

        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path staging = Files.createTempFile(parent != null ? parent : Path.of("."), "saved-items-", ".tmp");
        try {
            Files.writeString(staging, writer.toString(), StandardCharsets.UTF_8);
            try {
                Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException moveError) {
                Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(staging);
        }
        publish(next);
    }

    private void publish(Map<String, ItemStack> next) {
        items = Map.copyOf(next);
        active = true;
        CustomItemRegistry.register(this);
    }

    @Override public String namespace() { return "saved"; }
    @Override public boolean isAvailable() { return active; }
    @Override public boolean matchesPlainItems() { return true; }
    @Override public java.util.Collection<String> knownItemIds() { return ids(); }
    @Override public @Nullable String identifyItem(ItemStack stack) { return null; }

    @Override public @Nullable ItemStack buildItem(String id) {
        if (id == null) return null;
        var item = items.get(id.toLowerCase(Locale.ROOT));
        return item == null ? null : item.clone();
    }

    @Override public boolean matchesItem(ItemStack stack, String id) {
        if (stack == null || id == null) return false;
        var item = items.get(id.toLowerCase(Locale.ROOT));
        return item != null && item.isSimilar(stack);
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        active = false;
        CustomItemRegistry.unregister(namespace());
        items = Map.of();
        ioExecutor.shutdownNow();
    }

    public static String normalize(String id) {
        if (id == null) throw new IllegalArgumentException("Saved item ID must not be null");
        String key = id.trim().toLowerCase(Locale.ROOT);
        if (!ID.matcher(key).matches()) throw new IllegalArgumentException("Invalid saved item ID: " + id);
        return key;
    }
}
