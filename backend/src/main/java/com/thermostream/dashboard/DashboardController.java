package com.thermostream.dashboard;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1/dashboard")
public class DashboardController {
    private final JdbcTemplate jdbc;

    public DashboardController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Live snapshot KPIs ONLY (never contaminated by historical time window).
     * Kafka Lag / P99 / Throughput belong on /pipeline/status, not here.
     */
    @GetMapping("/summary")
    public Map<String, Object> summary() {
        Map<String, Object> dev = jdbc.queryForMap("""
                SELECT
                    COUNT(*) AS total_devices,
                    COUNT(*) FILTER (WHERE connectivity_status = 'ONLINE') AS online_devices,
                    COUNT(*) FILTER (WHERE connectivity_status = 'OFFLINE') AS offline_devices,
                    COUNT(*) FILTER (WHERE monitoring_status = 'MAINTENANCE') AS maintenance_devices,
                    MAX(last_received_at) AS latest_received_at
                FROM device
                WHERE archived_at IS NULL
                """);

        Map<String, Object> telemetry = jdbc.queryForMap("""
                SELECT
                    AVG(tl.temperature_c) AS avg_temp_c,
                    MAX(tl.temperature_c) AS max_temp_c,
                    SUM(tl.power_w) AS total_gpu_power_w,
                    COUNT(*) AS reporting_gpus
                FROM telemetry_latest tl
                JOIN device d ON d.id = tl.device_id
                WHERE d.archived_at IS NULL AND d.connectivity_status = 'ONLINE'
                """);

        Map<String, Object> alarm = jdbc.queryForMap("""
                SELECT
                    COUNT(*) FILTER (WHERE cleared_at IS NULL) AS active_alarms,
                    COUNT(*) FILTER (WHERE cleared_at IS NULL AND severity = 'CRITICAL') AS critical_alarms,
                    COUNT(*) FILTER (WHERE cleared_at IS NULL AND rule_type = 'THERMAL_SLOPE') AS slope_warnings,
                    COUNT(*) FILTER (WHERE cleared_at IS NULL AND assignee_id IS NULL) AS unclaimed_alarms
                FROM alarm
                """);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("serverTime", System.currentTimeMillis());
        res.put("totalDevices", dev.get("total_devices"));
        res.put("onlineDevices", dev.get("online_devices"));
        res.put("offlineDevices", dev.get("offline_devices"));
        res.put("maintenanceDevices", dev.get("maintenance_devices"));
        Object latestRecv = dev.get("latest_received_at");
        res.put("latestDataAt", latestRecv instanceof Timestamp ts ? ts.getTime() : null);
        Object avgT = telemetry.get("avg_temp_c");
        Object maxT = telemetry.get("max_temp_c");
        long reportingGpus = telemetry.get("reporting_gpus") instanceof Number n ? n.longValue() : 0L;
        Object powerObj = telemetry.get("total_gpu_power_w");
        res.put("avgTempC", avgT instanceof Number n ? Math.round(n.doubleValue() * 10.0) / 10.0 : null);
        res.put("maxTempC", maxT instanceof Number n ? Math.round(n.doubleValue() * 10.0) / 10.0 : null);
        res.put("totalGpuPowerW", (reportingGpus > 0 && powerObj instanceof Number n) ? Math.round(n.doubleValue()) : null);
        res.put("reportingGpus", telemetry.get("reporting_gpus"));
        res.put("activeAlarms", alarm.get("active_alarms"));
        res.put("criticalAlarms", alarm.get("critical_alarms"));
        res.put("slopeWarnings", alarm.get("slope_warnings"));
        res.put("unclaimedAlarms", alarm.get("unclaimed_alarms"));
        return res;
    }

    @GetMapping("/trends")
    public Map<String, Object> trends(@RequestParam(defaultValue = "30") int minutes) {
        int safeMin = Math.min(1440, Math.max(5, minutes));
        long toMs = System.currentTimeMillis();
        long fromMs = toMs - safeMin * 60_000L;
        long bucketSec = Math.max(5L, (safeMin * 60L) / 120L);

        List<Map<String, Object>> points = jdbc.query("""
                SELECT
                    (floor(extract(epoch from sampled_at) / ?) * ?) AS bucket_epoch,
                    AVG(temperature_c) AS avg_temp,
                    MAX(temperature_c) AS max_temp,
                    MAX(slope_c_per_sec) AS max_slope
                FROM telemetry
                WHERE sampled_at >= ? AND sampled_at <= ?
                GROUP BY bucket_epoch
                ORDER BY bucket_epoch ASC
                """, (rs, rowNum) -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("ts", Math.round(rs.getDouble("bucket_epoch") * 1000.0));
            p.put("avgTempC", Math.round(rs.getDouble("avg_temp") * 10.0) / 10.0);
            p.put("maxTempC", Math.round(rs.getDouble("max_temp") * 10.0) / 10.0);
            Object s = rs.getObject("max_slope");
            p.put("maxSlope", s instanceof Number n ? Math.round(n.doubleValue() * 100.0) / 100.0 : null);
            return p;
        }, bucketSec, bucketSec, Timestamp.from(Instant.ofEpochMilli(fromMs)), Timestamp.from(Instant.ofEpochMilli(toMs)));

        return Map.of("minutes", safeMin, "intervalSec", bucketSec, "points", points);
    }

    @GetMapping("/rack-health")
    public List<Map<String, Object>> rackHealth() {
        List<Map<String, Object>> racks = jdbc.query("""
                SELECT r.id, r.code, r.name, r.room, r.rated_power_kw, r.cooling_type,
                       d.id AS device_id, d.name AS device_name, d.unit_range,
                       d.connectivity_status, d.health_status, d.monitoring_status,
                       MAX(tl.temperature_c) AS max_temp_c,
                       MAX(tl.slope_c_per_sec) AS max_slope,
                       COALESCE(SUM(tl.power_w), 0) AS gpu_power_w
                FROM rack r
                LEFT JOIN device d ON d.rack_id = r.id AND d.archived_at IS NULL
                LEFT JOIN telemetry_latest tl ON tl.device_id = d.id
                WHERE r.archived_at IS NULL
                GROUP BY r.id, d.id
                ORDER BY r.code, d.name
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rackId", rs.getString("id"));
            m.put("rackCode", rs.getString("code"));
            m.put("rackName", rs.getString("name"));
            m.put("room", rs.getString("room"));
            m.put("ratedPowerKw", rs.getBigDecimal("rated_power_kw").doubleValue());
            m.put("coolingType", rs.getString("cooling_type"));
            m.put("deviceId", rs.getString("device_id"));
            m.put("deviceName", rs.getString("device_name"));
            m.put("unitRange", rs.getString("unit_range"));
            m.put("connectivityStatus", rs.getString("connectivity_status"));
            m.put("healthStatus", rs.getString("health_status"));
            m.put("monitoringStatus", rs.getString("monitoring_status"));
            Object mt = rs.getObject("max_temp_c");
            Object ms = rs.getObject("max_slope");
            m.put("maxTempC", mt instanceof Number n ? Math.round(n.doubleValue() * 10.0) / 10.0 : null);
            m.put("maxSlope", ms instanceof Number n ? Math.round(n.doubleValue() * 100.0) / 100.0 : null);
            m.put("gpuPowerW", mt != null ? Math.round(rs.getDouble("gpu_power_w")) : null);
            return m;
        });

        Map<String, Map<String, Object>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> row : racks) {
            String rid = (String) row.get("rackId");
            Map<String, Object> rack = grouped.computeIfAbsent(rid, k -> {
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("id", rid);
                rm.put("code", row.get("rackCode"));
                rm.put("name", row.get("rackName"));
                rm.put("room", row.get("room"));
                rm.put("ratedPowerKw", row.get("ratedPowerKw"));
                rm.put("coolingType", row.get("coolingType"));
                rm.put("devices", new ArrayList<Map<String, Object>>());
                return rm;
            });
            if (row.get("deviceId") != null) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> list = (List<Map<String, Object>>) rack.get("devices");
                Map<String, Object> devMap = new LinkedHashMap<>();
                devMap.put("id", row.get("deviceId"));
                devMap.put("name", row.get("deviceName"));
                devMap.put("connectivityStatus", row.get("connectivityStatus"));
                devMap.put("healthStatus", row.get("healthStatus"));
                devMap.put("monitoringStatus", row.get("monitoringStatus"));
                devMap.put("maxTempC", row.get("maxTempC"));
                devMap.put("maxSlope", row.get("maxSlope"));
                list.add(devMap);
            }
        }
        return new ArrayList<>(grouped.values());
    }
}
