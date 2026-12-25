package dev.example.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;

import org.junit.jupiter.api.Test;

class SyncStatusTest {

    @Test
    void reportsNeverSyncedAndNoBackendBeforeConnecting() {
        assertEquals(
                "backend=none, last-success=never, interval=5s, "
                + "database=ok",
                SyncStatus.format(null, 0L, 1_000L, 5, null)
        );
    }

    @Test
    void reportsAgeOfLastSuccessfulCycle() {
        assertEquals(
                "backend=h2, last-success=12s ago, interval=5s, database=ok",
                SyncStatus.format("h2", 1_000L, 13_500L, 5, null)
        );
    }

    @Test
    void clampsAgeWhenClockMovedBackwards() {
        assertEquals(
                "backend=h2, last-success=0s ago, interval=5s, database=ok",
                SyncStatus.format("h2", 10_000L, 9_000L, 5, null)
        );
    }

    @Test
    void reportsLastErrorInsteadOfOk() {
        assertEquals(
                "backend=mongodb, last-success=never, interval=10s, "
                + "database/error=timeout",
                SyncStatus.format("mongodb", 0L, 1_000L, 10, "timeout")
        );
    }

    @Test
    void describeUsesMessageWhenPresent() {
        assertEquals(
                "connection refused",
                SyncStatus.describe(new IOException("connection refused"))
        );
    }

    @Test
    void describeFallsBackToExceptionTypeWithoutMessage() {
        assertEquals("NullPointerException",
                SyncStatus.describe(new NullPointerException()));
        assertEquals("IOException",
                SyncStatus.describe(new IOException("  ")));
    }
}
