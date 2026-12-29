package com.thermostream.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.alarm.AlarmService;
import com.thermostream.config.AppProperties;
import com.thermostream.rule.AlarmRuleService;
import com.thermostream.rule.AlarmRuleService.ResolvedRule;
import com.thermostream.ws.StreamWebSocketHandler;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.Invocation;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ParameterizedPreparedStatementSetter;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TelemetryStreamProcessorTest {

    private JdbcTemplate jdbc;
    private ObjectMapper mapper;
    private Validator validator;
    private AlarmRuleService ruleService;
    private AlarmService alarmService;
    private PipelineMetricsService metrics;
    private StreamWebSocketHandler ws;
    private KafkaTemplate<String, String> kafka;
    private AppProperties props;
    private TransactionStatus txStatus;
    private PlatformTransactionManager txManager;
    private TelemetryStreamProcessor processor;
    private Acknowledgment ack;

    private UUID deviceId;
    private UUID gpu0Id;
    private String gpu0Uuid;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        mapper = new ObjectMapper();
        validator = Validation.buildDefaultValidatorFactory().getValidator();
        ruleService = mock(AlarmRuleService.class);
        alarmService = mock(AlarmService.class);
        metrics = new PipelineMetricsService();
        ws = mock(StreamWebSocketHandler.class);
        kafka = mock(KafkaTemplate.class);
        props = new AppProperties();
        ack = mock(Acknowledgment.class);

        txStatus = spy(new SimpleTransactionStatus() {
            @Override
            public Object createSavepoint() {
                return new Object();
            }

            @Override
            public void rollbackToSavepoint(Object savepoint) {
            }

            @Override
            public void releaseSavepoint(Object savepoint) {
            }
        });
        txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any(TransactionDefinition.class))).thenReturn(txStatus);

        when(ruleService.getRuleEpoch()).thenReturn(1L);
        when(ruleService.loadAllActiveRules()).thenReturn(List.of());
        when(kafka.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));

        lenient().when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
        lenient().when(jdbc.queryForList(anyString(), eq(Long.class))).thenReturn(List.of(1L));

        processor = new TelemetryStreamProcessor(
                jdbc, mapper, validator, ruleService, alarmService, metrics, ws, kafka, props, txManager);

        deviceId = UUID.randomUUID();
        gpu0Id = UUID.randomUUID();
        gpu0Uuid = "GPU-" + deviceId.toString().substring(0, 8) + "-0";
    }

    private ConsumerRecord<String, String> recordOf(long offset, UUID msgId, String bootId, long seq, long sampledAt,
                                                    int gpuIndex, String gpuUuid, double tempC) throws Exception {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("deviceId", deviceId.toString());
        env.put("deviceName", "GPU-A01-01");
        env.put("rackCode", "A01");
        env.put("monitoringStatus", "ENABLED");
        env.put("messageId", msgId.toString());
        env.put("bootId", bootId);
        env.put("sequence", seq);
        env.put("sampledAt", sampledAt);
        env.put("receivedAt", sampledAt);
        env.put("gpus", List.of(Map.of(
                "gpuUuid", gpuUuid,
                "gpuIndex", gpuIndex,
                "temperatureC", tempC,
                "powerW", 300.0,
                "memoryUsedPct", 55.0,
                "fanRpm", 3500
        )));
        return new ConsumerRecord<>(props.getKafka().getTelemetryTopic(), 0, offset, deviceId.toString(),
                mapper.writeValueAsString(env));
    }

    @SuppressWarnings("unchecked")
    private void stubDeviceLoad(String connectivityStatus, String lastBootId, long lastSeq, long lastSampledAt) {
        when(jdbc.query(contains("FROM device d LEFT JOIN rack r"), any(RowMapper.class), any()))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getObject("id", UUID.class)).thenReturn(deviceId);
                    when(rs.getString("name")).thenReturn("GPU-A01-01");
                    when(rs.getObject("rack_id", UUID.class)).thenReturn(null);
                    when(rs.getString("rack_code")).thenReturn("A01");
                    when(rs.getString("monitoring_status")).thenReturn("ENABLED");
                    when(rs.getBoolean("suppress_critical_notify")).thenReturn(false);
                    when(rs.getString("connectivity_status")).thenReturn(connectivityStatus);
                    when(rs.getString("health_status")).thenReturn("NORMAL");
                    when(rs.getInt("gpu_count")).thenReturn(8);
                    when(rs.getString("last_boot_id")).thenReturn(lastBootId);
                    when(rs.getLong("seq")).thenReturn(lastSeq);
                    when(rs.getTimestamp("last_sampled_at"))
                            .thenReturn(lastSampledAt > 0 ? new Timestamp(lastSampledAt) : null);
                    return List.of(rm.mapRow(rs, 0));
                });

        lenient().when(jdbc.queryForList(contains("SELECT id FROM gpu_card"), eq(UUID.class), eq(deviceId), eq(gpu0Uuid), eq(0)))
                .thenReturn(List.of(gpu0Id));
    }

    private void stubBatchWritesOk() {
        when(jdbc.batchUpdate(anyString(), anyCollection(), anyInt(), any(ParameterizedPreparedStatementSetter.class)))
                .thenAnswer(inv -> {
                    Collection<?> items = inv.getArgument(1);
                    int[] counts = new int[items.size()];
                    Arrays.fill(counts, 1);
                    return new int[][]{counts};
                });
        when(jdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class)))
                .thenReturn(new int[]{1});
    }

    @Test
    @SuppressWarnings("unchecked")
    void p101ReadsRuleEpochWithForShareInsideTxBeforeLoadAllActiveRules() throws Exception {
        long now = System.currentTimeMillis();
        stubDeviceLoad("ONLINE", null, -1L, -1L);
        when(jdbc.query(contains("UNNEST"), any(RowMapper.class), any(), any())).thenReturn(List.of());
        stubBatchWritesOk();

        processor.onMessage(List.of(recordOf(1L, UUID.randomUUID(), "boot-1", 1L, now, 0, gpu0Uuid, 62.0)), ack);

        List<Invocation> allJdbcInvocations = new ArrayList<>(mockingDetails(jdbc).getInvocations());
        List<Invocation> allRuleInvocations = new ArrayList<>(mockingDetails(ruleService).getInvocations());

        Invocation forShareCall = allJdbcInvocations.stream()
                .filter(inv -> inv.getRawArguments().length > 0
                        && inv.getRawArguments()[0] instanceof String s
                        && s.toUpperCase(Locale.ROOT).contains("FOR SHARE"))
                .findFirst()
                .orElse(null);
        Invocation loadRulesCall = allRuleInvocations.stream()
                .filter(inv -> "loadAllActiveRules".equals(inv.getMethod().getName()))
                .findFirst()
                .orElse(null);

        assertNotNull(forShareCall, "Expected FOR SHARE rule epoch lock query inside TX");
        assertNotNull(loadRulesCall);
        assertTrue(forShareCall.getSequenceNumber() < loadRulesCall.getSequenceNumber(),
                "FOR SHARE rule epoch query must execute before loadAllActiveRules()");
    }

    @Test
    @SuppressWarnings("unchecked")
    void p102WindowReconstructionRecalculatesSlopeInsteadOfTrustingPersistedDbSlope() throws Exception {
        long now = System.currentTimeMillis();
        long prevSampled = now - 1000L;
        stubDeviceLoad("ONLINE", "boot-hydrate", 20L, prevSampled);

        var slopeRule = new ResolvedRule(
                UUID.randomUUID(), "斜率规则", "THERMAL_SLOPE", "GLOBAL", null, "MAJOR",
                true, true, "MAJOR", 30, true, 1,
                Map.of("windowSec", 30, "minSpanSec", 15, "minSamples", 5,
                        "triggerThreshold", 0.40, "clearThreshold", 0.20,
                        "triggerConsecutive", 3, "clearConsecutive", 3));
        when(ruleService.loadAllActiveRules()).thenReturn(List.of(slopeRule));
        when(ruleService.resolveRule(eq(List.of(slopeRule)), eq("THERMAL_SLOPE"), eq(deviceId), any()))
                .thenReturn(Optional.of(slopeRule));
        when(jdbc.query(contains("UNNEST"), any(RowMapper.class), any(), any())).thenReturn(List.of());
        when(jdbc.queryForList(contains("FROM alarm WHERE device_id = ANY"), eq(String.class), any()))
                .thenReturn(List.of());
        when(alarmService.syncDeviceHealthFromActiveAlarms(deviceId)).thenReturn("WARNING");
        stubBatchWritesOk();

        // Replay 20 historical samples ramping at +0.8°C/s (62.0 -> 77.2°C) while DB persisted slope_c_per_sec=0.0
        doAnswer(inv -> {
            RowCallbackHandler rch = inv.getArgument(1);
            for (int i = 0; i < 20; i++) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getTimestamp("sampled_at")).thenReturn(new Timestamp(now - (20 - i) * 1000L));
                when(rs.getDouble("temperature_c")).thenReturn(62.0 + i * 0.8);
                lenient().when(rs.getDouble("slope_c_per_sec")).thenReturn(0.0);
                lenient().when(rs.wasNull()).thenReturn(false);
                rch.processRow(rs);
            }
            return null;
        }).when(jdbc).query(contains("FROM telemetry t"), any(RowCallbackHandler.class), any(), any(), any(), any(), any());

        processor.onMessage(List.of(recordOf(1L, UUID.randomUUID(), "boot-hydrate", 21L, now, 0, gpu0Uuid, 78.0)), ack);

        verify(alarmService, times(1)).triggerOrUpdate(
                eq(deviceId + ":" + gpu0Uuid + ":THERMAL_SLOPE"),
                eq(deviceId), eq(gpu0Id), anyString(), any(), anyString(),
                eq(slopeRule), anyString(), eq(78.0), anyDouble(), eq(false), eq(now), eq("boot-hydrate"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void m5BatchDuplicatePreCheckAndInBatchDedupDropDuplicates() throws Exception {
        long now = System.currentTimeMillis();
        UUID preExistingMsgId = UUID.randomUUID();
        UUID inBatchDupMsgId = UUID.randomUUID();
        stubDeviceLoad("ONLINE", null, -1L, -1L);
        stubBatchWritesOk();

        // Simulate DB pre-check returning preExistingMsgId as already seen
        when(jdbc.query(contains("UNNEST"), any(RowMapper.class), any(), any()))
                .thenAnswer(inv -> {
                    RowMapper<?> rm = inv.getArgument(1);
                    ResultSet rs = mock(ResultSet.class);
                    when(rs.getObject("device_id", UUID.class)).thenReturn(deviceId);
                    when(rs.getObject("message_id", UUID.class)).thenReturn(preExistingMsgId);
                    return List.of(rm.mapRow(rs, 0));
                });

        var r0 = recordOf(0L, preExistingMsgId, "boot-1", 1L, now - 1000, 0, gpu0Uuid, 60.0);
        var r1 = recordOf(1L, inBatchDupMsgId, "boot-1", 2L, now, 0, gpu0Uuid, 63.0);
        var r2 = recordOf(2L, inBatchDupMsgId, "boot-1", 2L, now, 0, gpu0Uuid, 63.0);

        processor.onMessage(List.of(r0, r1, r2), ack);

        assertEquals(2L, metrics.dedupDropped.get());
        assertEquals(1L, metrics.kafkaConsumed.get());
        verify(ack, times(1)).acknowledge();
    }

    @Test
    @SuppressWarnings("unchecked")
    void savepointRollbackIsolatesInvalidGpuAndAllowsFollowingValidRecord() throws Exception {
        long now = System.currentTimeMillis();
        stubDeviceLoad("ONLINE", null, -1L, -1L);
        when(jdbc.query(contains("UNNEST"), any(RowMapper.class), any(), any())).thenReturn(List.of());
        stubBatchWritesOk();

        var badGpuIndexRec = recordOf(0L, UUID.randomUUID(), "boot-1", 1L, now - 100, 99, gpu0Uuid, 64.0);
        var validRec = recordOf(1L, UUID.randomUUID(), "boot-1", 2L, now, 0, gpu0Uuid, 64.5);

        processor.onMessage(List.of(badGpuIndexRec, validRec), ack);

        verify(txStatus, atLeastOnce()).createSavepoint();
        verify(txStatus, atLeastOnce()).rollbackToSavepoint(any());
        ArgumentCaptor<ProducerRecord<String, String>> dlqCaptor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafka, times(1)).send(dlqCaptor.capture());
        assertEquals(props.getKafka().getDlqTopic(), dlqCaptor.getValue().topic());
        assertEquals("INVALID_GPU_READING",
                new String(dlqCaptor.getValue().headers().lastHeader("error").value(), StandardCharsets.UTF_8));
        assertEquals(1L, metrics.kafkaDlqSent.get());
        assertEquals(1L, metrics.kafkaConsumed.get());
        verify(ack, times(1)).acknowledge();
    }

    @Test
    void dlqFailureRollsBackWithoutAcknowledgingOffsets() {
        when(kafka.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("dlq down")));

        var invalidJsonRec = new ConsumerRecord<>(
                props.getKafka().getTelemetryTopic(), 0, 0L, deviceId.toString(), "{not-json");

        assertThrows(IllegalStateException.class, () -> processor.onMessage(List.of(invalidJsonRec), ack));
        assertEquals(1L, metrics.dbWriteFailures.get());
        verify(ack, never()).acknowledge();
    }

    @Test
    @SuppressWarnings("unchecked")
    void updateDevicesSkipsAutoClearWhenAlreadyOnlineAndReconcilesHealthOnOfflineRecovery() throws Exception {
        long now = System.currentTimeMillis();
        when(jdbc.query(contains("UNNEST"), any(RowMapper.class), any(), any())).thenReturn(List.of());
        stubBatchWritesOk();

        // Case 1: Already ONLINE -> skips autoClear & syncDeviceHealthFromActiveAlarms
        stubDeviceLoad("ONLINE", null, -1L, -1L);
        processor.onMessage(List.of(recordOf(1L, UUID.randomUUID(), "boot-1", 1L, now, 0, gpu0Uuid, 60.0)), ack);
        verify(alarmService, never()).autoClear(contains(":DEVICE_OFFLINE"), anyString(), anyString());
        verify(alarmService, never()).syncDeviceHealthFromActiveAlarms(deviceId);

        // Case 2: OFFLINE -> autoClear DEVICE_OFFLINE + syncDeviceHealthFromActiveAlarms + WS carries reconciled health
        reset(alarmService, ws);
        stubDeviceLoad("OFFLINE", null, -1L, -1L);
        when(alarmService.syncDeviceHealthFromActiveAlarms(deviceId)).thenReturn("NORMAL");

        processor.onMessage(List.of(recordOf(2L, UUID.randomUUID(), "boot-1", 2L, now + 1000, 0, gpu0Uuid, 61.0)), ack);

        verify(alarmService, times(1)).autoClear(
                eq(deviceId + ":DEVICE_OFFLINE"), eq("AUTO_RECOVERY"), anyString());
        verify(alarmService, times(1)).syncDeviceHealthFromActiveAlarms(deviceId);
        ArgumentCaptor<Map<String, Object>> wsPayload = ArgumentCaptor.forClass(Map.class);
        verify(ws, times(1)).broadcastDeviceTelemetry(eq(deviceId.toString()), wsPayload.capture());
        assertEquals("NORMAL", wsPayload.getValue().get("healthStatus"));
    }
}
