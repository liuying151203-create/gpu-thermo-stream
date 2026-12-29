package com.thermostream.pipeline;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class ThermalSlopeCalculatorTest {
    private final ThermalSlopeCalculator calculator = new ThermalSlopeCalculator();

    @Test
    void returnsNullDuringWarmupUntilMinSamplesAndMinSpanAreMet() {
        var state = new ThermalSlopeCalculator.WindowState();
        var cfg = ThermalSlopeCalculator.WindowConfig.defaults(); // 30s, minSamples=5, minSpan=15s, bucket=100ms
        long base = 1_767_000_000_000L;

        for (int i = 0; i < 14; i++) {
            Double slope = calculator.addSampleAndComputeSlope(state, "boot-1", base + i * 1000L, 60.0 + i * 0.8, cfg);
            assertNull(slope, "Slope should stay null before minSpanSec=15s at i=" + i);
        }

        // At t=+15s (16th sample, span=15.0s >= 15.0s), OLS slope should be emitted
        Double slope = calculator.addSampleAndComputeSlope(state, "boot-1", base + 15_000L, 60.0 + 15 * 0.8, cfg);
        assertNotNull(slope);
        assertEquals(0.8, slope, 0.02);
    }

    @Test
    void computesAccurateOlsSlopeAt50HzOver750SamplesWithout600SampleTruncation() {
        var state = new ThermalSlopeCalculator.WindowState();
        var cfg = ThermalSlopeCalculator.WindowConfig.defaults(); // 30s window, 15s minSpan
        long base = 1_767_000_000_000L;

        Double lastSlope = null;
        // 20 seconds at 50 Hz = 1,001 samples (> 750 and well past 600-sample cap)
        for (int i = 0; i <= 1000; i++) {
            long ts = base + i * 20L;
            double temp = 55.0 + 0.75 * (i * 0.02);
            lastSlope = calculator.addSampleAndComputeSlope(state, "boot-50hz", ts, temp, cfg);
        }

        assertNotNull(lastSlope);
        assertEquals(0.75, lastSlope, 0.02);
    }

    @Test
    void steadyStateJitterOver25SecondsDoesNotProduceFalseHighSlope() {
        var state = new ThermalSlopeCalculator.WindowState();
        var cfg = ThermalSlopeCalculator.WindowConfig.defaults();
        long base = 1_767_000_000_000L;
        Random rng = new Random(42L);

        Double maxObservedSlope = null;
        for (int i = 0; i < 250; i++) { // 25s at 10Hz
            long ts = base + i * 100L;
            double jitterTemp = 63.0 + (rng.nextDouble() * 3.0 - 1.5); // 61.5 - 64.5°C
            Double slope = calculator.addSampleAndComputeSlope(state, "boot-steady", ts, jitterTemp, cfg);
            if (slope != null) {
                maxObservedSlope = maxObservedSlope == null ? Math.abs(slope) : Math.max(maxObservedSlope, Math.abs(slope));
            }
        }

        assertNotNull(maxObservedSlope, "25s > 15s warmup should emit non-null slopes");
        assertTrue(maxObservedSlope < 0.25, "Expected steady-state OLS slope well below 0.4°C/s, got " + maxObservedSlope);
    }

    @Test
    void windowSec10ClampsMinSpanSecAndProducesValidSlope() {
        var state = new ThermalSlopeCalculator.WindowState();
        // minSpanSec=20 exceeds windowSec=10 -> effectiveMinSpanSec clamped to 10.0s
        var cfg = new ThermalSlopeCalculator.WindowConfig(10, 5, 20.0, 100L);
        assertEquals(10.0, ThermalSlopeCalculator.WindowConfig.defaultMinSpanSec(10), 1e-6);

        long base = 1_767_000_000_000L;
        Double lastSlope = null;
        for (int i = 0; i <= 100; i++) { // 10.0s at 10Hz
            lastSlope = calculator.addSampleAndComputeSlope(state, "boot-10s", base + i * 100L, 60.0 + i * 0.05, cfg);
        }

        assertNotNull(lastSlope);
        assertEquals(0.5, lastSlope, 0.02);
    }

    @Test
    void samplingGapOverTwiceWindowOrBootChangeResetsBucketsAndAllFourStreaks() {
        var state = new ThermalSlopeCalculator.WindowState();
        var cfg = ThermalSlopeCalculator.WindowConfig.defaults(); // windowSec=30 -> gap > 60s resets
        long base = 1_767_000_000_000L;

        for (int i = 0; i <= 16; i++) {
            calculator.addSampleAndComputeSlope(state, "boot-1", base + i * 1000L, 60.0 + i * 0.6, cfg);
        }
        state.setHighTempStreaks(2, 1);
        state.setSlopeStreaks(3, 1);

        // Copy should isolate original state
        var copied = state.copy();

        // Gap > 2 * 30s = 60s resets buckets & streaks on state
        Double afterGap = calculator.addSampleAndComputeSlope(state, "boot-1", base + 16_000L + 61_000L, 65.0, cfg);
        assertNull(afterGap);
        assertEquals(0, state.highTempTriggerStreak());
        assertEquals(0, state.highTempClearStreak());
        assertEquals(0, state.slopeTriggerStreak());
        assertEquals(0, state.slopeClearStreak());

        // Original copy untouched until boot change
        assertEquals(2, copied.highTempTriggerStreak());
        assertEquals(3, copied.slopeTriggerStreak());

        // Boot change resets buckets & streaks on copied state
        Double afterBootChange = calculator.addSampleAndComputeSlope(copied, "boot-2", base + 17_000L, 66.0, cfg);
        assertNull(afterBootChange);
        assertEquals("boot-2", copied.activeBootId());
        assertEquals(0, copied.highTempTriggerStreak());
        assertEquals(0, copied.highTempClearStreak());
        assertEquals(0, copied.slopeTriggerStreak());
        assertEquals(0, copied.slopeClearStreak());
    }

    @Test
    void hysteresisEnforcesNullHoldTriggerClearAndDeadbandReset() {
        var cfg = new ThermalSlopeCalculator.HysteresisConfig(0.40, 0.20, 3, 2);

        // null / NaN -> HOLD (0, 0)
        var nullRes = calculator.evaluateHysteresis(null, cfg, 2, 1);
        assertEquals(ThermalSlopeCalculator.Action.HOLD, nullRes.action());
        assertEquals(0, nullRes.triggerStreak());
        assertEquals(0, nullRes.clearStreak());

        var nanRes = calculator.evaluateHysteresis(Double.NaN, cfg, 2, 0);
        assertEquals(ThermalSlopeCalculator.Action.HOLD, nanRes.action());
        assertEquals(0, nanRes.triggerStreak());

        // Consecutive trigger: 1 -> HOLD, 2 -> HOLD, 3 -> TRIGGER_OR_UPDATE
        var t1 = calculator.evaluateHysteresis(0.45, cfg, 0, 1);
        assertEquals(ThermalSlopeCalculator.Action.HOLD, t1.action());
        assertEquals(1, t1.triggerStreak());
        assertEquals(0, t1.clearStreak());

        var t2 = calculator.evaluateHysteresis(0.40, cfg, t1.triggerStreak(), t1.clearStreak());
        assertEquals(ThermalSlopeCalculator.Action.HOLD, t2.action());
        assertEquals(2, t2.triggerStreak());

        var t3 = calculator.evaluateHysteresis(0.50, cfg, t2.triggerStreak(), t2.clearStreak());
        assertEquals(ThermalSlopeCalculator.Action.TRIGGER_OR_UPDATE, t3.action());
        assertEquals(3, t3.triggerStreak());

        // Deadband resets both streaks to 0
        var db = calculator.evaluateHysteresis(0.30, cfg, t3.triggerStreak(), 1);
        assertEquals(ThermalSlopeCalculator.Action.HOLD, db.action());
        assertEquals(0, db.triggerStreak());
        assertEquals(0, db.clearStreak());

        // Consecutive clear: 1 -> HOLD, 2 -> AUTO_CLEAR
        var c1 = calculator.evaluateHysteresis(0.20, cfg, 2, 0);
        assertEquals(ThermalSlopeCalculator.Action.HOLD, c1.action());
        assertEquals(0, c1.triggerStreak());
        assertEquals(1, c1.clearStreak());

        var c2 = calculator.evaluateHysteresis(0.10, cfg, c1.triggerStreak(), c1.clearStreak());
        assertEquals(ThermalSlopeCalculator.Action.AUTO_CLEAR, c2.action());
        assertEquals(2, c2.clearStreak());
    }

    @Test
    void p103ShortWindowsWithAlignedAndUnalignedTimestampsEmitUnbrokenSlopesAndTriggerConsecutive() {
        double[][] scenarios = {
                // windowSec, minSpanSec, rateHz, offsetMs
                {10, 10.0, 10, 0},
                {10, 10.0, 10, 1},
                {10, 10.0, 10, 50},
                {10, 10.0, 50, 1},
                {5, 0.0, 10, 0},
                {5, 0.0, 10, 1},
                {5, 0.0, 10, 50},
                {5, 0.0, 50, 1},
        };

        long baseEpoch = 1_767_000_000_000L;
        var hyst = new ThermalSlopeCalculator.HysteresisConfig(0.40, 0.20, 3, 3);

        for (double[] s : scenarios) {
            int windowSec = (int) s[0];
            double minSpanSec = s[1];
            int rateHz = (int) s[2];
            long offsetMs = (long) s[3];
            long stepMs = 1000L / rateHz;

            var cfg = new ThermalSlopeCalculator.WindowConfig(windowSec, 5, minSpanSec, 100L);
            var state = new ThermalSlopeCalculator.WindowState();

            int totalTicks = (windowSec + 5) * rateHz;
            boolean sawNonNull = false;
            boolean triggered = false;
            int streak = 0;
            int clearStreak = 0;

            for (int i = 0; i <= totalTicks; i++) {
                long ts = baseEpoch + offsetMs + i * stepMs;
                double temp = 60.0 + 0.8 * (i * (stepMs / 1000.0));
                Double slope = calculator.addSampleAndComputeSlope(state, "boot-p103", ts, temp, cfg);

                double elapsedSec = (i * stepMs) / 1000.0;
                if (elapsedSec > windowSec + 0.2) {
                    assertNotNull(slope, String.format(
                            "Expected unbroken slope post-warmup for window=%d, minSpan=%.1f, hz=%d, offset=%dms at i=%d",
                            windowSec, minSpanSec, rateHz, offsetMs, i));
                    assertEquals(0.8, slope, 0.08);
                    sawNonNull = true;

                    var res = calculator.evaluateHysteresis(slope, hyst, streak, clearStreak);
                    streak = res.triggerStreak();
                    clearStreak = res.clearStreak();
                    if (res.action() == ThermalSlopeCalculator.Action.TRIGGER_OR_UPDATE) {
                        triggered = true;
                    }
                }
            }
            assertTrue(sawNonNull, "Expected post-warmup slope emission");
            assertTrue(triggered, String.format(
                    "Expected triggerConsecutive=3 to fire for window=%d, minSpan=%.1f, hz=%d, offset=%dms",
                    windowSec, minSpanSec, rateHz, offsetMs));
        }
    }
}
