package com.aether.quests.engine;

import com.aether.quests.api.QuestService.PoolEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RotationSchedulerTest {
    @Test
    void excludesPreviousAssignmentsUnlessTheyAreNeeded() {
        var random = new Random(24);
        var entries = List.of(new PoolEntry("a", 20.0), new PoolEntry("b", 1.0), new PoolEntry("c", 2.0));
        assertEquals(List.of("b"), RotationScheduler.draw(entries, 1, Set.of("a", "c"), random));
        var selected = RotationScheduler.draw(entries, 3, Set.of("a", "c"), random);
        assertEquals("b", selected.getFirst());
        assertEquals(3, selected.stream().distinct().count());
    }

    @Test
    void computesStrictNextDailyWeeklyAndSeasonBoundaries() {
        var now = Instant.parse("2026-12-10T00:00:00Z").toEpochMilli();
        assertEquals(Instant.parse("2026-12-11T00:00:00Z").toEpochMilli(),
                RotationWindow.parse("cron:0 0 * * *", ZoneOffset.UTC).nextResetAfter(now));
        assertEquals(Instant.parse("2026-12-14T00:00:00Z").toEpochMilli(),
                RotationWindow.parse("cron:0 0 * * 1", ZoneOffset.UTC).nextResetAfter(now));
        assertEquals(Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(),
                RotationWindow.parse("cron:0 0 1 1,4,7,10 *", ZoneOffset.UTC).nextResetAfter(now));
    }
}
