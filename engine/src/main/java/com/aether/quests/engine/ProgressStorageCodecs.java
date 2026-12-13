package com.aether.quests.engine;

import com.aether.advancement.delivery.RewardDisplay;
import com.aether.quests.api.QuestService;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Pure JSON/Base64 serialization codecs shared across {@link ProgressStorage},
 * {@link ClaimBoxStore}, and {@link PeriodLeaderboardStore}.
 */
final class ProgressStorageCodecs {

    private static final Logger LOG = LoggerFactory.getLogger(ProgressStorageCodecs.class);
    private static final Gson GSON = new Gson();

    private ProgressStorageCodecs() {}

    static String encodeDoubles(List<Double> values) {
        if (values == null || values.isEmpty()) return "[]";
        var arr = new JsonArray(values.size());
        for (Double v : values) arr.add(v == null ? 0.0 : v);
        return GSON.toJson(arr);
    }

    static List<Double> decodeDoubles(@Nullable String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) return List.of();
        try {
            JsonElement elem = JsonParser.parseString(json);
            if (!elem.isJsonArray()) return List.of();
            JsonArray arr = elem.getAsJsonArray();
            if (arr.isEmpty()) return List.of();
            var list = new ArrayList<Double>(arr.size());
            for (JsonElement item : arr) {
                list.add(item.getAsDouble());
            }
            return List.copyOf(list);
        } catch (RuntimeException invalid) {
            return List.of();
        }
    }

    static String encodeTitle(@Nullable String title) {
        return title == null ? "\"\"" : GSON.toJson(title);
    }

    static String decodeTitle(@Nullable String json) {
        if (json == null || json.isBlank()) return "";
        try {
            JsonElement elem = JsonParser.parseString(json);
            return elem.isJsonPrimitive() ? elem.getAsString() : json;
        } catch (RuntimeException ignored) {
            return json;
        }
    }

    static String encodeDisplays(@Nullable List<RewardDisplay> displays) {
        if (displays == null || displays.isEmpty()) return "[]";
        var arr = new JsonArray(displays.size());
        for (var d : displays) {
            var obj = new JsonObject();
            obj.addProperty("kind", d.kind());
            obj.addProperty("key", d.key());
            obj.addProperty("summary", d.summary());
            arr.add(obj);
        }
        return GSON.toJson(arr);
    }

    static List<RewardDisplay> decodeDisplays(@Nullable String json) {
        if (json == null || json.isBlank() || "[]".equals(json.trim())) return List.of();
        try {
            JsonElement elem = JsonParser.parseString(json);
            if (!elem.isJsonArray()) return List.of();
            JsonArray arr = elem.getAsJsonArray();
            var list = new ArrayList<RewardDisplay>(arr.size());
            for (JsonElement item : arr) {
                if (!item.isJsonObject()) continue;
                JsonObject obj = item.getAsJsonObject();
                String kind = obj.has("kind") ? obj.get("kind").getAsString() : "";
                String key = obj.has("key") ? obj.get("key").getAsString() : "";
                String summary = obj.has("summary") ? obj.get("summary").getAsString() : "";
                list.add(new RewardDisplay(kind, key, summary));
            }
            return List.copyOf(list);
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    static String encodeItems(@Nullable List<ItemStack> items, ProgressStorage.ItemCodec codec) {
        if (items == null || items.isEmpty()) return "[]";
        var arr = new JsonArray();
        for (ItemStack item : items) {
            if (item == null || item.isEmpty()) continue;
            int limit = Math.max(1, item.getMaxStackSize());
            int remaining = item.getAmount();
            while (remaining > 0) {
                int qty = Math.min(remaining, limit);
                byte[] bytes = codec.serialize(qty == item.getAmount() ? item : item.asQuantity(qty));
                arr.add(Base64.getEncoder().encodeToString(bytes));
                remaining -= qty;
            }
        }
        return GSON.toJson(arr);
    }

    static List<ItemStack> decodeItems(@Nullable String payloadJson, ProgressStorage.ItemCodec codec) {
        if (payloadJson == null || payloadJson.isBlank()) return List.of();
        String trimmed = payloadJson.trim();
        if ("[]".equals(trimmed)) return List.of();
        try {
            JsonElement elem = JsonParser.parseString(trimmed);
            if (!elem.isJsonArray()) return List.of();
            JsonArray arr = elem.getAsJsonArray();
            if (arr.isEmpty()) return List.of();
            var list = new ArrayList<ItemStack>(arr.size());
            for (JsonElement entry : arr) {
                if (!entry.isJsonPrimitive()) continue;
                String b64 = entry.getAsString();
                if (b64.isBlank()) continue;
                list.add(codec.deserialize(Base64.getDecoder().decode(b64)));
            }
            return List.copyOf(list);
        } catch (RuntimeException invalid) {
            LOG.warn("Failed to decode claim box items payload", invalid);
            return List.of();
        }
    }

    static String encodePoolJson(ProgressStorage.PoolAssignmentState state) {
        var obj = new JsonObject();
        obj.addProperty("generation", state.generation());
        var arr = new JsonArray(state.questIds().size());
        for (String id : state.questIds()) arr.add(id);
        obj.add("quests", arr);
        return GSON.toJson(obj);
    }

    static ProgressStorage.PoolAssignmentState decodePoolJson(@Nullable String json, long generatedAt) {
        if (json == null || json.isBlank()) return new ProgressStorage.PoolAssignmentState(List.of(), generatedAt, 0);
        try {
            JsonElement elem = JsonParser.parseString(json);
            if (elem.isJsonObject()) {
                JsonObject obj = elem.getAsJsonObject();
                int gen = obj.has("generation") ? obj.get("generation").getAsInt() : 0;
                var ids = new ArrayList<String>();
                if (obj.has("quests") && obj.get("quests").isJsonArray()) {
                    for (JsonElement q : obj.getAsJsonArray("quests")) ids.add(q.getAsString());
                }
                return new ProgressStorage.PoolAssignmentState(ids, generatedAt, gen);
            }
            if (elem.isJsonArray()) {
                var ids = new ArrayList<String>();
                for (JsonElement q : elem.getAsJsonArray()) ids.add(q.getAsString());
                return new ProgressStorage.PoolAssignmentState(ids, generatedAt, 0);
            }
        } catch (RuntimeException ignored) {
        }
        return new ProgressStorage.PoolAssignmentState(List.of(), generatedAt, 0);
    }

    static QuestService.Status parseStatus(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return QuestService.Status.AVAILABLE;
        try {
            return QuestService.Status.valueOf(raw);
        } catch (IllegalArgumentException invalid) {
            return QuestService.Status.AVAILABLE;
        }
    }

    static String sanitizeDisplayName(@Nullable String displayName, ProgressStorage.Owner owner) {
        String name = (displayName == null || displayName.isBlank()) ? owner.serializedId() : displayName.trim();
        return name.length() <= 96 ? name : name.substring(0, 96);
    }

    static long clampAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) return Long.MAX_VALUE;
        return r;
    }
}
