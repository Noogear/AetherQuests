package com.aether.quests.plugin;

import org.jetbrains.annotations.Nullable;

import java.util.Locale;

public enum ReloadScope {
    ALL,
    ACHIEVEMENTS,
    CHALLENGES,
    QUESTS,
    ITEMS,
    UI,
    LANG;

    public static @Nullable ReloadScope parse(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return ALL;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "all" -> ALL;
            case "achievements", "advancements", "adv" -> ACHIEVEMENTS;
            case "challenges", "chl" -> CHALLENGES;
            case "quests", "qst" -> QUESTS;
            case "items", "saved-items", "saved_items" -> ITEMS;
            case "ui", "menus", "dialogs" -> UI;
            case "lang", "messages", "i18n" -> LANG;
            default -> null;
        };
    }
}
