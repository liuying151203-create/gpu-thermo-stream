package com.thermostream.pipeline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.alarm.AlarmService;
import com.thermostream.config.AppProperties;
import com.thermostream.pipeline.TelemetryOrderingPolicy.Decision;
import com.thermostream.pipeline.TelemetryOrderingPolicy.DeviceOrderState;
import com.thermostream.pipeline.ThermalSlopeCalculator.*;
import com.thermostream.rule.AlarmRuleService;
import com.thermostream.rule.AlarmRuleService.ResolvedRule;
import com.thermostream.telemetry.TelemetryIngestController.GpuReading;
import com.thermostream.telemetry.TelemetryIngestController.IngestRequest;
import com.thermostream.ws.StreamWebSocketHandler;
import jakarta.validation.Validator;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
public class TelemetryStreamProcessor {
    private static final Logger log = LoggerFactory.getLogger(TelemetryStreamProcessor.class);
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Validator validator;
    private final AlarmRuleService ruleService;
    private final AlarmService alarmService;
    private final PipelineMetricsService metrics;
    private final StreamWebSocketHandler ws;
    private final KafkaTemplate<String, String> kafka;
    private final AppProperties props;
    private final TransactionTemplate transactions;
    private final TelemetryOrderingPolicy ordering;
    private final ThermalSlopeCalculator calculator = new ThermalSlopeCalculator();

    public TelemetryStreamProcessor(JdbcTemplate jdbc, ObjectMapper mapper, Validator validator,
                                    AlarmRuleService ruleService, AlarmService alarmService,
                                    PipelineMetricsService metrics, StreamWebSocketHandler ws,
                                    KafkaTemplate<String, String> kafka, AppProperties props,
                                    PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.validator = validator;
        this.ruleService = ruleService;
        this.alarmService = alarmService;
        this.metrics = metrics;
        this.ws = ws;
        this.kafka = kafka;
        this.props = props;
        this.transactions = new TransactionTemplate(transactionManager);
        this.ordering = new TelemetryOrderingPolicy(Clock.systemUTC(), props.getIngest().getMaxClockSkewMs(),
                props.getIngest().getRetiredBootHistorySize());
    }

    private record Device(UUID id, String name, UUID rackId, String rackCode, String monitoringStatus,
                          boolean suppressCritical, int gpuCount, String bootId, long sequence, long sampledAt,
                          String connectivityStatus, String healthStatus) {
        boolean suppress(ResolvedRule rule) {
            return "MAINTENANCE".equals(monitoringStatus) && (suppressCritical || !"CRITICAL".equals(rule.severity()));
        }
    }

    private record DeviceMsgKey(UUID deviceId, UUID messageId) {}
    private record Envelope(UUID deviceId, long receivedAt, IngestRequest request) {
        DeviceMsgKey key() { return new DeviceMsgKey(deviceId, request.messageId()); }
    }
    private record Candidate(ConsumerRecord<String, String> record, Envelope envelope) {}
    private record ClaimedMessage(Envelope envelope, boolean current) {}
    private record GpuKey(String uuid, int index) {
        GpuKey(GpuReading g) { this(g.gpuUuid(), g.gpuIndex()); }
    }
    private record Row(UUID gpuId, Envelope envelope, GpuReading reading, Double slope) {}
    private record Rejected(ConsumerRecord<String, String> record, String reason) {}
    private record Snapshot(long lockOrder, long publishedNanos, DeviceOrderState order, UUID rackId, String monitoringStatus,
                            Map<GpuKey, UUID> gpuIdCache, Map<UUID, WindowState> windows) {}

    // Published snapshots are immutable to consumers. A batch copies only the GPU windows it touches.
    // Refresh recency only on committed publication, keeping idle entries at the head.
    private final LinkedHashMap<UUID, Snapshot> snapshots = new LinkedHashMap<>();
    private long cacheEpoch = -1;
    private long generation;
    private long lockOrder;

    public synchronized void invalidateRulesAndWindows() {
        generation++;
        snapshots.clear();
        metrics.activeWindowCount.set(0);
    }

    private synchronized long beginBatch(long ruleEpoch) {
        if (cacheEpoch < ruleEpoch) {
            invalidateRulesAndWindows();
            cacheEpoch = ruleEpoch;
        }
        return generation;
    }

    private synchronized Snapshot cached(UUID id, Batch batch) {
        // Assign once after the batch has acquired its device locks. A rebalance can let
        // another consumer commit and publish before the old consumer resumes after commit.
        if (batch.lockOrder == 0) batch.lockOrder = ++lockOrder;
        if (batch.generation != generation || batch.ruleEpoch != cacheEpoch) return null;
        return snapshots.get(id);
    }

    private boolean expired(Snapshot snapshot, long now) {
        return now - snapshot.publishedNanos() >= TimeUnit.MILLISECONDS.toNanos(props.getIngest().getSnapshotIdleTtlMs());
    }

    private synchronized void publishSnapshots(Batch batch) {
        if (batch.generation != generation || batch.ruleEpoch != cacheEpoch) return;
        long now = System.nanoTime();
        for (DeviceWork work : batch.devices.values()) {
            UUID id = work.device.id();
            Snapshot old = snapshots.get(id);
            if (old != null && old.lockOrder() > batch.lockOrder) continue;
            Snapshot next = work.snapshot(batch.lockOrder, now);
            snapshots.remove(id);
            snapshots.put(id, next);
            metrics.activeWindowCount.addAndGet(next.windows().size() - (old == null ? 0 : old.windows().size()));
        }
        int limit = props.getIngest().getMaxCachedDeviceSnapshots();
        var entries = snapshots.values().iterator();
        while (entries.hasNext()) {
            Snapshot oldest = entries.next();
            if (snapshots.size() <= limit && !expired(oldest, now)) break;
            entries.remove();
            metrics.activeWindowCount.addAndGet(-oldest.windows().size());
        }
    }

    private static final class DeviceWork {
        final Device device;
        final ResolvedRule highRule;
        final ResolvedRule slopeRule;
        final WindowConfig config;
        final Map<GpuKey, UUID> gpuIdCache = new HashMap<>();
        final Map<UUID, WindowState> windows = new HashMap<>();
        final Set<UUID> copied = new HashSet<>();
        DeviceOrderState order;
        long receivedAt;
        String health;
        boolean alarmChanged;

        DeviceWork(Device device, DeviceOrderState order, Snapshot previous, ResolvedRule highRule,
                   ResolvedRule slopeRule, WindowConfig config) {
            this.device = device;
            this.order = order;
            this.highRule = highRule;
            this.slopeRule = slopeRule;
            this.config = config;
            this.health = device.healthStatus();
            this.alarmChanged = !"ONLINE".equals(device.connectivityStatus());
            if (previous != null) {
                gpuIdCache.putAll(previous.gpuIdCache());
                windows.putAll(previous.windows());
            }
        }

        Snapshot snapshot(long lockOrder, long now) {
            return new Snapshot(lockOrder, now, order, device.rackId(), device.monitoringStatus(),
                    Map.copyOf(gpuIdCache), Map.copyOf(windows));
        }
    }

    private static final class Batch {
        final long ruleEpoch;
        final long generation;
        long lockOrder;
        final List<ResolvedRule> rules;
        final Map<UUID, DeviceWork> devices = new LinkedHashMap<>();
        final Set<DeviceMsgKey> seen = new HashSet<>();
        final List<ClaimedMessage> claimedMessages = new ArrayList<>();
        final List<Row> history = new ArrayList<>();
        final Map<UUID, Row> latest = new LinkedHashMap<>();
        final List<Runnable> transitions = new ArrayList<>();
        Set<String> activeAlarms;
        final List<Rejected> rejected = new ArrayList<>();
        final List<Runnable> broadcasts = new ArrayList<>();
        long duplicates, late, conflicts, slopeMicros;

        Batch(long ruleEpoch, long generation, List<ResolvedRule> rules) {
            this.ruleEpoch = ruleEpoch;
            this.generation = generation;
            this.rules = rules;
        }
    }

    // Both transaction paths take this lock before reading rules or locking devices.
    private Batch loadBatchRules() {
        long dbEpoch = jdbc.queryForObject("SELECT epoch FROM alarm_rule_state WHERE id = 1 FOR SHARE", Long.class);
        return new Batch(dbEpoch, beginBatch(dbEpoch), ruleService.loadAllActiveRules());
    }

    @KafkaListener(topics = "${thermostream.kafka.telemetry-topic}", groupId = "${spring.kafka.consumer.group-id}")
    public void onMessage(List<ConsumerRecord<String, String>> records, Acknowledgment ack) {
        long started = System.nanoTime();
        Batch batch;
        try {
            batch = transactions.execute(tx -> {
                Batch staged = loadBatchRules();
                // The producer keys on device ID. Preserve offset order within every partition.
                List<Candidate> candidates = records.stream()
                        .sorted(Comparator.comparingInt(ConsumerRecord<String, String>::partition)
                                .thenComparingLong(ConsumerRecord::offset))
                        .map(this::decodeCandidate).toList();
                loadDevices(candidates, staged);
                loadDuplicates(candidates, staged);
                for (Candidate candidate : candidates) process(candidate, staged, tx);
                writeRows(staged);
                staged.transitions.forEach(Runnable::run);
                updateDevices(staged);
                for (Rejected rejected : staged.rejected) sendDlq(rejected);
                return staged;
            });
        } catch (RuntimeException ex) {
            metrics.dbWriteFailures.incrementAndGet();
            throw new IllegalStateException("Telemetry batch failed, offsets must be retried", ex);
        }

        publishSnapshots(batch);
        publishMetrics(batch, started);
        ack.acknowledge();
        for (Runnable broadcast : batch.broadcasts) {
            try {
                broadcast.run();
            } catch (RuntimeException ex) {
                log.warn("WebSocket delivery failed after telemetry commit", ex);
            }
        }
    }

    private void publishMetrics(Batch batch, long started) {
        metrics.dedupDropped.addAndGet(batch.duplicates);
        metrics.outOfOrderCount.addAndGet(batch.late);
        metrics.sequenceConflictCount.addAndGet(batch.conflicts);
        metrics.kafkaDlqSent.addAndGet(batch.rejected.size());
        metrics.kafkaConsumed.addAndGet(batch.history.size());
        if (!batch.history.isEmpty()) {
            metrics.dbBatchWrites.incrementAndGet();
            metrics.dbRowsWritten.addAndGet(batch.history.size());
            metrics.lastBatchSize.set(batch.history.size());
            metrics.lastBatchDurationMs.set((System.nanoTime() - started) / 1_000_000);
        }
        if (!batch.latest.isEmpty()) metrics.lastSlopeComputeMicros.set(batch.slopeMicros);
        metrics.lastProcessedEpochMs.set(System.currentTimeMillis());
    }

    private Envelope decode(String raw) throws JsonProcessingException {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Empty telemetry payload");
        JsonNode root = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
        if (root == null || !root.isObject()) throw new IllegalArgumentException("Expected telemetry object");
        UUID id = UUID.fromString(root.path("deviceId").asText());
        IngestRequest req = mapper.treeToValue(root, IngestRequest.class);
        if (!validator.validate(req).isEmpty()) throw new IllegalArgumentException("Invalid envelope");
        long now = System.currentTimeMillis();
        JsonNode receivedAt = root.get("receivedAt");
        if (receivedAt != null && (!receivedAt.isIntegralNumber() || !receivedAt.canConvertToLong())) {
            throw new IllegalArgumentException("Invalid receivedAt");
        }
        long received = receivedAt == null ? now : receivedAt.longValue();
        if (received <= 0 || received > now + props.getIngest().getMaxClockSkewMs()) {
            throw new IllegalArgumentException("Invalid receivedAt");
        }
        return new Envelope(id, received, req);
    }

    private Candidate decodeCandidate(ConsumerRecord<String, String> record) {
        try {
            return new Candidate(record, decode(record.value()));
        } catch (JsonProcessingException | IllegalArgumentException ex) {
            // Keep the slot so DLQ records are sent in the original partition order.
            return new Candidate(record, null);
        }
    }

    private void process(Candidate candidate, Batch batch, TransactionStatus tx) {
        var record = candidate.record();
        Envelope env = candidate.envelope();
        if (env == null) {
            batch.rejected.add(new Rejected(record, "INVALID_PAYLOAD"));
            return;
        }
        DeviceWork work = batch.devices.get(env.deviceId());
        if (work == null) {
            batch.rejected.add(new Rejected(record, "UNKNOWN_DEVICE"));
            return;
        }
        IngestRequest req = env.request();
        var evaluation = ordering.evaluate(work.order, batch.seen.contains(env.key()),
                req.bootId(), req.sequence(), req.sampledAt());
        if (evaluation.decision() == Decision.INVALID_TIMESTAMP) {
            batch.rejected.add(new Rejected(record, "INVALID_TIMESTAMP"));
            return;
        }
        if (evaluation.decision() == Decision.DUPLICATE_DROP) {
            batch.duplicates++;
            return;
        }
        Decision decision = evaluation.decision();
        if (decision == Decision.NEW_BOOT && previouslyAcceptedBoot(env, batch)) {
            decision = Decision.LATE_HISTORY_ONLY;
        }
        boolean current = decision == Decision.ACCEPT_CURRENT || decision == Decision.NEW_BOOT;
        if (!claimAndResolve(env, current, work, tx, record, batch)) return;
        if (!current) {
            if (decision == Decision.SEQUENCE_CONFLICT) batch.conflicts++;
            else batch.late++;
            for (GpuReading gpu : req.gpus()) {
                batch.history.add(new Row(work.gpuIdCache.get(new GpuKey(gpu)), env, gpu, null));
            }
            return;
        }

        work.order = evaluation.nextState();
        work.receivedAt = Math.max(work.receivedAt, env.receivedAt());
        List<Map<String, Object>> points = new ArrayList<>();
        for (GpuReading gpu : req.gpus()) {
            UUID gpuId = work.gpuIdCache.get(new GpuKey(gpu));
            WindowState window = writableWindow(work, gpuId);
            long start = System.nanoTime();
            Double slope = calculator.addSampleAndComputeSlope(window, req.bootId(), req.sampledAt(),
                    gpu.temperatureC(), work.config);
            batch.slopeMicros = (System.nanoTime() - start) / 1000;
            Row row = new Row(gpuId, env, gpu, slope);
            batch.history.add(row);
            // Current timestamps never regress. Equal timestamps use the last accepted offset, even on reboot.
            batch.latest.put(gpuId, row);
            evaluateRules(work, window, row, batch);
            points.add(point(row));
        }
        batch.broadcasts.add(() -> {
            // Read the final health only after updateDevices and transaction commit.
            String deviceId = work.device.id().toString();
            ws.broadcastDeviceTelemetry(deviceId, Map.of("deviceId", deviceId, "sampledAt", req.sampledAt(),
                    "healthStatus", work.health, "gpus", points));
        });
    }

    private boolean previouslyAcceptedBoot(Envelope env, Batch batch) {
        // Claims are flushed at the end of the batch. Even one batch can exceed the retired-boot limit.
        String bootId = env.request().bootId();
        for (ClaimedMessage claim : batch.claimedMessages) {
            if (claim.current() && claim.envelope().deviceId().equals(env.deviceId())
                    && claim.envelope().request().bootId().equals(bootId)) return true;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM processed_telemetry_message
                               WHERE device_id = ? AND boot_id = ? AND accepted_current)
                """, Boolean.class, env.deviceId(), bootId));
    }

    private void loadDevices(List<Candidate> candidates, Batch batch) {
        Object[] ids = candidates.stream().map(Candidate::envelope).filter(Objects::nonNull)
                .map(Envelope::deviceId).distinct().toArray();
        if (ids.length == 0) return;
        // SqlArrayValue uses Connection.createArrayOf on the statement connection and frees the array.
        List<Device> devices = jdbc.query("""
                SELECT d.id, d.name, d.rack_id, r.code AS rack_code, d.monitoring_status, d.suppress_critical_notify,
                       d.connectivity_status, d.health_status,
                       d.gpu_count, d.last_boot_id, COALESCE(d.last_sequence, -1) AS seq, d.last_sampled_at
                FROM device d LEFT JOIN rack r ON r.id = d.rack_id
                WHERE d.id = ANY(?) AND d.archived_at IS NULL
                ORDER BY d.id FOR UPDATE OF d
                """, (rs, n) -> {
            Timestamp sampled = rs.getTimestamp("last_sampled_at");
            return new Device(rs.getObject("id", UUID.class), rs.getString("name"), rs.getObject("rack_id", UUID.class),
                    rs.getString("rack_code"), rs.getString("monitoring_status"),
                    rs.getBoolean("suppress_critical_notify"), rs.getInt("gpu_count"),
                    rs.getString("last_boot_id"), rs.getLong("seq"), sampled == null ? -1 : sampled.getTime(),
                    rs.getString("connectivity_status"), rs.getString("health_status"));
        }, new SqlArrayValue("uuid", ids));
        for (Device device : devices) {
            batch.devices.put(device.id(), prepareDevice(device, batch));
        }
    }

    private void loadDuplicates(List<Candidate> candidates, Batch batch) {
        List<DeviceMsgKey> keys = candidates.stream().map(Candidate::envelope)
                .filter(env -> env != null && batch.devices.containsKey(env.deviceId()))
                .map(Envelope::key).distinct().toList();
        if (keys.isEmpty()) return;
        // A separate statement after FOR UPDATE sees claims committed while we waited for a device lock.
        batch.seen.addAll(jdbc.query("""
                SELECT u.device_id, u.message_id
                FROM UNNEST(?::uuid[], ?::uuid[]) AS u(device_id, message_id)
                JOIN processed_telemetry_message p
                  ON p.device_id = u.device_id AND p.message_id = u.message_id
                """, (rs, n) -> new DeviceMsgKey(rs.getObject("device_id", UUID.class),
                        rs.getObject("message_id", UUID.class)),
                new SqlArrayValue("uuid", keys.stream().map(DeviceMsgKey::deviceId).toArray()),
                new SqlArrayValue("uuid", keys.stream().map(DeviceMsgKey::messageId).toArray())));
    }

    private DeviceWork prepareDevice(Device device, Batch batch) {
        UUID id = device.id();
        Snapshot previous = cached(id, batch);
        if (previous != null && (expired(previous, System.nanoTime())
                || !Objects.equals(previous.order().activeBootId(), device.bootId())
                || previous.order().lastSequence() != device.sequence()
                || previous.order().lastSampledAt() != device.sampledAt()
                || !Objects.equals(previous.rackId(), device.rackId())
                || !previous.monitoringStatus().equals(device.monitoringStatus()))) {
            previous = null;
        }
        var order = previous == null ? hydrateOrder(device) : previous.order();
        var high = ruleService.resolveRule(batch.rules, "HIGH_TEMPERATURE", id, device.rackId()).orElse(null);
        var slope = ruleService.resolveRule(batch.rules, "THERMAL_SLOPE", id, device.rackId()).orElse(null);
        WindowConfig config = slope == null ? WindowConfig.defaults() : new WindowConfig(
                slope.getInt("windowSec", 30), slope.getInt("minSamples", 5),
                slope.getDouble("minSpanSec", props.getIngest().getDefaultMinSpanSec()), 100L);
        return new DeviceWork(device, order, previous, high, slope, config);
    }

    private DeviceOrderState hydrateOrder(Device device) {
        if (device.bootId() == null) return DeviceOrderState.empty();
        List<String> retired = jdbc.queryForList("""
                SELECT boot_id FROM processed_telemetry_message
                WHERE device_id = ? AND boot_id <> ? AND accepted_current
                GROUP BY boot_id ORDER BY MAX(sampled_at) DESC, MAX(processed_at) DESC, boot_id LIMIT ?
                """, String.class, device.id(), device.bootId(),
                Math.max(1, Math.min(32, props.getIngest().getRetiredBootHistorySize())));
        Collections.reverse(retired);
        return new DeviceOrderState(device.bootId(), device.sequence(), device.sampledAt(), new LinkedHashSet<>(retired));
    }

    private WindowState writableWindow(DeviceWork work, UUID gpuId) {
        WindowState previous = work.windows.get(gpuId);
        if (!work.copied.add(gpuId)) return previous;
        WindowState state = previous == null ? new WindowState() : previous.copy();
        work.windows.put(gpuId, state);
        Device device = work.device;
        if (previous == null && device.sampledAt() > 0 && Objects.equals(device.bootId(), work.order.activeBootId())) {
            // Warm up one full window before replaying the last window's streaks.
            long bucketMs = work.config.bucketMs();
            long start = Math.floorDiv(device.sampledAt() - work.config.windowSec() * 2000L, bucketMs) * bucketMs;
            jdbc.query("""
                    SELECT t.sampled_at, t.temperature_c
                    FROM telemetry t JOIN processed_telemetry_message p
                      ON p.device_id = t.device_id AND p.message_id = t.message_id
                    WHERE t.device_id = ? AND t.gpu_id = ? AND t.boot_id = ? AND p.accepted_current
                      AND t.sampled_at BETWEEN ? AND ?
                    ORDER BY t.sampled_at ASC, t.sequence_no ASC, t.received_at ASC
                    """, (RowCallbackHandler) rs -> {
                double temp = rs.getDouble("temperature_c");
                Double slope = calculator.addSampleAndComputeSlope(state, device.bootId(), rs.getTimestamp("sampled_at").getTime(),
                        temp, work.config);
                updateStreaks(work, state, temp, slope);
            }, device.id(), gpuId, device.bootId(), new Timestamp(start), new Timestamp(device.sampledAt()));
        }
        return state;
    }

    // A warm, valid record needs no savepoint. Check the message ID before acting on GPU errors.
    private boolean claimAndResolve(Envelope env, boolean current, DeviceWork work, TransactionStatus tx,
                                    ConsumerRecord<String, String> record, Batch batch) {
        IngestRequest req = env.request();
        boolean valid = req.validReadings(work.device.gpuCount());
        List<GpuKey> missing = valid ? req.gpus().stream().map(GpuKey::new)
                .filter(key -> !work.gpuIdCache.containsKey(key)).toList() : List.of();
        Object savepoint = valid && missing.isEmpty() ? null : tx.createSavepoint();
        try {
            if (!valid) {
                tx.rollbackToSavepoint(savepoint);
                batch.rejected.add(new Rejected(record, "INVALID_GPU_READING"));
                return false;
            }
            if (!missing.isEmpty()) {
                Map<GpuKey, UUID> resolved = new HashMap<>();
                for (GpuKey key : missing) {
                    UUID id = resolveGpuId(env.deviceId(), key);
                    if (id == null) {
                        tx.rollbackToSavepoint(savepoint);
                        batch.rejected.add(new Rejected(record, "GPU_OWNERSHIP_CONFLICT"));
                        return false;
                    }
                    resolved.put(key, id);
                }
                work.gpuIdCache.values().removeIf(resolved::containsValue);
                work.gpuIdCache.putAll(resolved);
            }
            // A rejected record must leave its ID available for a corrected retry in this batch.
            batch.seen.add(env.key());
            batch.claimedMessages.add(new ClaimedMessage(env, current));
            return true;
        } catch (RuntimeException ex) {
            // Let the outer transaction roll back. Releasing a savepoint on an aborted PG
            // transaction would mask the original database exception.
            savepoint = null;
            throw ex;
        } finally {
            if (savepoint != null) tx.releaseSavepoint(savepoint);
        }
    }

    private UUID resolveGpuId(UUID deviceId, GpuKey key) {
        List<UUID> found = jdbc.queryForList("""
                SELECT id FROM gpu_card WHERE device_id = ? AND gpu_uuid = ? AND gpu_index = ?
                """, UUID.class, deviceId, key.uuid(), key.index());
        if (!found.isEmpty()) return found.get(0);
        // A real NVIDIA UUID can also start with GPU-. Only replace DeviceService's generated slot.
        String placeholder = "GPU-" + deviceId.toString().substring(0, 8) + "-" + key.index();
        try {
            List<UUID> bound = jdbc.queryForList("""
                    UPDATE gpu_card SET gpu_uuid = ?
                    WHERE device_id = ? AND gpu_index = ? AND gpu_uuid LIKE 'GPU-%' AND gpu_uuid = ?
                    RETURNING id
                    """, UUID.class, key.uuid(), deviceId, key.index(), placeholder);
            return bound.isEmpty() ? null : bound.get(0);
        } catch (DuplicateKeyException collision) {
            // The global gpu_uuid unique index arbitrates concurrent first bindings.
            return null;
        }
    }

    private record Signals(Action high, Action slope) {}

    private Signals updateStreaks(DeviceWork work, WindowState state, double temp, Double slope) {
        Action highAction = Action.HOLD;
        Action slopeAction = Action.HOLD;
        if ("DISABLED".equals(work.device.monitoringStatus())) return new Signals(highAction, slopeAction);
        if (work.highRule != null) {
            EvaluationResult result = calculator.evaluateHysteresis(temp, hysteresis(work.highRule, 85, 80),
                    state.highTempTriggerStreak(), state.highTempClearStreak());
            state.setHighTempStreaks(result.triggerStreak(), result.clearStreak());
            highAction = result.action();
        }
        if (work.slopeRule != null) {
            EvaluationResult result = calculator.evaluateHysteresis(slope, hysteresis(work.slopeRule, 0.40, 0.20),
                    state.slopeTriggerStreak(), state.slopeClearStreak());
            state.setSlopeStreaks(result.triggerStreak(), result.clearStreak());
            slopeAction = result.action();
        }
        return new Signals(highAction, slopeAction);
    }

    private HysteresisConfig hysteresis(ResolvedRule rule, double trigger, double clear) {
        return new HysteresisConfig(rule.getDouble("triggerThreshold", trigger),
                rule.getDouble("clearThreshold", clear), rule.getInt("triggerConsecutive", 3),
                rule.getInt("clearConsecutive", 3));
    }

    private void evaluateRules(DeviceWork work, WindowState state, Row row, Batch batch) {
        Signals signals = updateStreaks(work, state, row.reading().temperatureC(), row.slope());
        stageTransition(batch, work, row, work.highRule, signals.high());
        stageTransition(batch, work, row, work.slopeRule, signals.slope());
    }

    private void stageTransition(Batch batch, DeviceWork work, Row row, ResolvedRule rule, Action action) {
        if (action == Action.HOLD) return;
        // Hysteresis emits AUTO_CLEAR on every cool sample. Device locks serialize all thermal
        // triggers, so check active fingerprints once and replay changes in record order.
        if (batch.activeAlarms == null) {
            batch.activeAlarms = new HashSet<>(jdbc.queryForList("""
                    SELECT fingerprint FROM alarm WHERE device_id = ANY(?) AND cleared_at IS NULL
                    """, String.class, new SqlArrayValue("uuid", batch.devices.keySet().toArray())));
        }
        String fingerprint = work.device.id() + ":" + row.reading().gpuUuid() + ":" + rule.ruleType();
        if (action == Action.AUTO_CLEAR) {
            if (!batch.activeAlarms.remove(fingerprint)) return;
        } else {
            batch.activeAlarms.add(fingerprint);
        }
        work.alarmChanged = true;
        batch.transitions.add(() -> transition(fingerprint, work.device, row, rule, action));
    }

    private void transition(String fingerprint, Device device, Row row, ResolvedRule rule, Action action) {
        boolean high = "HIGH_TEMPERATURE".equals(rule.ruleType());
        if (action == Action.AUTO_CLEAR) {
            alarmService.autoClear(fingerprint, "AUTO_RECOVERY", high ? "温度连续回落至恢复阈值。" : "温升斜率连续回落至恢复阈值。");
            return;
        }
        String label = "GPU " + row.reading().gpuIndex();
        String title = high ? String.format("%s 温度 %.1f°C 超过告警阈值", label, row.reading().temperatureC())
                : String.format("%s 温升斜率 %.2f°C/s 超过预警阈值", label, row.slope());
        IngestRequest req = row.envelope().request();
        alarmService.triggerOrUpdate(fingerprint, device.id(), row.gpuId(), device.name(), device.rackCode(),
                label, rule, title, row.reading().temperatureC(), row.slope(), device.suppress(rule),
                req.sampledAt(), req.bootId());
    }

    private void writeRows(Batch batch) {
        if (!batch.claimedMessages.isEmpty()) {
            int[][] counts = jdbc.batchUpdate("""
                    INSERT INTO processed_telemetry_message
                        (device_id, message_id, boot_id, sequence_no, sampled_at, accepted_current)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (device_id, message_id) DO NOTHING
                    """, batch.claimedMessages, props.getIngest().getBatchFlushSize(), (ps, claim) -> {
                Envelope env = claim.envelope();
                IngestRequest req = env.request();
                ps.setObject(1, env.deviceId());
                ps.setObject(2, req.messageId());
                ps.setString(3, req.bootId());
                ps.setLong(4, req.sequence());
                ps.setTimestamp(5, new Timestamp(req.sampledAt()));
                ps.setBoolean(6, claim.current());
            });
            // The device locks exclude competing claims. Retry on an unexpected conflict
            // before writing history. Rewritten inserts can report SUCCESS_NO_INFO.
            for (int[] group : counts) {
                for (int count : group) {
                    if (count == 0) throw new IllegalStateException("Telemetry claim changed under device lock");
                }
            }
        }
        if (!batch.history.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO telemetry (device_id, gpu_id, sampled_at, received_at, temperature_c, power_w,
                                           memory_used_pct, fan_rpm, slope_c_per_sec, boot_id, sequence_no, message_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, batch.history, props.getIngest().getBatchFlushSize(), (ps, row) -> {
                bindRow(ps, row);
                ps.setObject(12, row.envelope().request().messageId());
            });
        }
        if (!batch.latest.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO telemetry_latest (device_id, gpu_id, sampled_at, received_at, temperature_c, power_w,
                                                  memory_used_pct, fan_rpm, slope_c_per_sec, boot_id, sequence_no)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (gpu_id) DO UPDATE SET
                        sampled_at = EXCLUDED.sampled_at, received_at = EXCLUDED.received_at,
                        temperature_c = EXCLUDED.temperature_c, power_w = EXCLUDED.power_w,
                        memory_used_pct = EXCLUDED.memory_used_pct, fan_rpm = EXCLUDED.fan_rpm,
                        slope_c_per_sec = EXCLUDED.slope_c_per_sec, boot_id = EXCLUDED.boot_id,
                        sequence_no = EXCLUDED.sequence_no
                    WHERE EXCLUDED.sampled_at >= telemetry_latest.sampled_at
                    """, batch.latest.values(), props.getIngest().getBatchFlushSize(), this::bindRow);
        }
    }

    private void bindRow(PreparedStatement ps, Row row) throws SQLException {
        Envelope env = row.envelope();
        GpuReading gpu = row.reading();
        ps.setObject(1, env.deviceId());
        ps.setObject(2, row.gpuId());
        ps.setTimestamp(3, new Timestamp(env.request().sampledAt()));
        ps.setTimestamp(4, new Timestamp(env.receivedAt()));
        ps.setDouble(5, gpu.temperatureC());
        ps.setDouble(6, gpu.powerW());
        ps.setObject(7, gpu.memoryUsedPct(), Types.REAL);
        ps.setObject(8, gpu.fanRpm(), Types.INTEGER);
        ps.setObject(9, row.slope(), Types.REAL);
        ps.setString(10, env.request().bootId());
        ps.setLong(11, env.request().sequence());
    }

    private void updateDevices(Batch batch) {
        List<DeviceWork> current = batch.devices.values().stream().filter(work -> work.receivedAt > 0).toList();
        if (current.isEmpty()) return;
        for (DeviceWork work : current) {
            UUID id = work.device.id();
            if (!"ONLINE".equals(work.device.connectivityStatus())) {
                alarmService.autoClear(id + ":DEVICE_OFFLINE", "AUTO_RECOVERY", "设备恢复有效上报，离线告警自动清除。");
            }
            if (work.alarmChanged) work.health = alarmService.syncDeviceHealthFromActiveAlarms(id);
        }
        jdbc.batchUpdate("""
                UPDATE device SET connectivity_status = 'ONLINE', last_boot_id = ?, last_sequence = ?,
                       last_sampled_at = ?, last_received_at = GREATEST(last_received_at, ?), updated_at = NOW()
                WHERE id = ?
                """, current, props.getIngest().getBatchFlushSize(), (ps, work) -> {
            ps.setString(1, work.order.activeBootId());
            ps.setLong(2, work.order.lastSequence());
            ps.setTimestamp(3, new Timestamp(work.order.lastSampledAt()));
            ps.setTimestamp(4, new Timestamp(work.receivedAt));
            ps.setObject(5, work.device.id());
        });
    }

    private Map<String, Object> point(Row row) {
        GpuReading gpu = row.reading();
        Map<String, Object> point = new LinkedHashMap<>();
        point.put("gpuId", row.gpuId().toString());
        point.put("gpuUuid", gpu.gpuUuid());
        point.put("gpuIndex", gpu.gpuIndex());
        point.put("sampledAt", row.envelope().request().sampledAt());
        point.put("temperatureC", gpu.temperatureC());
        point.put("powerW", gpu.powerW());
        point.put("memoryUsedPct", gpu.memoryUsedPct());
        point.put("fanRpm", gpu.fanRpm());
        point.put("slopeCPerSec", row.slope());
        return point;
    }

    private void sendDlq(Rejected rejected) {
        ConsumerRecord<String, String> source = rejected.record();
        var message = new ProducerRecord<>(props.getKafka().getDlqTopic(), source.key(), source.value());
        message.headers().add("error", rejected.reason().getBytes(StandardCharsets.UTF_8))
                .add("original-topic", source.topic().getBytes(StandardCharsets.UTF_8))
                .add("original-partition", Integer.toString(source.partition()).getBytes(StandardCharsets.UTF_8))
                .add("original-offset", Long.toString(source.offset()).getBytes(StandardCharsets.UTF_8));
        try {
            kafka.send(message).get(props.getIngest().getDlqAckTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for DLQ acknowledgement", ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new IllegalStateException("DLQ acknowledgement failed", ex);
        }
    }

    private record OfflineCandidate(UUID id, UUID rackId, String rackCode, int timeoutSec) {}

    @Scheduled(fixedDelayString = "${thermostream.ingest.offline-scan-interval-ms:5000}")
    public void scanOfflineDevices() {
        List<UUID> changed = transactions.execute(tx -> {
            List<ResolvedRule> rules = loadBatchRules().rules;
            List<UUID> expired = jdbc.queryForList("""
                    UPDATE device SET monitoring_status = 'ENABLED', maintenance_until = NULL,
                           maintenance_reason = NULL, suppress_critical_notify = FALSE, updated_at = NOW()
                    WHERE monitoring_status = 'MAINTENANCE' AND maintenance_until <= NOW()
                    RETURNING id
                    """, UUID.class);
            if (!expired.isEmpty()) {
                jdbc.update("""
                        UPDATE alarm SET suppressed = FALSE, updated_at = NOW()
                        WHERE device_id = ANY(?) AND cleared_at IS NULL AND suppressed = TRUE
                        """, new SqlArrayValue("uuid", expired.toArray()));
            }
            // The first pass must include multipliers below one. The guarded UPDATE decides the winner.
            double minimum = rules.stream().filter(r -> "DEVICE_OFFLINE".equals(r.ruleType()))
                    .mapToDouble(r -> r.getDouble("timeoutMultiplier", 1.0)).min().orElse(1.0);
            List<OfflineCandidate> candidates = jdbc.query("""
                    SELECT d.id, d.rack_id, r.code AS rack_code, d.offline_timeout_sec
                    FROM device d LEFT JOIN rack r ON r.id = d.rack_id
                    WHERE d.archived_at IS NULL AND d.monitoring_status <> 'DISABLED'
                      AND d.connectivity_status <> 'OFFLINE'
                      AND d.last_received_at < NOW() - make_interval(secs => ?)
                    ORDER BY d.id
                    """, (rs, n) -> new OfflineCandidate(rs.getObject("id", UUID.class),
                    rs.getObject("rack_id", UUID.class), rs.getString("rack_code"),
                    rs.getInt("offline_timeout_sec")), 5.0 * Math.min(1.0, minimum));
            List<UUID> offline = new ArrayList<>();
            for (OfflineCandidate c : candidates) {
                var rule = ruleService.resolveRule(rules, "DEVICE_OFFLINE", c.id(), c.rackId()).orElse(null);
                double timeout = c.timeoutSec() * (rule == null ? 1.0 : rule.getDouble("timeoutMultiplier", 1.0));
                List<Device> claimed = jdbc.query("""
                        UPDATE device SET connectivity_status = 'OFFLINE', updated_at = NOW()
                        WHERE id IN (?) AND archived_at IS NULL AND monitoring_status <> 'DISABLED'
                          AND offline_timeout_sec = ? AND rack_id IS NOT DISTINCT FROM ?
                          AND last_received_at < NOW() - make_interval(secs => ?)
                          AND connectivity_status <> 'OFFLINE'
                        RETURNING id, name AS hostname, rack_id, monitoring_status, suppress_critical_notify, last_boot_id,
                                  connectivity_status, health_status
                        """, (rs, n) -> new Device(rs.getObject("id", UUID.class), rs.getString("hostname"),
                        rs.getObject("rack_id", UUID.class), c.rackCode(), rs.getString("monitoring_status"),
                        rs.getBoolean("suppress_critical_notify"), 0, rs.getString("last_boot_id"), -1, -1,
                        rs.getString("connectivity_status"), rs.getString("health_status")),
                        c.id(), c.timeoutSec(), c.rackId(), timeout);
                if (claimed.isEmpty()) continue;
                Device d = claimed.get(0);
                if (rule != null) {
                    alarmService.triggerOrUpdate(d.id() + ":DEVICE_OFFLINE", d.id(), null, d.name(), d.rackCode(),
                            null, rule, "设备 " + d.name() + " 超过 " + timeout + "s 未收到有效上报",
                            null, null, d.suppress(rule), System.currentTimeMillis(), d.bootId());
                }
                alarmService.syncDeviceHealthFromActiveAlarms(d.id());
                offline.add(d.id());
            }
            return offline;
        });
        for (UUID id : changed) {
            ws.broadcastChannel("DASHBOARD", "DEVICE_STATUS_CHANGED",
                    Map.of("deviceId", id.toString(), "connectivityStatus", "OFFLINE"));
        }
    }
}
