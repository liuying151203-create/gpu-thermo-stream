package com.thermostream.device;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.alarm.AlarmController;
import com.thermostream.alarm.AlarmService;
import com.thermostream.audit.AuditService;
import com.thermostream.common.ApiException;
import com.thermostream.dashboard.DashboardController;
import com.thermostream.pipeline.PipelineMetricsService;
import com.thermostream.rack.RackController;
import com.thermostream.rule.AlarmRuleService;
import com.thermostream.ws.StreamWebSocketHandler;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DeviceAndRackSqlTest {

    @Test
    @SuppressWarnings("unchecked")
    void deviceAndRackQueriesUseSeparatedGpuStatsAndAlarmStatsCtes() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AuditService audit = mock(AuditService.class);
        DeviceService deviceService = new DeviceService(jdbc, audit);
        DeviceController deviceController = new DeviceController(
                jdbc, deviceService, mock(AlarmRuleService.class), mock(AlarmService.class), audit);
        RackController rackController = new RackController(jdbc, audit);

        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.query(sqlCaptor.capture(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        when(jdbc.query(sqlCaptor.capture(), any(RowMapper.class))).thenReturn(List.of());

        deviceController.list(null, null, null, null, null, 1, 15);
        deviceService.getDeviceSummary(UUID.randomUUID());
        rackController.list();

        List<String> capturedSql = sqlCaptor.getAllValues();
        assertEquals(3, capturedSql.size());

        for (String sql : capturedSql) {
            assertTrue(sql.contains("WITH gpu_stats AS"), "Expected gpu_stats CTE in: " + sql);
            assertTrue(sql.contains("alarm_stats AS"), "Expected alarm_stats CTE in: " + sql);
            assertFalse(sql.contains("LEFT JOIN alarm a ON"), "Must NOT directly join alarm table alongside telemetry_latest");
        }
    }

    @Test
    void deviceRowMapperPreservesNullAndNegativeMaxTemperature() throws Exception {
        ResultSet rsNull = mock(ResultSet.class);
        when(rsNull.getString("id")).thenReturn(UUID.randomUUID().toString());
        when(rsNull.getString("name")).thenReturn("GPU-NULL");
        when(rsNull.getObject("max_temp_c")).thenReturn(null);
        when(rsNull.getObject("max_slope")).thenReturn(null);
        Map<String, Object> mappedNull = DeviceService.mapDeviceRow(rsNull);
        assertNull(mappedNull.get("maxTempC"));
        assertNull(mappedNull.get("maxSlope"));
        assertNull(mappedNull.get("totalGpuPowerW"));

        ResultSet rsNegative = mock(ResultSet.class);
        when(rsNegative.getString("id")).thenReturn(UUID.randomUUID().toString());
        when(rsNegative.getString("name")).thenReturn("GPU-COLD");
        when(rsNegative.getObject("max_temp_c")).thenReturn(-12.54);
        when(rsNegative.getObject("max_slope")).thenReturn(-0.123);
        when(rsNegative.getDouble("total_gpu_power_w")).thenReturn(420.0);
        Map<String, Object> mappedNeg = DeviceService.mapDeviceRow(rsNegative);
        assertEquals(-12.5, mappedNeg.get("maxTempC"));
        assertEquals(-0.12, mappedNeg.get("maxSlope"));
        assertEquals(420L, mappedNeg.get("totalGpuPowerW"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void dashboardRackHealthHandlesNullAndNegativeTemperaturesWithoutMapOfNpe() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        DashboardController controller = new DashboardController(jdbc);

        Map<String, Object> nullTempDevice = new LinkedHashMap<>();
        nullTempDevice.put("rackId", "rack-1");
        nullTempDevice.put("rackCode", "A01");
        nullTempDevice.put("rackName", "Rack A01");
        nullTempDevice.put("room", "DC-A");
        nullTempDevice.put("ratedPowerKw", 40.0);
        nullTempDevice.put("coolingType", "LIQUID");
        nullTempDevice.put("deviceId", "dev-1");
        nullTempDevice.put("deviceName", "GPU-UNREPORTED");
        nullTempDevice.put("connectivityStatus", "UNKNOWN");
        nullTempDevice.put("healthStatus", "UNKNOWN");
        nullTempDevice.put("monitoringStatus", "ENABLED");
        nullTempDevice.put("maxTempC", null);
        nullTempDevice.put("maxSlope", null);

        Map<String, Object> coldTempDevice = new LinkedHashMap<>(nullTempDevice);
        coldTempDevice.put("deviceId", "dev-2");
        coldTempDevice.put("deviceName", "GPU-COLD");
        coldTempDevice.put("connectivityStatus", "ONLINE");
        coldTempDevice.put("healthStatus", "NORMAL");
        coldTempDevice.put("maxTempC", -15.3);
        coldTempDevice.put("maxSlope", -0.05);

        when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(List.of(nullTempDevice, coldTempDevice));

        List<Map<String, Object>> racks = controller.rackHealth();
        assertEquals(1, racks.size());
        List<Map<String, Object>> devices = (List<Map<String, Object>>) racks.get(0).get("devices");
        assertEquals(2, devices.size());
        assertNull(devices.get(0).get("maxTempC"));
        assertNull(devices.get(0).get("maxSlope"));
        assertEquals(-15.3, devices.get(1).get("maxTempC"));
        assertEquals(-0.05, devices.get(1).get("maxSlope"));
    }

    @Test
    void alarmAssignRejectsDisabledOrViewerUser() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AlarmService alarmService = new AlarmService(jdbc, new ObjectMapper(), mock(AuditService.class),
                mock(StreamWebSocketHandler.class), new PipelineMetricsService());
        AlarmController alarmController = new AlarmController(alarmService, mock(AuditService.class));

        var principal = new com.thermostream.common.AppUserPrincipal(
                UUID.randomUUID(), "admin", "管理员", "hash", "ADMIN", true);
        SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        principal, null, principal.getAuthorities()));

        try {
            UUID alarmId = UUID.randomUUID();
            UUID viewerOrDisabledId = UUID.randomUUID();
            ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
            when(jdbc.queryForList(sqlCaptor.capture(), eq(String.class), eq(viewerOrDisabledId)))
                    .thenReturn(List.of());

            ApiException ex = assertThrows(ApiException.class, () ->
                    alarmController.assign(alarmId, new AlarmController.AssignRequest(viewerOrDisabledId, 0L)));
            assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
            assertEquals("INVALID_ASSIGNEE", ex.getCode());
            assertTrue(sqlCaptor.getValue().contains("enabled = TRUE"));
            assertTrue(sqlCaptor.getValue().contains("role IN ('ADMIN', 'OPERATOR')"));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void p104AuthCacheGenerationGuardPreventsStaleDbReadFromPopulatingRevokedToken() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AuditService audit = mock(AuditService.class);
        DeviceService deviceService = new DeviceService(jdbc, audit);

        UUID devId = UUID.randomUUID();
        var staleDevice = new DeviceService.AuthenticatedDevice(
                devId, "GPU-A01-01", null, "A01", "ENABLED", UUID.randomUUID(), 8);

        // First DB lookup simulates a concurrent revoke/invalidate occurring mid-query before cache write
        when(jdbc.query(contains("FROM device_credential c"), any(RowMapper.class), anyString()))
                .thenAnswer(inv -> {
                    deviceService.invalidateAuthCache(devId);
                    return List.of(staleDevice);
                })
                .thenReturn(List.of());

        // First call returns the in-flight DB result, but generation guard must skip caching it
        assertTrue(deviceService.authenticateByToken("ts_revoked_midflight").isPresent());
        // Subsequent call must re-query DB (not serve stale cache!) and return empty
        assertTrue(deviceService.authenticateByToken("ts_revoked_midflight").isEmpty());
        verify(jdbc, times(2)).query(contains("FROM device_credential c"), any(RowMapper.class), anyString());
    }

    @Test
    void p201BatchMonitoringHandlesNullEmptyIdsAndNullSafeAuditMap() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AuditService audit = mock(AuditService.class);
        AlarmService alarmService = mock(AlarmService.class);
        DeviceService deviceService = new DeviceService(jdbc, audit);
        DeviceController controller = new DeviceController(
                jdbc, deviceService, mock(AlarmRuleService.class), alarmService, audit);

        ApiException emptyEx = assertThrows(ApiException.class, () ->
                controller.batchMonitoring(new DeviceController.BatchMonitoringRequest(null, "ENABLED")));
        assertEquals("EMPTY_SELECTION", emptyEx.getCode());

        UUID devId = UUID.randomUUID();
        when(jdbc.update(contains("UPDATE device SET monitoring_status"), eq("DISABLED"), eq(devId))).thenReturn(1);
        Map<String, Object> res = controller.batchMonitoring(
                new DeviceController.BatchMonitoringRequest(List.of(devId), "DISABLED"));
        assertEquals(1, res.get("updated"));
        verify(alarmService).syncDeviceHealthFromActiveAlarms(devId);
        verify(audit).record(eq("DEVICE_BATCH_MONITORING"), eq("DEVICE"), isNull(), anyString(), isNull(), any(Map.class));
    }
}
