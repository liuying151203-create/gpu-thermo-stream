package com.thermostream.pipeline;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TelemetryOrderingPolicyTest {
    private static final long NOW_MS = 1_767_000_000_000L;
    private static final long MAX_SKEW_MS = 30_000L;

    private final Clock fixedClock = Clock.fixed(Instant.ofEpochMilli(NOW_MS), ZoneOffset.UTC);
    private final TelemetryOrderingPolicy policy = new TelemetryOrderingPolicy(fixedClock, MAX_SKEW_MS);

    @Test
    void invalidTimestampTakesHighestPrecedenceEvenIfDuplicate() {
        var state = TelemetryOrderingPolicy.DeviceOrderState.empty();

        var nonPositive = policy.evaluate(state, true, "boot-1", 1, 0L);
        assertEquals(TelemetryOrderingPolicy.Decision.INVALID_TIMESTAMP, nonPositive.decision());
        assertEquals(state, nonPositive.nextState());

        var futureSkew = policy.evaluate(state, true, "boot-1", 1, NOW_MS + MAX_SKEW_MS + 1L);
        assertEquals(TelemetryOrderingPolicy.Decision.INVALID_TIMESTAMP, futureSkew.decision());
        assertEquals(state, futureSkew.nextState());
    }

    @Test
    void duplicateMessageIdDropsWithoutMutatingState() {
        var state = new TelemetryOrderingPolicy.DeviceOrderState("boot-1", 10L, NOW_MS - 1000L, Set.of());

        var res = policy.evaluate(state, true, "boot-2", 99L, NOW_MS);
        assertEquals(TelemetryOrderingPolicy.Decision.DUPLICATE_DROP, res.decision());
        assertEquals(state, res.nextState());
    }

    @Test
    void acceptsInitialAndStrictlyIncreasingSameBootSequence() {
        var empty = TelemetryOrderingPolicy.DeviceOrderState.empty();
        var first = policy.evaluate(empty, false, "boot-1", 1L, NOW_MS - 2000L);
        assertEquals(TelemetryOrderingPolicy.Decision.ACCEPT_CURRENT, first.decision());
        assertEquals("boot-1", first.nextState().activeBootId());
        assertEquals(1L, first.nextState().lastSequence());

        var second = policy.evaluate(first.nextState(), false, "boot-1", 2L, NOW_MS - 1000L);
        assertEquals(TelemetryOrderingPolicy.Decision.ACCEPT_CURRENT, second.decision());
        assertEquals(2L, second.nextState().lastSequence());
        assertEquals(NOW_MS - 1000L, second.nextState().lastSampledAt());
    }

    @Test
    void sameBootSequenceConflictAndOutOfOrderAreHistoryOnly() {
        var state = new TelemetryOrderingPolicy.DeviceOrderState("boot-1", 50L, NOW_MS - 5000L, Set.of());

        var conflict = policy.evaluate(state, false, "boot-1", 50L, NOW_MS - 4000L);
        assertEquals(TelemetryOrderingPolicy.Decision.SEQUENCE_CONFLICT, conflict.decision());
        assertEquals(state, conflict.nextState());

        var lowerSeq = policy.evaluate(state, false, "boot-1", 49L, NOW_MS - 1000L);
        assertEquals(TelemetryOrderingPolicy.Decision.LATE_HISTORY_ONLY, lowerSeq.decision());
        assertEquals(state, lowerSeq.nextState());

        var olderSampledAt = policy.evaluate(state, false, "boot-1", 51L, NOW_MS - 6000L);
        assertEquals(TelemetryOrderingPolicy.Decision.LATE_HISTORY_ONLY, olderSampledAt.decision());
        assertEquals(state, olderSampledAt.nextState());
    }

    @Test
    void newBootRetiresOldBootAndLateOldBootNeverReactivates() {
        var bootA = new TelemetryOrderingPolicy.DeviceOrderState("boot-A", 100L, NOW_MS - 10_000L, Set.of());

        // Different bootId with older timestamp must NOT regress active boot
        var lateOtherBoot = policy.evaluate(bootA, false, "boot-Z", 1L, NOW_MS - 20_000L);
        assertEquals(TelemetryOrderingPolicy.Decision.LATE_HISTORY_ONLY, lateOtherBoot.decision());
        assertEquals("boot-A", lateOtherBoot.nextState().activeBootId());

        // Valid new boot B retires boot A
        var bootB = policy.evaluate(bootA, false, "boot-B", 1L, NOW_MS - 5_000L);
        assertEquals(TelemetryOrderingPolicy.Decision.NEW_BOOT, bootB.decision());
        assertEquals("boot-B", bootB.nextState().activeBootId());
        assertEquals(1L, bootB.nextState().lastSequence());
        assertTrue(bootB.nextState().retiredBootIds().contains("boot-A"));

        // Late packet from retired boot-A even with newer timestamp must NEVER reactivate boot-A
        var lateRetiredA = policy.evaluate(bootB.nextState(), false, "boot-A", 999L, NOW_MS);
        assertEquals(TelemetryOrderingPolicy.Decision.LATE_HISTORY_ONLY, lateRetiredA.decision());
        assertEquals("boot-B", lateRetiredA.nextState().activeBootId());
    }

    @Test
    void retiredBootIdsAreBoundedToThirtyTwoLruEntries() {
        var state = new TelemetryOrderingPolicy.DeviceOrderState("boot-0", 1L, NOW_MS - 100_000L, new LinkedHashSet<>());
        for (int i = 1; i <= 40; i++) {
            var eval = policy.evaluate(state, false, "boot-" + i, 1L, NOW_MS - 100_000L + i * 100L);
            assertEquals(TelemetryOrderingPolicy.Decision.NEW_BOOT, eval.decision());
            state = eval.nextState();
        }
        assertEquals("boot-40", state.activeBootId());
        assertTrue(state.retiredBootIds().size() <= 32);
        assertTrue(state.retiredBootIds().contains("boot-39"));
        assertFalse(state.retiredBootIds().contains("boot-0"));
    }
}
