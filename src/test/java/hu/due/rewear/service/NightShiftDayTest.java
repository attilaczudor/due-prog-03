package hu.due.rewear.service;

import hu.due.rewear.util.BusinessClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NightShiftDayTest {

    @AfterEach
    void restoreClock() {
        BusinessClock.resetForTesting();
    }

    private static void at(String localDateTime) {
        BusinessClock.useForTesting(Clock.fixed(
                LocalDateTime.parse(localDateTime).atZone(BusinessClock.ZONE).toInstant(), BusinessClock.ZONE));
    }

    @Test
    void nightWorkCountsForTheDayTheShiftStarted() {
        for (String moment : new String[]{"2030-03-12T22:00", "2030-03-12T23:59", "2030-03-13T00:00",
                "2030-03-13T05:59"}) {
            at(moment);
            assertEquals(LocalDate.of(2030, 3, 12), BusinessClock.workDay(), moment);
            assertEquals(ShiftHandoverService.currentSlot(BusinessClock.now()).workDay(), BusinessClock.workDay(),
                    "the handover names the same day");
        }
        assertEquals(LocalDate.of(2030, 3, 12),
                BusinessClock.workDayOf(LocalDateTime.parse("2030-03-13T01:30")), "a stoppage at half past one");
        at("2030-03-13T06:00");
        assertEquals(LocalDate.of(2030, 3, 13), BusinessClock.workDay());
    }
}
