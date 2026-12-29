package com.thermostream.pipeline;

import java.util.NavigableMap;
import java.util.Objects;
import java.util.TreeMap;

public class ThermalSlopeCalculator {
    public record WindowConfig(int windowSec, int minSamples, double minSpanSec, long bucketMs) {
        public static WindowConfig defaults() {
            return new WindowConfig(30, 5, 15.0, 100L);
        }

        public static double defaultMinSpanSec(int windowSec) {
            return Math.min(windowSec, Math.max(10.0, windowSec * 0.5));
        }
    }

    public record HysteresisConfig(double triggerThreshold, double clearThreshold,
                                   int triggerConsecutive, int clearConsecutive) {}
    public enum Action { TRIGGER_OR_UPDATE, AUTO_CLEAR, HOLD }
    public record EvaluationResult(Action action, int triggerStreak, int clearStreak) {}

    private record Bucket(double sumTemp, long count) {
        Bucket combine(Bucket other) {
            return new Bucket(sumTemp + other.sumTemp, count + other.count);
        }
    }

    public static final class WindowState {
        private final NavigableMap<Long, Bucket> buckets = new TreeMap<>();
        private String activeBootId;
        private long latestSampledAtMs = -1L;
        private long totalSamplesInWindow;
        private int highTempTriggerStreak;
        private int highTempClearStreak;
        private int slopeTriggerStreak;
        private int slopeClearStreak;

        public WindowState() {}

        public WindowState copy() {
            WindowState copy = new WindowState();
            copy.buckets.putAll(buckets); // Bucket values are immutable.
            copy.activeBootId = activeBootId;
            copy.latestSampledAtMs = latestSampledAtMs;
            copy.totalSamplesInWindow = totalSamplesInWindow;
            copy.setHighTempStreaks(highTempTriggerStreak, highTempClearStreak);
            copy.setSlopeStreaks(slopeTriggerStreak, slopeClearStreak);
            return copy;
        }

        private void reset(String bootId) {
            buckets.clear();
            totalSamplesInWindow = 0;
            latestSampledAtMs = -1L;
            activeBootId = bootId;
            setHighTempStreaks(0, 0);
            setSlopeStreaks(0, 0);
        }

        public String activeBootId() { return activeBootId; }
        public int highTempTriggerStreak() { return highTempTriggerStreak; }
        public int highTempClearStreak() { return highTempClearStreak; }
        public int slopeTriggerStreak() { return slopeTriggerStreak; }
        public int slopeClearStreak() { return slopeClearStreak; }

        public void setHighTempStreaks(int triggerStreak, int clearStreak) {
            highTempTriggerStreak = triggerStreak;
            highTempClearStreak = clearStreak;
        }

        public void setSlopeStreaks(int triggerStreak, int clearStreak) {
            slopeTriggerStreak = triggerStreak;
            slopeClearStreak = clearStreak;
        }
    }

    public Double addSampleAndComputeSlope(WindowState state, String bootId, long sampledAtMs,
                                           double tempC, WindowConfig cfg) {
        long windowMs = cfg.windowSec() * 1000L;
        if (!Objects.equals(bootId, state.activeBootId)
                || (state.latestSampledAtMs >= 0 && sampledAtMs - state.latestSampledAtMs > 2L * windowMs)) {
            state.reset(bootId);
        }
        state.latestSampledAtMs = Math.max(state.latestSampledAtMs, sampledAtMs);
        // Keep the whole boundary bucket even when the latest sample falls between bucket starts.
        long cutoff = Math.floorDiv(state.latestSampledAtMs - windowMs, cfg.bucketMs()) * cfg.bucketMs();
        long bucketTs = (sampledAtMs / cfg.bucketMs()) * cfg.bucketMs();
        if (bucketTs >= cutoff) {
            state.buckets.merge(bucketTs, new Bucket(tempC, 1), Bucket::combine);
            state.totalSamplesInWindow++;
        }
        while (!state.buckets.isEmpty() && state.buckets.firstKey() < cutoff) {
            state.totalSamplesInWindow -= state.buckets.pollFirstEntry().getValue().count();
        }

        if (state.totalSamplesInWindow < cfg.minSamples() || state.buckets.size() < 2) return null;
        double minSpan = Math.min(cfg.windowSec(), cfg.minSpanSec() > 0
                ? cfg.minSpanSec() : WindowConfig.defaultMinSpanSec(cfg.windowSec()));
        long first = state.buckets.firstKey();
        if ((state.buckets.lastKey() - first) / 1000.0 < minSpan) return null;

        // Online centered sums over bucket means. Every occupied time bucket has equal weight.
        double meanX = 0, meanY = 0, sxx = 0, sxy = 0;
        int n = 0;
        for (var entry : state.buckets.entrySet()) {
            Bucket bucket = entry.getValue();
            double x = (entry.getKey() - first) / 1000.0;
            double y = bucket.sumTemp() / bucket.count();
            double dx = x - meanX;
            n++;
            meanX += dx / n;
            meanY += (y - meanY) / n;
            sxx += dx * (x - meanX);
            sxy += dx * (y - meanY);
        }
        return sxx < 1e-6 ? null : sxy / sxx;
    }

    public EvaluationResult evaluateHysteresis(Double value, HysteresisConfig cfg,
                                                int currentTriggerStreak, int currentClearStreak) {
        if (value == null || !Double.isFinite(value)) return new EvaluationResult(Action.HOLD, 0, 0);
        if (value >= cfg.triggerThreshold()) {
            int streak = currentTriggerStreak + 1;
            return new EvaluationResult(streak >= cfg.triggerConsecutive() ? Action.TRIGGER_OR_UPDATE : Action.HOLD,
                    streak, 0);
        }
        if (value <= cfg.clearThreshold()) {
            int streak = currentClearStreak + 1;
            return new EvaluationResult(streak >= cfg.clearConsecutive() ? Action.AUTO_CLEAR : Action.HOLD, 0, streak);
        }
        return new EvaluationResult(Action.HOLD, 0, 0);
    }
}
