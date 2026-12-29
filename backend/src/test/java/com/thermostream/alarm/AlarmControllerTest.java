package com.thermostream.alarm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.audit.AuditService;
import com.thermostream.pipeline.PipelineMetricsService;
import com.thermostream.rule.AlarmRuleService;
import com.thermostream.ws.StreamWebSocketHandler;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AlarmControllerTest {

    @Test
    void exportCsvExceeds100RowsAndNeutralizesFormulaPrefixes() {
        AlarmService alarmService = mock(AlarmService.class);
        AuditService auditService = mock(AuditService.class);
        AlarmController controller = new AlarmController(alarmService, auditService);

        List<Map<String, Object>> rows = new ArrayList<>();
        String[] payloads = {
                "=CMD|'/C calc'!A0",
                "+SUM(1,2)",
                "-1+1",
                "@SUM(A1:A2)",
                "\t=1+1",
                "\r+1+1",
                "   =HYPERLINK(\"http://evil\")"
        };
        for (int i = 0; i < 150; i++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", "alarm-" + i);
            r.put("deviceName", i < payloads.length ? payloads[i] : "GPU-A01-" + i);
            r.put("rackCode", "A01");
            r.put("gpuLabel", "GPU 0");
            r.put("ruleType", "HIGH_TEMPERATURE");
            r.put("severity", "CRITICAL");
            r.put("status", "ACTIVE_UNACK");
            r.put("assigneeName", null);
            r.put("peakTempC", 88.5);
            r.put("peakSlope", 0.55);
            r.put("occurrenceCount", 3);
            r.put("leadTimeSec", 12);
            r.put("startedAt", 1_767_000_000_000L + i * 1000L);
            r.put("clearReason", null);
            rows.add(r);
        }

        when(alarmService.exportRows(null, null, null, null)).thenReturn(rows);

        ResponseEntity<byte[]> resp = controller.exportCsv(null, null, null, null);
        assertEquals(200, resp.getStatusCode().value());
        String csv = new String(Objects.requireNonNull(resp.getBody()), StandardCharsets.UTF_8);
        assertTrue(csv.startsWith("\uFEFF"));

        String[] lines = csv.split("\n");
        // 1 header + 150 data rows (no silent 100-row truncation)
        assertEquals(151, lines.length);

        assertTrue(csv.contains("\"'=CMD|'/C calc'!A0\""));
        assertTrue(csv.contains("\"'+SUM(1,2)\""));
        assertTrue(csv.contains("\"'-1+1\""));
        assertTrue(csv.contains("\"'@SUM(A1:A2)\""));
        assertTrue(csv.contains("\"'\t=1+1\""));
        assertTrue(csv.contains("\"'\r+1+1\""));
        assertTrue(csv.contains("\"'   =HYPERLINK"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void triggerOrUpdateHandlesNullTempAndNullSlopeForDeviceOffline() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AuditService audit = mock(AuditService.class);
        StreamWebSocketHandler ws = mock(StreamWebSocketHandler.class);
        PipelineMetricsService metrics = new PipelineMetricsService();
        AlarmService service = new AlarmService(jdbc, new ObjectMapper(), audit, ws, metrics);

        // No existing alarm -> insert new DEVICE_OFFLINE alarm
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbc.queryForList(anyString(), eq(String.class), any())).thenReturn(List.of());

        var rule = new AlarmRuleService.ResolvedRule(
                UUID.randomUUID(),
                "离线规则",
                "DEVICE_OFFLINE",
                "GLOBAL",
                null,
                "WARNING",
                true,
                true,
                "WARNING",
                30,
                true,
                1,
                Map.of("timeoutMultiplier", 1.0)
        );

        UUID devId = UUID.randomUUID();
        assertDoesNotThrow(() -> service.triggerOrUpdate(
                "offline:" + devId,
                devId,
                null,
                "GPU-A01-01",
                "A01",
                null,
                rule,
                "设备离线",
                null,
                null,
                false,
                1_767_000_000_000L,
                null
        ));

        // Existing alarm merge with null peakTemp/peakSlope and null incoming temp/slope
        Map<String, Object> existingRow = new HashMap<>();
        existingRow.put("id", UUID.randomUUID().toString());
        existingRow.put("peakTemp", null);
        existingRow.put("peakSlope", null);
        existingRow.put("count", 1L);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of(existingRow));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(1);

        assertDoesNotThrow(() -> service.triggerOrUpdate(
                "offline:" + devId,
                devId,
                null,
                "GPU-A01-01",
                "A01",
                null,
                rule,
                "设备离线",
                null,
                null,
                false,
                1_767_000_005_000L,
                null
        ));
    }

    @Test
    @SuppressWarnings("unchecked")
    void getAlarmCurveAggregatesPerSampleBeforeBucketingWhenGpuIdIsNull() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AlarmService service = new AlarmService(jdbc, new ObjectMapper(), mock(AuditService.class),
                mock(StreamWebSocketHandler.class), new PipelineMetricsService());

        UUID alarmId = UUID.randomUUID();
        UUID deviceId = UUID.randomUUID();
        long startMs = 1_767_000_000_000L;
        long clearedMs = startMs + 600_000L;

        Map<String, Object> alarmMap = new LinkedHashMap<>();
        alarmMap.put("id", alarmId.toString());
        alarmMap.put("deviceId", deviceId.toString());
        alarmMap.put("gpuId", null);
        alarmMap.put("startedAt", startMs);
        alarmMap.put("clearedAt", clearedMs);
        alarmMap.put("peakTempC", null);
        alarmMap.put("ruleConfigSnapshot", Map.of("timeoutMultiplier", 1.0));
        alarmMap.put("ruleType", "DEVICE_OFFLINE");

        when(jdbc.query(contains("FROM alarm a"), any(RowMapper.class), eq(alarmId)))
                .thenReturn(List.of(alarmMap));

        when(jdbc.query(contains("WITH per_sample AS"), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());

        Map<String, Object> res = service.getAlarmCurve(alarmId);
        assertEquals(alarmId.toString(), res.get("alarmId"));

        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(jdbc).query(sqlCaptor.capture(), any(RowMapper.class), eq(deviceId), any(), any(), any(), any());
        String curveSql = sqlCaptor.getValue();
        assertTrue(curveSql.contains("WITH per_sample AS"), "Expected per_sample CTE for device-wide alarm curve");
        assertTrue(curveSql.contains("SUM(power_w) AS dev_power"));
        assertTrue(curveSql.contains("GROUP BY sampled_at"));
        assertTrue(curveSql.contains("AVG(dev_power) AS avg_power"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void p105TriggerOrUpdateAndClaimEnforceDeviceThenAlarmLockOrderAndClearedAtNullGuard() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AlarmService service = new AlarmService(jdbc, new ObjectMapper(), mock(AuditService.class),
                mock(StreamWebSocketHandler.class), new PipelineMetricsService());

        UUID devId = UUID.randomUUID();
        UUID alarmId = UUID.randomUUID();
        Map<String, Object> existingRow = new HashMap<>();
        existingRow.put("id", alarmId.toString());
        existingRow.put("peakTemp", 86.0);
        existingRow.put("peakSlope", 0.5);
        existingRow.put("count", 1L);

        when(jdbc.queryForList(contains("FROM device WHERE id = ? FOR UPDATE"), eq(UUID.class), eq(devId)))
                .thenReturn(List.of(devId));
        when(jdbc.query(contains("FROM alarm"), any(RowMapper.class), eq("fp-1")))
                .thenReturn(List.of(existingRow));
        when(jdbc.update(contains("UPDATE alarm"), any(), any(), any(), any(), eq(alarmId)))
                .thenReturn(1);

        var rule = new AlarmRuleService.ResolvedRule(
                UUID.randomUUID(), "高温规则", "HIGH_TEMPERATURE", "GLOBAL", null, "CRITICAL",
                true, false, "MAJOR", 30, true, 1, Map.of("triggerThreshold", 85));

        service.triggerOrUpdate("fp-1", devId, UUID.randomUUID(), "GPU-A01-01", "A01", "GPU 0",
                rule, "温度超限", 88.0, 0.6, false, 1_767_000_000_000L, "boot-1");

        var inOrder = inOrder(jdbc);
        inOrder.verify(jdbc).queryForList(contains("SELECT id FROM device WHERE id = ? FOR UPDATE"), eq(UUID.class), eq(devId));
        inOrder.verify(jdbc).query(argThat((String sql) ->
                        sql.contains("FROM alarm") && sql.contains("cleared_at IS NULL") && sql.contains("FOR UPDATE")),
                any(RowMapper.class), eq("fp-1"));
        inOrder.verify(jdbc).update(argThat((String sql) ->
                        sql.contains("UPDATE alarm") && sql.contains("WHERE id = ? AND cleared_at IS NULL")),
                any(), any(), any(), any(), eq(alarmId));

        // Claim also locks parent device before updating alarm
        var principal = new com.thermostream.common.AppUserPrincipal(
                UUID.randomUUID(), "admin", "管理员", "hash", "ADMIN", true);
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        principal, null, principal.getAuthorities()));
        try {
            reset(jdbc);
            when(jdbc.queryForList(contains("FOR UPDATE OF d"), eq(UUID.class), eq(alarmId))).thenReturn(List.of(devId));
            when(jdbc.update(contains("SET assignee_id = ?"), any(), eq(alarmId), eq(0L))).thenReturn(1);
            when(jdbc.query(contains("FROM alarm a"), any(RowMapper.class), eq(alarmId)))
                    .thenReturn(List.of(Map.of("id", alarmId.toString(), "actionVersion", 1L)));

            service.claim(alarmId, 0L);

            var claimOrder = inOrder(jdbc);
            claimOrder.verify(jdbc).queryForList(contains("FOR UPDATE OF d"), eq(UUID.class), eq(alarmId));
            claimOrder.verify(jdbc).update(contains("WHERE id = ? AND assignee_id IS NULL AND cleared_at IS NULL AND action_version = ?"),
                    any(), eq(alarmId), eq(0L));
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }
}
