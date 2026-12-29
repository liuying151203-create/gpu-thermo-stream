package com.thermostream.device;

import com.thermostream.alarm.AlarmService;
import com.thermostream.audit.AuditService;
import com.thermostream.common.ApiException;
import com.thermostream.common.PageResponse;
import com.thermostream.rule.AlarmRuleService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1/devices")
public class DeviceController {
    private final JdbcTemplate jdbc;
    private final DeviceService deviceService;
    private final AlarmRuleService ruleService;
    private final AlarmService alarmService;
    private final AuditService audit;

    public DeviceController(JdbcTemplate jdbc, DeviceService deviceService, AlarmRuleService ruleService,
                            AlarmService alarmService, AuditService audit) {
        this.jdbc = jdbc;
        this.deviceService = deviceService;
        this.ruleService = ruleService;
        this.alarmService = alarmService;
        this.audit = audit;
    }

    public record CreateDeviceRequest(
            @NotBlank String name,
            UUID rackId,
            String unitRange,
            String ipAddress,
            String gpuModel,
            @Min(1) @Max(16) Integer gpuCount,
            String driverVersion,
            @Min(1) @Max(60) Integer samplingIntervalSec,
            @Min(5) @Max(3600) Integer offlineTimeoutSec,
            String notes
    ) {
    }

    public record PatchDeviceRequest(
            UUID rackId,
            Boolean clearRack,
            String unitRange,
            String ipAddress,
            String gpuModel,
            String driverVersion,
            @Min(1) @Max(60) Integer samplingIntervalSec,
            @Min(5) @Max(3600) Integer offlineTimeoutSec,
            @Pattern(regexp = "ENABLED|DISABLED") String monitoringStatus,
            String notes
    ) {
    }

    public record BatchMonitoringRequest(
            List<UUID> deviceIds,
            @NotBlank @Pattern(regexp = "ENABLED|DISABLED") String monitoringStatus
    ) {
    }

    public record MaintenanceRequest(
            boolean enabled,
            Long maintenanceUntil,
            String reason,
            boolean suppressCriticalNotify
    ) {
    }

    @GetMapping
    public PageResponse<Map<String, Object>> list(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) UUID rackId,
            @RequestParam(required = false) String connectivityStatus,
            @RequestParam(required = false) String healthStatus,
            @RequestParam(required = false) String monitoringStatus,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "15") int size
    ) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, size));
        StringBuilder where = new StringBuilder(" WHERE d.archived_at IS NULL");
        List<Object> params = new ArrayList<>();

        if (rackId != null) {
            where.append(" AND d.rack_id = ?");
            params.add(rackId);
        }
        if (connectivityStatus != null && !connectivityStatus.isBlank()) {
            where.append(" AND d.connectivity_status = ?");
            params.add(connectivityStatus.trim());
        }
        if (healthStatus != null && !healthStatus.isBlank()) {
            where.append(" AND d.health_status = ?");
            params.add(healthStatus.trim());
        }
        if (monitoringStatus != null && !monitoringStatus.isBlank()) {
            where.append(" AND d.monitoring_status = ?");
            params.add(monitoringStatus.trim());
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (LOWER(d.name) LIKE ? OR LOWER(COALESCE(d.ip_address,'')) LIKE ? OR LOWER(d.gpu_model) LIKE ?)");
            String like = "%" + q.trim().toLowerCase() + "%";
            params.add(like);
            params.add(like);
            params.add(like);
        }

        Long total = jdbc.queryForObject("SELECT count(*) FROM device d" + where, Long.class, params.toArray());
        params.add(safeSize);
        params.add((safePage - 1) * safeSize);

        List<Map<String, Object>> items = jdbc.query("""
                WITH gpu_stats AS (
                    SELECT device_id,
                           MAX(temperature_c) AS max_temp_c,
                           MAX(slope_c_per_sec) AS max_slope,
                           COALESCE(SUM(power_w), 0) AS total_gpu_power_w
                    FROM telemetry_latest
                    GROUP BY device_id
                ),
                alarm_stats AS (
                    SELECT device_id,
                           COUNT(*) AS active_alarm_count
                    FROM alarm
                    WHERE cleared_at IS NULL
                    GROUP BY device_id
                )
                SELECT d.id, d.name, d.rack_id, r.code AS rack_code, d.unit_range, d.ip_address,
                       d.gpu_model, d.gpu_count, d.driver_version, d.sampling_interval_sec, d.offline_timeout_sec,
                       d.connectivity_status, d.health_status, d.monitoring_status,
                       d.maintenance_until, d.maintenance_reason, d.suppress_critical_notify,
                       d.last_received_at, d.last_sampled_at, d.notes, d.created_at,
                       gs.max_temp_c,
                       gs.max_slope,
                       COALESCE(gs.total_gpu_power_w, 0) AS total_gpu_power_w,
                       COALESCE(als.active_alarm_count, 0) AS active_alarm_count
                FROM device d
                LEFT JOIN rack r ON r.id = d.rack_id
                LEFT JOIN gpu_stats gs ON gs.device_id = d.id
                LEFT JOIN alarm_stats als ON als.device_id = d.id
                """ + where + " " + """
                ORDER BY
                  CASE d.health_status WHEN 'CRITICAL' THEN 0 WHEN 'WARNING' THEN 1 WHEN 'NORMAL' THEN 2 ELSE 3 END,
                  CASE d.connectivity_status WHEN 'OFFLINE' THEN 0 WHEN 'ONLINE' THEN 1 ELSE 2 END,
                  d.name ASC
                LIMIT ? OFFSET ?
                """, (rs, rowNum) -> DeviceService.mapDeviceRow(rs), params.toArray());

        return new PageResponse<>(items, total != null ? total : 0, safePage, safeSize);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return deviceService.getDeviceSummary(id).orElseThrow(() -> ApiException.notFound("DEVICE_NOT_FOUND", "设备不存在"));
    }

    @PostMapping
    public Map<String, Object> create(@Valid @RequestBody CreateDeviceRequest req) {
        return deviceService.createDeviceWithToken(
                req.name(),
                req.rackId(),
                req.unitRange(),
                req.ipAddress(),
                req.gpuModel() != null ? req.gpuModel() : "H100 SXM5",
                req.gpuCount() != null ? req.gpuCount() : 8,
                req.driverVersion(),
                req.samplingIntervalSec() != null ? req.samplingIntervalSec() : 1,
                req.offlineTimeoutSec() != null ? req.offlineTimeoutSec() : 30,
                req.notes()
        );
    }

    @PatchMapping("/{id}")
    @Transactional
    public Map<String, Object> patch(@PathVariable UUID id, @Valid @RequestBody PatchDeviceRequest req) {
        Map<String, Object> before = deviceService.getDeviceSummary(id)
                .orElseThrow(() -> ApiException.notFound("DEVICE_NOT_FOUND", "设备不存在"));
        boolean clearRack = Boolean.TRUE.equals(req.clearRack());
        jdbc.update("""
                UPDATE device
                SET rack_id = CASE WHEN ? THEN NULL ELSE COALESCE(?, rack_id) END,
                    unit_range = COALESCE(?, unit_range),
                    ip_address = COALESCE(?, ip_address),
                    gpu_model = COALESCE(?, gpu_model),
                    driver_version = COALESCE(?, driver_version),
                    sampling_interval_sec = COALESCE(?, sampling_interval_sec),
                    offline_timeout_sec = COALESCE(?, offline_timeout_sec),
                    monitoring_status = COALESCE(?, monitoring_status),
                    notes = COALESCE(?, notes),
                    updated_at = NOW()
                WHERE id = ? AND archived_at IS NULL
                """, clearRack, req.rackId(), req.unitRange(), req.ipAddress(), req.gpuModel(), req.driverVersion(),
                req.samplingIntervalSec(), req.offlineTimeoutSec(), req.monitoringStatus(), req.notes(), id);
        if (req.monitoringStatus() != null) {
            alarmService.syncDeviceHealthFromActiveAlarms(id);
        }
        deviceService.invalidateAuthCache(id);
        Map<String, Object> after = deviceService.getDeviceSummary(id).orElseThrow();
        audit.record("DEVICE_UPDATED", "DEVICE", id.toString(), (String) after.get("name"), before, after);
        return after;
    }

    @PostMapping("/batch-monitoring")
    @Transactional
    public Map<String, Object> batchMonitoring(@Valid @RequestBody BatchMonitoringRequest req) {
        if (req.deviceIds() == null || req.deviceIds().isEmpty()) {
            throw ApiException.badRequest("EMPTY_SELECTION", "请至少选择一台设备");
        }
        int updated = 0;
        for (UUID deviceId : req.deviceIds()) {
            int rows = jdbc.update("""
                    UPDATE device SET monitoring_status = ?, updated_at = NOW()
                    WHERE id = ? AND archived_at IS NULL
                    """, req.monitoringStatus(), deviceId);
            if (rows > 0) {
                updated += rows;
                alarmService.syncDeviceHealthFromActiveAlarms(deviceId);
                deviceService.invalidateAuthCache(deviceId);
            }
        }
        Map<String, Object> auditAfter = new LinkedHashMap<>();
        auditAfter.put("monitoringStatus", req.monitoringStatus());
        auditAfter.put("updated", updated);
        audit.record("DEVICE_BATCH_MONITORING", "DEVICE", null, req.deviceIds().size() + " 台设备", null, auditAfter);
        return Map.of("updated", updated);
    }

    @PutMapping("/{id}/maintenance")
    @Transactional
    public Map<String, Object> setMaintenance(@PathVariable UUID id, @RequestBody MaintenanceRequest req) {
        Map<String, Object> before = deviceService.getDeviceSummary(id)
                .orElseThrow(() -> ApiException.notFound("DEVICE_NOT_FOUND", "设备不存在"));
        if (req.enabled()) {
            Timestamp until = req.maintenanceUntil() != null
                    ? Timestamp.from(Instant.ofEpochMilli(req.maintenanceUntil()))
                    : Timestamp.from(Instant.now().plusSeconds(3600 * 2));
            jdbc.update("""
                    UPDATE device
                    SET monitoring_status = 'MAINTENANCE', maintenance_until = ?, maintenance_reason = ?,
                        suppress_critical_notify = ?, updated_at = NOW()
                    WHERE id = ? AND archived_at IS NULL
                    """, until, req.reason(), req.suppressCriticalNotify(), id);
        } else {
            jdbc.update("""
                    UPDATE device
                    SET monitoring_status = 'ENABLED', maintenance_until = NULL, maintenance_reason = NULL,
                        suppress_critical_notify = FALSE, updated_at = NOW()
                    WHERE id = ? AND archived_at IS NULL
                    """, id);
            jdbc.update("""
                    UPDATE alarm
                    SET suppressed = FALSE, updated_at = NOW()
                    WHERE device_id = ? AND cleared_at IS NULL AND suppressed = TRUE
                    """, id);
        }
        alarmService.syncDeviceHealthFromActiveAlarms(id);
        deviceService.invalidateAuthCache(id);
        Map<String, Object> after = deviceService.getDeviceSummary(id).orElseThrow();
        audit.record(req.enabled() ? "MAINTENANCE_ENABLED" : "MAINTENANCE_CLEARED", "DEVICE", id.toString(),
                (String) after.get("name"), before, Map.of("monitoringStatus", after.get("monitoringStatus"), "reason", req.reason() != null ? req.reason() : ""));
        return after;
    }

    @DeleteMapping("/{id}")
    @Transactional
    public Map<String, Object> archive(@PathVariable UUID id) {
        Map<String, Object> before = deviceService.getDeviceSummary(id)
                .orElseThrow(() -> ApiException.notFound("DEVICE_NOT_FOUND", "设备不存在"));
        jdbc.update("UPDATE device SET archived_at = NOW(), monitoring_status = 'DISABLED', updated_at = NOW() WHERE id = ?", id);
        jdbc.update("UPDATE device_credential SET status = 'REVOKED', revoked_at = NOW() WHERE device_id = ? AND status = 'ACTIVE'", id);
        alarmService.clearAlarmsForDevice(id, "DEVICE_ARCHIVED", "设备已归档，活动告警自动清除");
        deviceService.invalidateAuthCache(id);
        audit.record("DEVICE_ARCHIVED", "DEVICE", id.toString(), (String) before.get("name"), before, Map.of("archived", true));
        return Map.of("ok", true);
    }

    @GetMapping("/{id}/credentials")
    public List<Map<String, Object>> credentials(@PathVariable UUID id) {
        deviceService.getDeviceSummary(id).orElseThrow(() -> ApiException.notFound("DEVICE_NOT_FOUND", "设备不存在"));
        return jdbc.query("""
                SELECT id, token_prefix, status, created_at, revoked_at, last_used_at
                FROM device_credential
                WHERE device_id = ?
                ORDER BY created_at DESC
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("tokenPrefix", rs.getString("token_prefix"));
            m.put("status", rs.getString("status"));
            Timestamp created = rs.getTimestamp("created_at");
            Timestamp revoked = rs.getTimestamp("revoked_at");
            Timestamp lastUsed = rs.getTimestamp("last_used_at");
            m.put("createdAt", created != null ? created.getTime() : null);
            m.put("revokedAt", revoked != null ? revoked.getTime() : null);
            m.put("lastUsedAt", lastUsed != null ? lastUsed.getTime() : null);
            return m;
        }, id);
    }

    @PostMapping("/{id}/credentials/rotate")
    public Map<String, Object> rotate(@PathVariable UUID id) {
        return deviceService.rotateToken(id);
    }

    @DeleteMapping("/{id}/credentials")
    public Map<String, Object> revoke(@PathVariable UUID id) {
        deviceService.revokeToken(id);
        return Map.of("ok", true);
    }

    @GetMapping("/{id}/gpus")
    public List<Map<String, Object>> gpus(@PathVariable UUID id) {
        return jdbc.query("""
                SELECT g.id, g.gpu_uuid, g.gpu_index, g.model,
                       tl.sampled_at, tl.temperature_c, tl.power_w, tl.memory_used_pct, tl.fan_rpm, tl.slope_c_per_sec
                FROM gpu_card g
                LEFT JOIN telemetry_latest tl ON tl.gpu_id = g.id
                WHERE g.device_id = ?
                ORDER BY g.gpu_index ASC
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("gpuUuid", rs.getString("gpu_uuid"));
            m.put("gpuIndex", rs.getInt("gpu_index"));
            m.put("model", rs.getString("model"));
            Timestamp sampled = rs.getTimestamp("sampled_at");
            m.put("sampledAt", sampled != null ? sampled.getTime() : null);
            m.put("temperatureC", rs.getObject("temperature_c"));
            m.put("powerW", rs.getObject("power_w"));
            m.put("memoryUsedPct", rs.getObject("memory_used_pct"));
            m.put("fanRpm", rs.getObject("fan_rpm"));
            m.put("slopeCPerSec", rs.getObject("slope_c_per_sec"));
            return m;
        }, id);
    }

    @GetMapping("/{id}/effective-rules")
    public List<Map<String, Object>> effectiveRules(@PathVariable UUID id) {
        Map<String, Object> dev = deviceService.getDeviceSummary(id)
                .orElseThrow(() -> ApiException.notFound("DEVICE_NOT_FOUND", "设备不存在"));
        UUID rackId = dev.get("rackId") != null ? UUID.fromString((String) dev.get("rackId")) : null;
        return ruleService.resolveEffectiveRulesForApi(id, rackId);
    }
}
