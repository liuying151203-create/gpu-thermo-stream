package com.thermostream.pipeline;

import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class PipelineMetricsService {
    public final AtomicLong ingestAccepted = new AtomicLong();
    public final AtomicLong ingestAuthFailed = new AtomicLong();
    public final AtomicLong ingestInvalid = new AtomicLong();
    public final AtomicLong kafkaConsumed = new AtomicLong();
    public final AtomicLong kafkaDlqSent = new AtomicLong();
    public final AtomicLong dedupDropped = new AtomicLong();
    public final AtomicLong outOfOrderCount = new AtomicLong();
    public final AtomicLong sequenceConflictCount = new AtomicLong();
    public final AtomicLong dbRowsWritten = new AtomicLong();
    public final AtomicLong dbBatchWrites = new AtomicLong();
    public final AtomicLong dbWriteFailures = new AtomicLong();
    public final AtomicLong lastBatchSize = new AtomicLong();
    public final AtomicLong lastBatchDurationMs = new AtomicLong();
    public final AtomicLong lastSlopeComputeMicros = new AtomicLong();
    public final AtomicLong alarmsCreated = new AtomicLong();
    public final AtomicLong alarmsMerged = new AtomicLong();
    public final AtomicLong alarmsRecovered = new AtomicLong();
    public final AtomicLong lastIngestEpochMs = new AtomicLong();
    public final AtomicLong lastProcessedEpochMs = new AtomicLong();
    public final AtomicInteger activeWindowCount = new AtomicInteger();

    // Rolling rate tracker
    private volatile long lastSnapshotMs = System.currentTimeMillis();
    private volatile long lastIngestSnap = 0;
    private volatile long lastConsumedSnap = 0;
    private volatile double ingestRatePerSec = 0;
    private volatile double consumeRatePerSec = 0;

    public synchronized void refreshRates() {
        long now = System.currentTimeMillis();
        long elapsedMs = now - lastSnapshotMs;
        if (elapsedMs < 1000) return;
        double sec = elapsedMs / 1000.0;
        long ing = ingestAccepted.get();
        long con = kafkaConsumed.get();
        ingestRatePerSec = Math.round(((ing - lastIngestSnap) / sec) * 10.0) / 10.0;
        consumeRatePerSec = Math.round(((con - lastConsumedSnap) / sec) * 10.0) / 10.0;
        lastIngestSnap = ing;
        lastConsumedSnap = con;
        lastSnapshotMs = now;
    }

    public double getIngestRatePerSec() {
        refreshRates();
        return ingestRatePerSec;
    }

    public double getConsumeRatePerSec() {
        refreshRates();
        return consumeRatePerSec;
    }
}
