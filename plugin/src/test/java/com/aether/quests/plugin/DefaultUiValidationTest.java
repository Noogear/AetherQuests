package com.aether.quests.plugin;

import com.aether.config.core.ConfigManager;
import com.aether.config.diagnostic.ConfigDiagnostics;
import com.aether.config.node.ConfigNode;
import com.aether.config.paper.MessageBundle;
import com.aether.config.yaml.YamlFormat;
import com.aether.quests.plugin.ui.AchievementUiHost;
import com.aether.quests.plugin.ui.ProgressSchemaExporter;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

class DefaultUiValidationTest {
    @Test
    void allSevenMenusAndFourDialogsValidateWithZeroDiagnostics() throws Exception {
        Path root = Path.of("src/main/resources");
        var config = ConfigManager.builder().format(YamlFormat.create()).build();
        var messages = MessageBundle.builder(config, root.resolve("lang"))
                .defaultLocale(Locale.SIMPLIFIED_CHINESE)
                .load();
        assertFalse(messages.diagnostics().hasErrors(), () -> messages.diagnostics().formatAll());

        var report = AchievementUiHost.validateUiStatic(root, config, messages);
        assertTrue(report.ok(), () -> "UI validation errors:\n" + report.formatSummary());
        assertFalse(report.hasWarnings(), () -> "UI validation warnings:\n" + report.formatSummary());
    }

    @Test
    void zhCnAndEnUsHaveFullKeyParity() throws Exception {
        Path langDir = Path.of("src/main/resources/lang");
        Set<String> zhKeys = flattenLeafKeys(langDir.resolve("zh_CN.yml"));
        Set<String> enKeys = flattenLeafKeys(langDir.resolve("en_US.yml"));

        Set<String> missingInEn = new TreeSet<>(zhKeys);
        missingInEn.removeAll(enKeys);
        Set<String> missingInZh = new TreeSet<>(enKeys);
        missingInZh.removeAll(zhKeys);

        assertTrue(missingInEn.isEmpty(), () -> "Keys missing in en_US.yml: " + missingInEn);
        assertTrue(missingInZh.isEmpty(), () -> "Keys missing in zh_CN.yml: " + missingInZh);
        assertFalse(zhKeys.isEmpty());
    }

    @Test
    void exportsAllThreeValidJsonSchemasSupportingBlocksMapAndStructuredCondition(@TempDir Path tempDir) throws Exception {
        Path schemaDir = ProgressSchemaExporter.export(tempDir);

        for (String name : java.util.List.of("achievements.schema.json", "challenges.schema.json", "quests.schema.json")) {
            Path file = schemaDir.resolve(name);
            assertTrue(Files.isRegularFile(file), "Missing exported schema: " + name);
            String json = Files.readString(file, StandardCharsets.UTF_8);
            JsonObject parsed = JsonParser.parseString(json).getAsJsonObject();
            assertEquals("https://json-schema.org/draft/2020-12/schema", parsed.get("$schema").getAsString());

            JsonObject defs = parsed.getAsJsonObject("$defs");
            assertNotNull(defs, name + " missing $defs");
            assertTrue(defs.has("stringListOrCountMap"), name + " must support blocks map syntax");
            assertTrue(defs.has("condition"), name + " must support structured condition");

            String defsText = defs.toString();
            assertTrue(defsText.contains("\"all\""), name + " condition must support all");
            assertTrue(defsText.contains("\"any\""), name + " condition must support any");
            assertTrue(defsText.contains("\"not\""), name + " condition must support not");
            assertTrue(defsText.contains("\"group\""), name + " condition must support group");
            assertTrue(defsText.contains("\"blocks\""), name + " objective must define blocks");
        }

        String questsSchema = Files.readString(schemaDir.resolve("quests.schema.json"), StandardCharsets.UTF_8);
        assertTrue(questsSchema.contains("\"from\""));
        assertTrue(questsSchema.contains("\"until\""));
        assertTrue(questsSchema.contains("\"time-window\""));
        assertTrue(questsSchema.contains("\"atomic-submit\""));
        assertTrue(questsSchema.contains("\"currency\""));
        assertTrue(questsSchema.contains("\"radius\""));
        assertTrue(questsSchema.contains("\"world\""));

        String challengesSchema = Files.readString(schemaDir.resolve("challenges.schema.json"), StandardCharsets.UTF_8);
        assertTrue(challengesSchema.contains("\"locked-icon\""));
        assertTrue(challengesSchema.contains("\"atomic-submit\""));
        assertTrue(challengesSchema.contains("\"leave-policy\""));
        assertTrue(challengesSchema.contains("\"world\""));
        assertTrue(challengesSchema.contains("\"region\""));
    }

    private static Set<String> flattenLeafKeys(Path file) throws Exception {
        ConfigNode.MapNode root;
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            root = YamlFormat.create().parse(file.getFileName().toString(), reader, new ConfigDiagnostics());
        }
        var keys = new TreeSet<String>();
        collectLeaves("", root, keys);
        return keys;
    }

    private static void collectLeaves(String prefix, ConfigNode.MapNode section, Set<String> out) {
        for (var entry : section.entries().entrySet()) {
            String full = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            if (entry.getValue().value() instanceof ConfigNode.MapNode nested) {
                collectLeaves(full, nested, out);
            } else {
                out.add(full);
            }
        }
    }
}
