package org.Cry_Legende.sHInventoryPages.history;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetentionTest {

    private static Retention.Row row(long id, String reason, long created) {
        return new Retention.Row(id, reason, created);
    }

    @Test
    void keepsTheNewestOfEachReason() {
        List<Retention.Row> rows = List.of(row(1, "join", 100), row(2, "quit", 100), row(3, "join", 100), row(4, "join", 100),
            row(5, "quit", 100), row(6, "join", 100));
        List<Long> expired = Retention.expired(rows, reason -> 2, 0);
        assertEquals(Set.of(1L, 3L), Set.copyOf(expired));
    }

    @Test
    void countsDifferPerReason() {
        Map<String, Integer> keep = Map.of("join", 1, "death", 3);
        List<Retention.Row> rows = List.of(row(1, "join", 5), row(2, "join", 5), row(3, "death", 5), row(4, "death", 5));
        assertEquals(List.of(1L), Retention.expired(rows, keep::get, 0));
    }

    @Test
    void zeroKeepsNothingOfThatReason() {
        List<Retention.Row> rows = List.of(row(1, "death", 5), row(2, "join", 5));
        assertEquals(List.of(1L), Retention.expired(rows, reason -> reason.equals("death") ? 0 : 5, 0));
    }

    @Test
    void oldBackupsLeaveEvenWhenWithinTheCount() {
        List<Retention.Row> rows = List.of(row(1, "join", 50), row(2, "join", 150));
        assertEquals(List.of(1L), Retention.expired(rows, reason -> 10, 100));
    }

    @Test
    void nothingToDeleteGivesAnEmptyList() {
        assertTrue(Retention.expired(List.of(row(1, "join", 500)), reason -> 3, 100).isEmpty());
        assertTrue(Retention.expired(List.of(), reason -> 3, 100).isEmpty());
    }
}
