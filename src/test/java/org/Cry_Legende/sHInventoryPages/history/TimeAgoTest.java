package org.Cry_Legende.sHInventoryPages.history;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TimeAgoTest {

    private static String ago(long millis) {
        return TimeAgo.format(millis, "à l'instant", "il y a %n% min", "il y a %n% h", "il y a %n% j");
    }

    @Test
    void picksOneUnit() {
        assertEquals("à l'instant", ago(30_000));
        assertEquals("il y a 1 min", ago(60_000));
        assertEquals("il y a 59 min", ago(59 * 60_000L));
        assertEquals("il y a 2 h", ago(2 * 3_600_000L + 1_000));
        assertEquals("il y a 23 h", ago(23 * 3_600_000L));
        assertEquals("il y a 3 j", ago(3 * 86_400_000L + 5_000));
    }

    @Test
    void aClockInTheFutureIsNow() {
        assertEquals("à l'instant", ago(-5_000));
    }
}
