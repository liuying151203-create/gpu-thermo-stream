package com.thermostream.rack;

import com.thermostream.audit.AuditService;
import com.thermostream.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.*;

@RestController
@RequestMapping("/api/v1/racks")
public class RackController {
    private final JdbcTemplate jdbc;
    private final AuditService audit;

    public RackController(JdbcTemplate jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public record RackCreateRequest(
            @NotBlank String code,
            @NotBlank String name,
            @NotBlank String room,
            @DecimalMin("1.0") BigDecimal ratedPowerKw,
            @Pattern(regexp = "AIR|LIQUID|HYBRID") String coolingType,
            Integer totalUnits,
            String notes
    ) {
    }

    public record RackPatchRequest(
            String name,
            String room,
            @DecimalMin("1.0") BigDecimal ratedPowerKw,
            @Pattern(regexp = "AIR|LIQUID|HYBRID") String coolingType,
            Integer totalUnits,
            String notes
    ) {
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return jdbc.query("""
                WITH gpu_stats AS (
                    SELECT device_id,
                           MAX(temperature_c) AS max_temp_c,
                           SUM(power_w) AS total_gpu_power_w,
                           COUNT(*) AS reporting_gpus
                    FROM telemetry_latest
                    GROUP BY device_id
                ),
                alarm_stats AS (
                    SELECT device_id,
                           COUNT(*) AS active_alarm_count,
                           COUNT(*) FILTER (WHERE severity = 'CRITICAL') AS critical_alarm_count
                    FROM alarm
                    WHERE cleared_at IS NULL
                    GROUP BY device_id
                )
                SELECT r.id, r.code, r.name, r.room, r.rated_power_kw, r.cooling_type, r.total_units, r.notes,
                       COUNT(d.id) AS device_count,
                       COUNT(d.id) FILTER (WHERE d.connectivity_status = 'ONLINE') AS online_count,
                       MAX(gs.max_temp_c) AS max_temp_c,
                       SUM(gs.total_gpu_power_w) AS total_gpu_power_w,
                       COALESCE(SUM(gs.reporting_gpus), 0) AS reporting_gpus,
                       COALESCE(SUM(als.active_alarm_count), 0) AS active_alarm_count,
                       COALESCE(SUM(als.critical_alarm_count), 0) AS critical_alarm_count
                FROM rack r
                LEFT JOIN device d ON d.rack_id = r.id AND d.archived_at IS NULL
                LEFT JOIN gpu_stats gs ON gs.device_id = d.id
                LEFT JOIN alarm_stats als ON als.device_id = d.id
                WHERE r.archived_at IS NULL
                GROUP BY r.id
                ORDER BY r.code ASC
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            double ratedKw = rs.getBigDecimal("rated_power_kw").doubleValue();
            long reportingGpus = rs.getLong("reporting_gpus");
            Object powerObj = rs.getObject("total_gpu_power_w");
            Long gpuPowerW = (reportingGpus > 0 && powerObj instanceof Number n) ? Math.round(n.doubleValue()) : null;
            Double utilization = (gpuPowerW != null && ratedKw > 0)
                    ? Math.round((gpuPowerW / (ratedKw * 1000.0)) * 1000.0) / 10.0
                    : null;
            m.put("id", rs.getString("id"));
            m.put("code", rs.getString("code"));
            m.put("name", rs.getString("name"));
            m.put("room", rs.getString("room"));
            m.put("ratedPowerKw", ratedKw);
            m.put("coolingType", rs.getString("cooling_type"));
            m.put("totalUnits", rs.getInt("total_units"));
            m.put("notes", rs.getString("notes"));
            m.put("deviceCount", rs.getInt("device_count"));
            m.put("onlineCount", rs.getInt("online_count"));
            Object maxTemp = rs.getObject("max_temp_c");
            m.put("maxTempC", maxTemp != null ? Math.round(((Number) maxTemp).doubleValue() * 10.0) / 10.0 : null);
            m.put("totalGpuPowerW", gpuPowerW);
            m.put("gpuPowerUtilizationPct", utilization);
            m.put("activeAlarmCount", rs.getInt("active_alarm_count"));
            m.put("criticalAlarmCount", rs.getInt("critical_alarm_count"));
            return m;
        });
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return findRack(id).orElseThrow(() -> ApiException.notFound("RACK_NOT_FOUND", "机柜不存在"));
    }

    @PostMapping
    public Map<String, Object> create(@Valid @RequestBody RackCreateRequest req) {
        String code = req.code().trim().toUpperCase();
        String id = jdbc.queryForObject("""
                INSERT INTO rack (code, name, room, rated_power_kw, cooling_type, total_units, notes)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                RETURNING id::text
                """, String.class,
                code, req.name().trim(), req.room().trim(), req.ratedPowerKw(),
                req.coolingType() != null ? req.coolingType() : "AIR",
                req.totalUnits() != null ? req.totalUnits() : 42,
                req.notes());
        Map<String, Object> created = findRack(UUID.fromString(id)).orElseThrow();
        audit.record("RACK_CREATED", "RACK", id, code, null, created);
        return created;
    }

    @PatchMapping("/{id}")
    public Map<String, Object> update(@PathVariable UUID id, @Valid @RequestBody RackPatchRequest req) {
        Map<String, Object> before = findRack(id).orElseThrow(() -> ApiException.notFound("RACK_NOT_FOUND", "机柜不存在"));
        jdbc.update("""
                UPDATE rack
                SET name = COALESCE(?, name),
                    room = COALESCE(?, room),
                    rated_power_kw = COALESCE(?, rated_power_kw),
                    cooling_type = COALESCE(?, cooling_type),
                    total_units = COALESCE(?, total_units),
                    notes = COALESCE(?, notes),
                    updated_at = NOW()
                WHERE id = ? AND archived_at IS NULL
                """, req.name(), req.room(), req.ratedPowerKw(), req.coolingType(), req.totalUnits(), req.notes(), id);
        Map<String, Object> after = findRack(id).orElseThrow();
        audit.record("RACK_UPDATED", "RACK", id.toString(), (String) after.get("code"), before, after);
        return after;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> archive(@PathVariable UUID id) {
        Map<String, Object> before = findRack(id).orElseThrow(() -> ApiException.notFound("RACK_NOT_FOUND", "机柜不存在"));
        Integer activeDevices = jdbc.queryForObject(
                "SELECT count(*) FROM device WHERE rack_id = ? AND archived_at IS NULL", Integer.class, id);
        if (activeDevices != null && activeDevices > 0) {
            throw ApiException.conflict("RACK_HAS_DEVICES",
                    "机柜内仍绑定 " + activeDevices + " 台有效设备，请先迁移或归档设备",
                    Map.of("deviceCount", activeDevices));
        }
        jdbc.update("UPDATE rack SET archived_at = NOW(), updated_at = NOW() WHERE id = ?", id);
        audit.record("RACK_ARCHIVED", "RACK", id.toString(), (String) before.get("code"), before, Map.of("archived", true));
        return Map.of("ok", true);
    }

    @GetMapping("/{id}/devices")
    public List<Map<String, Object>> devices(@PathVariable UUID id) {
        findRack(id).orElseThrow(() -> ApiException.notFound("RACK_NOT_FOUND", "机柜不存在"));
        return jdbc.query("""
                SELECT d.id, d.name, d.unit_range, d.gpu_model, d.gpu_count, d.connectivity_status, d.health_status,
                       d.monitoring_status, MAX(tl.temperature_c) AS max_temp_c, SUM(tl.power_w) AS total_power_w,
                       COUNT(tl.gpu_id) AS reporting_gpus
                FROM device d
                LEFT JOIN telemetry_latest tl ON tl.device_id = d.id
                WHERE d.rack_id = ? AND d.archived_at IS NULL
                GROUP BY d.id
                ORDER BY d.name
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("name", rs.getString("name"));
            m.put("unitRange", rs.getString("unit_range"));
            m.put("gpuModel", rs.getString("gpu_model"));
            m.put("gpuCount", rs.getInt("gpu_count"));
            m.put("connectivityStatus", rs.getString("connectivity_status"));
            m.put("healthStatus", rs.getString("health_status"));
            m.put("monitoringStatus", rs.getString("monitoring_status"));
            Object maxTemp = rs.getObject("max_temp_c");
            long reportingGpus = rs.getLong("reporting_gpus");
            Object powerObj = rs.getObject("total_power_w");
            m.put("maxTempC", maxTemp != null ? Math.round(((Number) maxTemp).doubleValue() * 10.0) / 10.0 : null);
            m.put("totalPowerW", (reportingGpus > 0 && powerObj instanceof Number n) ? Math.round(n.doubleValue()) : null);
            return m;
        }, id);
    }

    private Optional<Map<String, Object>> findRack(UUID id) {
        List<Map<String, Object>> list = jdbc.query("""
                SELECT id, code, name, room, rated_power_kw, cooling_type, total_units, notes
                FROM rack WHERE id = ? AND archived_at IS NULL
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("code", rs.getString("code"));
            m.put("name", rs.getString("name"));
            m.put("room", rs.getString("room"));
            m.put("ratedPowerKw", rs.getBigDecimal("rated_power_kw").doubleValue());
            m.put("coolingType", rs.getString("cooling_type"));
            m.put("totalUnits", rs.getInt("total_units"));
            m.put("notes", rs.getString("notes"));
            return m;
        }, id);
        return list.stream().findFirst();
    }
}
