package com.aether.quests.engine;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic reset schedule supporting:
 * <ul>
 *   <li>Shorthand keywords: {@code daily}, {@code weekly}, {@code monthly}</li>
 *   <li>Shorthand durations: {@code 30m}, {@code 4h}, {@code 12h}, {@code 7d}, {@code 2w}</li>
 *   <li>Standard 5- or 6-field Cron expressions (with or without {@code cron:} prefix),
 *       including named months ({@code JAN}–{@code DEC}) and weekdays ({@code MON}–{@code SUN})</li>
 * </ul>
 * Always returns a strict future instant ({@code > now}).
 */
public final class RotationWindow {
    private static final Map<String, Integer> MONTH_NAMES = Map.ofEntries(
            Map.entry("JAN", 1), Map.entry("FEB", 2), Map.entry("MAR", 3), Map.entry("APR", 4),
            Map.entry("MAY", 5), Map.entry("JUN", 6), Map.entry("JUL", 7), Map.entry("AUG", 8),
            Map.entry("SEP", 9), Map.entry("OCT", 10), Map.entry("NOV", 11), Map.entry("DEC", 12)
    );
    private static final Map<String, Integer> DOW_NAMES = Map.of(
            "SUN", 0, "MON", 1, "TUE", 2, "WED", 3, "THU", 4, "FRI", 5, "SAT", 6
    );

    private final String spec;
    private final ZoneId zone;
    private final long fixedDurationMs;
    private final CronMatcher cron;

    private RotationWindow(String spec, ZoneId zone, long fixedDurationMs, CronMatcher cron) {
        this.spec = spec;
        this.zone = zone;
        this.fixedDurationMs = fixedDurationMs;
        this.cron = cron;
    }

    public static RotationWindow parse(String rawSpec) {
        return parse(rawSpec, ZoneId.systemDefault());
    }

    public static RotationWindow parse(String rawSpec, ZoneId zone) {
        Objects.requireNonNull(rawSpec, "spec");
        Objects.requireNonNull(zone, "zone");
        String trimmed = rawSpec.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Empty rotation schedule");
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("cron:")) {
            String expr = trimmed.substring(5).trim();
            return new RotationWindow(trimmed, zone, 0L, CronMatcher.parse(expr));
        }
        if (lower.equals("daily") || lower.equals("1d")) {
            return new RotationWindow(trimmed, zone, Duration.ofDays(1).toMillis(), null);
        }
        if (lower.equals("weekly") || lower.equals("1w")) {
            return new RotationWindow(trimmed, zone, Duration.ofDays(7).toMillis(), null);
        }
        if (lower.equals("monthly")) {
            return new RotationWindow(trimmed, zone, 0L, CronMatcher.parse("0 0 0 1 * *"));
        }
        // Automatically detect bare 5- or 6-field cron expressions without requiring "cron:" prefix
        if (trimmed.indexOf(' ') >= 0 || trimmed.indexOf('\t') >= 0) {
            return new RotationWindow(trimmed, zone, 0L, CronMatcher.parse(trimmed));
        }
        long durationMs = parseDurationMs(lower);
        if (durationMs <= 0L) {
            throw new IllegalArgumentException("Invalid rotation duration: " + rawSpec);
        }
        return new RotationWindow(trimmed, zone, durationMs, null);
    }

    public String spec() {
        return spec;
    }

    public ZoneId zone() {
        return zone;
    }

    public boolean isCron() {
        return cron != null;
    }

    /** Returns the strict next trigger timestamp in epoch millis ({@code > nowMs}). */
    public long nextResetAfter(long nowMs) {
        if (cron != null) {
            return cron.nextAfter(Instant.ofEpochMilli(nowMs), zone).toEpochMilli();
        }
        long period = fixedDurationMs;
        long next = (Math.floorDiv(nowMs, period) + 1L) * period;
        return next <= nowMs ? nowMs + period : next;
    }

    /** Returns a stable bucket identifier for the window currently containing {@code nowMs}. */
    public long windowIndexAt(long nowMs) {
        if (cron != null) {
            return nextResetAfter(nowMs);
        }
        return Math.floorDiv(nowMs, fixedDurationMs);
    }

    public static long parseDurationMs(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.length() < 2) {
            throw new IllegalArgumentException("Invalid duration: " + raw);
        }
        if (s.endsWith("ms")) {
            long value = Long.parseLong(s.substring(0, s.length() - 2).trim());
            if (value <= 0L) throw new IllegalArgumentException("Non-positive duration: " + raw);
            return value;
        }
        char unit = s.charAt(s.length() - 1);
        long value = Long.parseLong(s.substring(0, s.length() - 1).trim());
        if (value <= 0L) throw new IllegalArgumentException("Non-positive duration: " + raw);
        return switch (unit) {
            case 's' -> Duration.ofSeconds(value).toMillis();
            case 'm' -> Duration.ofMinutes(value).toMillis();
            case 'h' -> Duration.ofHours(value).toMillis();
            case 'd' -> Duration.ofDays(value).toMillis();
            case 'w' -> Duration.ofDays(Math.multiplyExact(value, 7L)).toMillis();
            default -> throw new IllegalArgumentException("Unknown duration unit in: " + raw);
        };
    }

    private static final class CronMatcher {
        private final BitSet seconds;
        private final BitSet minutes;
        private final BitSet hours;
        private final BitSet daysOfMonth;
        private final BitSet months;
        private final BitSet daysOfWeek; // 1=Mon..7=Sun (ISO)
        private final boolean anyDom;
        private final boolean anyDow;

        private CronMatcher(BitSet seconds, BitSet minutes, BitSet hours,
                            BitSet daysOfMonth, BitSet months, BitSet daysOfWeek,
                            boolean anyDom, boolean anyDow) {
            this.seconds = seconds;
            this.minutes = minutes;
            this.hours = hours;
            this.daysOfMonth = daysOfMonth;
            this.months = months;
            this.daysOfWeek = daysOfWeek;
            this.anyDom = anyDom;
            this.anyDow = anyDow;
        }

        static CronMatcher parse(String expr) {
            String[] parts = expr.trim().split("\\s+");
            if (parts.length != 5 && parts.length != 6) {
                throw new IllegalArgumentException("Cron must have 5 or 6 fields: " + expr);
            }
            int off = parts.length == 6 ? 1 : 0;
            BitSet sec = off == 1 ? parseField(parts[0], 0, 59, false, false) : singleBit(0);
            BitSet min = parseField(parts[off], 0, 59, false, false);
            BitSet hr = parseField(parts[off + 1], 0, 23, false, false);
            String domStr = parts[off + 2];
            BitSet dom = parseField(domStr, 1, 31, false, false);
            BitSet mon = parseField(parts[off + 3], 1, 12, true, false);
            String dowStr = parts[off + 4];
            BitSet dow = parseField(dowStr, 0, 7, false, true);
            boolean anyDom = domStr.equals("*") || domStr.equals("?");
            boolean anyDow = dowStr.equals("*") || dowStr.equals("?");
            return new CronMatcher(sec, min, hr, dom, mon, dow, anyDom, anyDow);
        }

        Instant nextAfter(Instant now, ZoneId zone) {
            ZonedDateTime t = now.atZone(zone).truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
            int maxYear = t.getYear() + 5;
            while (t.getYear() <= maxYear) {
                int month = t.getMonthValue();
                if (!months.get(month)) {
                    int nextMonth = months.nextSetBit(month + 1);
                    t = nextMonth < 0
                            ? t.withYear(t.getYear() + 1).withMonth(months.nextSetBit(1)).withDayOfMonth(1).withHour(0).withMinute(0).withSecond(0)
                            : t.withMonth(nextMonth).withDayOfMonth(1).withHour(0).withMinute(0).withSecond(0);
                    continue;
                }
                if (!matchesDay(t)) {
                    t = t.plusDays(1).withHour(0).withMinute(0).withSecond(0);
                    continue;
                }
                int hour = t.getHour();
                if (!hours.get(hour)) {
                    int nextHour = hours.nextSetBit(hour + 1);
                    t = nextHour < 0
                            ? t.plusDays(1).withHour(0).withMinute(0).withSecond(0)
                            : t.withHour(nextHour).withMinute(0).withSecond(0);
                    continue;
                }
                int minute = t.getMinute();
                if (!minutes.get(minute)) {
                    int nextMin = minutes.nextSetBit(minute + 1);
                    t = nextMin < 0
                            ? t.plusHours(1).withMinute(0).withSecond(0)
                            : t.withMinute(nextMin).withSecond(0);
                    continue;
                }
                int second = t.getSecond();
                if (!seconds.get(second)) {
                    int nextSec = seconds.nextSetBit(second + 1);
                    t = nextSec < 0
                            ? t.plusMinutes(1).withSecond(0)
                            : t.withSecond(nextSec);
                    continue;
                }
                return t.toInstant();
            }
            throw new IllegalStateException("Cron expression never triggers within 5 years");
        }

        private boolean matchesDay(ZonedDateTime t) {
            boolean domMatch = daysOfMonth.get(t.getDayOfMonth());
            boolean dowMatch = daysOfWeek.get(t.getDayOfWeek().getValue());
            if (anyDom && anyDow) return true;
            if (anyDom) return dowMatch;
            if (anyDow) return domMatch;
            return domMatch || dowMatch;
        }

        private static BitSet singleBit(int v) {
            BitSet bs = new BitSet(60);
            bs.set(v);
            return bs;
        }

        private static BitSet parseField(String field, int min, int max, boolean monthField, boolean dayOfWeek) {
            BitSet bs = new BitSet(max + 2);
            if (field.equals("*") || field.equals("?")) {
                if (dayOfWeek) {
                    for (int i = 1; i <= 7; i++) bs.set(i);
                } else {
                    bs.set(min, max + 1);
                }
                return bs;
            }
            for (String token : field.split(",")) {
                int step = 1;
                String range = token.trim();
                int slash = range.indexOf('/');
                if (slash >= 0) {
                    step = Integer.parseInt(range.substring(slash + 1).trim());
                    range = range.substring(0, slash).trim();
                    if (step <= 0) throw new IllegalArgumentException("Invalid cron step: " + field);
                }
                int start;
                int end;
                if (range.equals("*") || range.equals("?")) {
                    start = dayOfWeek ? 1 : min;
                    end = max;
                } else {
                    int dash = range.indexOf('-');
                    if (dash >= 0) {
                        String left = range.substring(0, dash).trim();
                        String right = range.substring(dash + 1).trim();
                        start = parseToken(left, monthField, dayOfWeek, false);
                        end = parseToken(right, monthField, dayOfWeek, true);
                    } else {
                        start = parseToken(range, monthField, dayOfWeek, false);
                        end = slash >= 0 ? max : start;
                    }
                }
                if (start < min || end > max) {
                    throw new IllegalArgumentException("Cron range out of bounds [" + min + "," + max + "]: " + field);
                }
                if (start <= end) {
                    for (int v = start; v <= end; v += step) {
                        bs.set(dayOfWeek && v == 0 ? 7 : v);
                    }
                } else if (dayOfWeek) {
                    // Wrap-around weekday range (e.g. FRI-MON -> 5,6,7,1)
                    int normStart = start == 0 ? 7 : start;
                    int normEnd = end == 0 ? 7 : end;
                    for (int offset = 0; ; offset += step) {
                        int v = ((normStart - 1 + offset) % 7) + 1;
                        bs.set(v);
                        int span = normEnd >= normStart ? normEnd - normStart : (7 - normStart) + normEnd;
                        if (offset + step > span) break;
                    }
                } else {
                    throw new IllegalArgumentException("Cron range start > end: " + field);
                }
            }
            if (bs.isEmpty()) throw new IllegalArgumentException("Empty cron field: " + field);
            return bs;
        }

        private static int parseToken(String token, boolean monthField, boolean dayOfWeek, boolean rangeEnd) {
            String upper = token.toUpperCase(Locale.ROOT);
            if (monthField) {
                Integer named = MONTH_NAMES.get(upper);
                if (named != null) return named;
            }
            if (dayOfWeek) {
                Integer named = DOW_NAMES.get(upper);
                if (named != null) {
                    // Treat SUN as 7 when used as range end (e.g. FRI-SUN -> 5..7)
                    return named == 0 && rangeEnd ? 7 : named;
                }
            }
            return Integer.parseInt(upper);
        }
    }
}
