package com.aether.quests.engine;

/** Shared formatting helpers matching {@code OwnerIndexSnapshot} conventions for PAPI & HUD. */
final class ProgressFormatting {
    private ProgressFormatting() {}

    static String number(double value) {
        return value == (long) value ? Long.toString((long) value) : Double.toString(value);
    }

    static String percent(double current, double target) {
        if (target <= 0.0) return "0";
        double clamped = Math.clamp(current / target, 0.0, 1.0);
        return number(Math.round(clamped * 10000.0) / 100.0);
    }

    static String bar(double current, double target) {
        int filled = target <= 0.0 ? 0 : Math.clamp((int) Math.floor(current / target * 10.0), 0, 10);
        return "█".repeat(filled) + "░".repeat(10 - filled);
    }

    static String durationShort(long millis) {
        if (millis <= 0L) return "0s";
        long secs = (millis + 999L) / 1000L;
        long days = secs / 86_400L;
        secs %= 86_400L;
        long hours = secs / 3_600L;
        secs %= 3_600L;
        long mins = secs / 60L;
        secs %= 60L;
        var sb = new StringBuilder();
        if (days > 0) sb.append(days).append('d');
        if (hours > 0) sb.append(hours).append('h');
        if (mins > 0) sb.append(mins).append('m');
        if (secs > 0 || sb.isEmpty()) sb.append(secs).append('s');
        return sb.toString();
    }
}
