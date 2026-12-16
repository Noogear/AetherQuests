package com.aether.quests.plugin.ui;

import com.aether.advancement.config.AdvancementSchemaExporter;
import com.aether.objective.ObjectiveSchema;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ProgressSchemaExporter {
    private ProgressSchemaExporter() {}

    public static Path export(Path root) throws IOException {
        Path advFile = AdvancementSchemaExporter.export(root);
        Path directory = advFile.getParent();
        Files.createDirectories(directory);

        write(directory.resolve("challenges.schema.json"), ("""
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "title": "AetherQuests challenge or challenge tier",
                  "type": "object",
                  "oneOf": [
                    { "$ref": "#/$defs/tier" },
                    { "$ref": "#/$defs/challenge" }
                  ],
                  "$defs": {
                    "id": { "type": "string", "pattern": "^[a-z0-9_.:/-]{1,96}$", "maxLength": 96 },
                    "scope": { "enum": ["PLAYER", "ISLAND", "TEAM", "SERVER", "player", "island", "team", "server"] },
                    "stringOrList": { "oneOf": [{ "type": "string" }, { "type": "array", "items": { "type": "string" } }] },
                    "stringListOrCountMap": {
                      "oneOf": [
                        { "type": "string" },
                        { "type": "array", "items": { "type": "string" } },
                        { "type": "object", "additionalProperties": { "type": "number", "exclusiveMinimum": 0 } }
                      ]
                    },
                    "condition": {
                      "oneOf": [
                        { "type": "string" },
                        { "type": "boolean" },
                        { "type": "array", "items": { "$ref": "#/$defs/condition" } },
                        {
                          "type": "object",
                          "oneOf": [
                            { "required": ["all"], "properties": { "all": { "type": "array", "items": { "$ref": "#/$defs/condition" } } }, "additionalProperties": false },
                            { "required": ["any"], "properties": { "any": { "type": "array", "items": { "$ref": "#/$defs/condition" } } }, "additionalProperties": false },
                            { "required": ["not"], "properties": { "not": { "$ref": "#/$defs/condition" } }, "additionalProperties": false },
                            { "required": ["group"], "properties": { "group": { "type": "string" } }, "additionalProperties": false }
                          ]
                        }
                      ]
                    },
                    "objective": __OBJECTIVE_SCHEMA__,
                    "tier": {
                      "type": "object",
                      "required": ["id"],
                      "not": { "required": ["objectives"] },
                      "properties": {
                        "id": { "$ref": "#/$defs/id" },
                        "owner": { "type": "string" },
                        "order": { "type": "integer" },
                        "waiver": { "type": "integer", "minimum": 0 },
                        "scope": { "$ref": "#/$defs/scope" },
                        "requirements": { "$ref": "#/$defs/condition" },
                        "unlock-requirements": { "$ref": "#/$defs/condition" },
                        "tier-rewards": {},
                        "title": { "type": "string" },
                        "description": { "type": "string" },
                        "icon": { "type": "string" },
                        "locked-icon": { "type": "string" },
                        "enabled": { "type": "boolean" }
                      }
                    },
                    "challenge": {
                      "type": "object",
                      "required": ["id"],
                      "anyOf": [{ "required": ["objectives"] }, { "required": ["objective"] }],
                      "properties": {
                        "id": { "$ref": "#/$defs/id" },
                        "owner": { "type": "string" },
                        "tier": { "type": "string" },
                        "scope": { "$ref": "#/$defs/scope" },
                        "objective": { "$ref": "#/$defs/objective" },
                        "objectives": { "type": "array", "minItems": 1, "maxItems": 64, "items": { "$ref": "#/$defs/objective" } },
                        "atomic-submit": { "type": "boolean" },
                        "repeatable": { "type": "boolean" },
                        "max-times": { "type": "integer", "minimum": 0 },
                        "cooldown": { "oneOf": [{ "type": "string" }, { "type": "integer", "minimum": 0 }] },
                        "points": { "type": "integer", "minimum": 0 },
                        "first-rewards": {},
                        "rewards": {},
                        "repeat-rewards": {},
                        "on-complete": {},
                        "on-deny": {},
                        "on-cooldown": {},
                        "on-max-times": {},
                        "requirements": { "$ref": "#/$defs/condition" },
                        "min-online-ratio": { "type": "number", "minimum": 0, "maximum": 1 },
                        "leave-policy": { "enum": ["KEEP", "RESET_IF_INCOMPLETE", "RESET_ALWAYS", "keep", "reset-if-incomplete", "reset-always"] },
                        "disband-policy": { "enum": ["KEEP", "RESET", "keep", "reset"] },
                        "title": { "type": "string" },
                        "description": { "type": "string" },
                        "icon": { "type": "string" },
                        "enabled": { "type": "boolean" }
                      }
                    }
                  }
                }
                """).replace("__OBJECTIVE_SCHEMA__", ObjectiveSchema.OBJECTIVE_SCHEMA_JSON));

        write(directory.resolve("quests.schema.json"), ("""
                {
                  "$schema": "https://json-schema.org/draft/2020-12/schema",
                  "title": "AetherQuests quest, category, or rotation pool",
                  "type": "object",
                  "oneOf": [
                    { "$ref": "#/$defs/quest" },
                    { "$ref": "#/$defs/pool" },
                    { "$ref": "#/$defs/category" }
                  ],
                  "$defs": {
                    "id": { "type": "string", "pattern": "^[a-z0-9_.:/-]{1,96}$", "maxLength": 96 },
                    "scope": { "enum": ["PLAYER", "ISLAND", "TEAM", "SERVER", "player", "island", "team", "server"] },
                    "stringOrList": { "oneOf": [{ "type": "string" }, { "type": "array", "items": { "type": "string" } }] },
                    "stringListOrCountMap": {
                      "oneOf": [
                        { "type": "string" },
                        { "type": "array", "items": { "type": "string" } },
                        { "type": "object", "additionalProperties": { "type": "number", "exclusiveMinimum": 0 } }
                      ]
                    },
                    "condition": {
                      "oneOf": [
                        { "type": "string" },
                        { "type": "boolean" },
                        { "type": "array", "items": { "$ref": "#/$defs/condition" } },
                        {
                          "type": "object",
                          "oneOf": [
                            { "required": ["all"], "properties": { "all": { "type": "array", "items": { "$ref": "#/$defs/condition" } } }, "additionalProperties": false },
                            { "required": ["any"], "properties": { "any": { "type": "array", "items": { "$ref": "#/$defs/condition" } } }, "additionalProperties": false },
                            { "required": ["not"], "properties": { "not": { "$ref": "#/$defs/condition" } }, "additionalProperties": false },
                            { "required": ["group"], "properties": { "group": { "type": "string" } }, "additionalProperties": false }
                          ]
                        }
                      ]
                    },
                    "objective": __OBJECTIVE_SCHEMA__,
                    "timeWindow": {
                      "type": "object",
                      "properties": {
                        "from": { "type": "string" },
                        "until": { "type": "string" },
                        "start": { "type": "string" },
                        "end": { "type": "string" }
                      },
                      "additionalProperties": false
                    },
                    "stage": {
                      "type": "object",
                      "anyOf": [{ "required": ["objectives"] }, { "required": ["objective"] }],
                      "properties": {
                        "id": { "type": "string" },
                        "title": { "type": "string" },
                        "description": { "type": "string" },
                        "objective-mode": { "enum": ["ALL", "ANY", "MIN"] },
                        "min-objectives": { "type": "integer", "minimum": 1 },
                        "atomic-submit": { "type": "boolean" },
                        "objective": { "$ref": "#/$defs/objective" },
                        "objectives": { "type": "array", "minItems": 1, "maxItems": 64, "items": { "$ref": "#/$defs/objective" } },
                        "on-complete": {}
                      }
                    },
                    "category": {
                      "type": "object",
                      "required": ["id"],
                      "not": { "anyOf": [{ "required": ["stages"] }, { "required": ["schedule"] }, { "required": ["cron"] }] },
                      "properties": {
                        "id": { "$ref": "#/$defs/id" },
                        "owner": { "type": "string" },
                        "permission": { "type": "string" },
                        "quest-limit": { "type": "integer", "minimum": 0 },
                        "permission-limits": { "type": "object", "additionalProperties": { "type": "integer", "minimum": 0 } },
                        "requirements": { "$ref": "#/$defs/condition" },
                        "title": { "type": "string" },
                        "description": { "type": "string" },
                        "icon": { "type": "string" },
                        "enabled": { "type": "boolean" }
                      }
                    },
                    "quest": {
                      "type": "object",
                      "required": ["id", "stages"],
                      "properties": {
                        "id": { "$ref": "#/$defs/id" },
                        "owner": { "type": "string" },
                        "category": { "type": "string" },
                        "scope": { "$ref": "#/$defs/scope" },
                        "stages": { "type": "array", "minItems": 1, "items": { "$ref": "#/$defs/stage" } },
                        "atomic-submit": { "type": "boolean" },
                        "auto-start": { "type": "boolean" },
                        "cancellable": { "type": "boolean" },
                        "counts-towards-limit": { "type": "boolean" },
                        "time-limit": { "oneOf": [{ "type": "string" }, { "type": "integer", "minimum": 0 }] },
                        "time-window": { "$ref": "#/$defs/timeWindow" },
                        "repeatable": { "type": "boolean" },
                        "cooldown": { "oneOf": [{ "type": "string" }, { "type": "integer", "minimum": 0 }] },
                        "points": { "type": "integer", "minimum": 0 },
                        "requirements": { "$ref": "#/$defs/condition" },
                        "start-actions": {},
                        "cancel-actions": {},
                        "expiry-actions": {},
                        "rewards": {},
                        "on-deny": {},
                        "title": { "type": "string" },
                        "description": { "type": "string" },
                        "icon": { "type": "string" },
                        "enabled": { "type": "boolean" }
                      }
                    },
                    "pool": {
                      "type": "object",
                      "required": ["id"],
                      "anyOf": [{ "required": ["schedule"] }, { "required": ["cron"] }],
                      "properties": {
                        "id": { "$ref": "#/$defs/id" },
                        "owner": { "type": "string" },
                        "scope": { "$ref": "#/$defs/scope" },
                        "schedule": { "type": "string" },
                        "cron": { "type": "string" },
                        "draw-count": { "type": "integer", "minimum": 1 },
                        "picks": { "type": "integer", "minimum": 1 },
                        "no-repeat-last": { "type": "boolean" },
                        "enabled": { "type": "boolean" },
                        "entries": {
                          "oneOf": [
                            {
                              "type": "array",
                              "minItems": 1,
                              "items": {
                                "oneOf": [
                                  { "type": "string" },
                                  {
                                    "type": "object",
                                    "properties": {
                                      "quest": { "type": "string" },
                                      "quest-id": { "type": "string" },
                                      "id": { "type": "string" },
                                      "weight": { "type": "number", "exclusiveMinimum": 0 }
                                    }
                                  }
                                ]
                              }
                            },
                            { "type": "object", "additionalProperties": { "type": "number", "exclusiveMinimum": 0 } }
                          ]
                        },
                        "quests": { "type": "object", "additionalProperties": { "type": "number", "exclusiveMinimum": 0 } }
                      }
                    }
                  }
                }
                """).replace("__OBJECTIVE_SCHEMA__", ObjectiveSchema.OBJECTIVE_SCHEMA_JSON));
        return directory;
    }

    private static void write(Path file, String schema) throws IOException {
        Files.writeString(file, schema, StandardCharsets.UTF_8);
    }
}
