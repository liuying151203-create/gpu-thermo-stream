package com.thermostream.pipeline;

import java.time.Clock;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

public class TelemetryOrderingPolicy {
    public enum Decision {
        ACCEPT_CURRENT, NEW_BOOT, DUPLICATE_DROP, LATE_HISTORY_ONLY, SEQUENCE_CONFLICT, INVALID_TIMESTAMP
    }

    public record DeviceOrderState(String activeBootId, long lastSequence, long lastSampledAt,
                                   Set<String> retiredBootIds) {
        public DeviceOrderState {
            retiredBootIds = Collections.unmodifiableSet(new LinkedHashSet<>(retiredBootIds));
        }

        public static DeviceOrderState empty() {
            return new DeviceOrderState(null, -1L, -1L, Set.of());
        }
    }

    public record Evaluation(Decision decision, DeviceOrderState nextState) {}

    private final Clock clock;
    private final long maxClockSkewMs;
    private final int historySize;

    public TelemetryOrderingPolicy(Clock clock, long maxClockSkewMs) {
        this(clock, maxClockSkewMs, 32);
    }

    public TelemetryOrderingPolicy(Clock clock, long maxClockSkewMs, int historySize) {
        this.clock = clock;
        this.maxClockSkewMs = maxClockSkewMs;
        this.historySize = Math.max(1, Math.min(32, historySize));
    }

    public Evaluation evaluate(DeviceOrderState current, boolean messageIdSeen, String bootId,
                               long sequence, long sampledAt) {
        if (sampledAt <= 0 || sampledAt > clock.millis() + maxClockSkewMs) {
            return new Evaluation(Decision.INVALID_TIMESTAMP, current);
        }
        if (messageIdSeen) return new Evaluation(Decision.DUPLICATE_DROP, current);
        if (current.retiredBootIds().contains(bootId)) return new Evaluation(Decision.LATE_HISTORY_ONLY, current);

        if (current.activeBootId() != null && !current.activeBootId().equals(bootId)) {
            if (current.lastSampledAt() > 0 && sampledAt < current.lastSampledAt()) {
                return new Evaluation(Decision.LATE_HISTORY_ONLY, current);
            }
            var retired = new LinkedHashSet<>(current.retiredBootIds());
            retired.add(current.activeBootId());
            while (retired.size() > historySize) retired.remove(retired.iterator().next());
            return new Evaluation(Decision.NEW_BOOT, new DeviceOrderState(bootId, sequence, sampledAt, retired));
        }

        if (current.lastSequence() >= 0 && sequence == current.lastSequence()) {
            return new Evaluation(Decision.SEQUENCE_CONFLICT, current);
        }
        if (sequence < current.lastSequence() || sampledAt < current.lastSampledAt()) {
            return new Evaluation(Decision.LATE_HISTORY_ONLY, current);
        }
        return new Evaluation(Decision.ACCEPT_CURRENT,
                new DeviceOrderState(bootId, sequence, sampledAt, current.retiredBootIds()));
    }
}
