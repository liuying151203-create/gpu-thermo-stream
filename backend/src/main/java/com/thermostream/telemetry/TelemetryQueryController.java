package com.thermostream.telemetry;

import com.thermostream.common.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1/devices/{deviceId}/telemetry")
public class TelemetryQueryController {
    private static final long MAX_HISTORY_RANGE_MS = 30L * 24 * 60 * 60 * 1000L;
    private static final int MIN_MAX_POINTS = 1;
    private static final int MAX_MAX_POINTS = 1000;

    private final JdbcTemplate jdbc;

    public TelemetryQueryController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/latest")
    public List<Map<String, Object>> latest(@PathVariable UUID deviceId) {
        return jdbc.query("""
                SELECT g.id AS gpu_id, g.gpu_uuid, g.gpu_index, g.model,
                       tl.sampled_at, tl.received_at, tl.temperature_c, tl.power_w,
                       tl.memory_used_pct, tl.fan_rpm, tl.slope_c_per_sec, tl.sequence_no
                FROM gpu_card g
                JOIN device d ON d.id = g.device_id
                LEFT JOIN telemetry_latest tl ON tl.gpu_id = g.id
                WHERE g.device_id = ? AND d.archived_at IS NULL
                ORDER BY g.gpu_index ASC
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("gpuId", rs.getString("gpu_id"));
            m.put("gpuUuid", rs.getString("gpu_uuid"));
            m.put("gpuIndex", rs.getInt("gpu_index"));
            m.put("model", rs.getString("model"));
            Timestamp sampled = rs.getTimestamp("sampled_at");
            Timestamp received = rs.getTimestamp("received_at");
            m.put("sampledAt", sampled != null ? sampled.getTime() : null);
            m.put("receivedAt", received != null ? received.getTime() : null);
            m.put("temperatureC", roundOrNull(rs.getObject("temperature_c"), 1));
            m.put("powerW", roundOrNull(rs.getObject("power_w"), 1));
            m.put("memoryUsedPct", roundOrNull(rs.getObject("memory_used_pct"), 1));
            m.put("fanRpm", rs.getObject("fan_rpm"));
            m.put("slopeCPerSec", roundOrNull(rs.getObject("slope_c_per_sec"), 3));
            m.put("sequenceNo", rs.getObject("sequence_no"));
            return m;
        }, deviceId);
    }

    /**
     * Downsampled MIN_MAX_AVG history so short thermal spikes are NEVER lost in wide windows.
     */
    @GetMapping("/history")
    public Map<String, Object> history(
            @PathVariable UUID deviceId,
            @RequestParam(required = false) UUID gpuId,
            @RequestParam(required = false) Long from,
            @RequestParam(required = false) Long to,
            @RequestParam(defaultValue = "240") int maxPoints
    ) {
        long toMs = to != null ? to : System.currentTimeMillis();
        long fromMs = from != null ? from : toMs - 30 * 60 * 1000L;
        if (fromMs <= 0 || toMs <= 0) {
            throw ApiException.badRequest("INVALID_RANGE", "时间范围必须为正整数毫秒时间戳");
        }
        if (toMs <= fromMs) {
            throw ApiException.badRequest("INVALID_RANGE", "结束时间必须大于开始时间");
        }
        long spanMs = toMs - fromMs;
        if (spanMs > MAX_HISTORY_RANGE_MS) {
            throw ApiException.badRequest("RANGE_TOO_LARGE", "单次历史查询时间跨度不能超过 30 天");
        }
        if (maxPoints < MIN_MAX_POINTS || maxPoints > MAX_MAX_POINTS) {
            throw ApiException.badRequest("INVALID_MAX_POINTS", "maxPoints 必须在 1 到 1000 之间");
        }
        long bucketMs = Math.max(1000L, (long) Math.ceil((double) spanMs / maxPoints));
        double bucketSec = bucketMs / 1000.0;

        String gpuFilter = gpuId != null ? " AND gpu_id = ?" : "";
        List<Object> params = new ArrayList<>();
        params.add(bucketSec);
        params.add(bucketSec);
        params.add(deviceId);
        params.add(Timestamp.from(Instant.ofEpochMilli(fromMs)));
        params.add(Timestamp.from(Instant.ofEpochMilli(toMs)));
        if (gpuId != null) params.add(gpuId);

        List<Map<String, Object>> points = jdbc.query("""
                SELECT
                    (floor(extract(epoch from sampled_at) / ?) * ?) AS bucket_epoch,
                    MIN(temperature_c) AS temp_min,
                    MAX(temperature_c) AS temp_max,
                    AVG(temperature_c) AS temp_avg,
                    MAX(slope_c_per_sec) AS slope_max,
                    AVG(slope_c_per_sec) AS slope_avg,
                    AVG(power_w) AS power_avg,
                    AVG(memory_used_pct) AS mem_avg,
                    COUNT(*) AS samples
                FROM telemetry
                WHERE device_id = ? AND sampled_at >= ? AND sampled_at <= ?
                """ + gpuFilter + " " + """
                GROUP BY bucket_epoch
                ORDER BY bucket_epoch ASC
                """, (rs, rowNum) -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("ts", Math.round(rs.getDouble("bucket_epoch") * 1000.0));
            p.put("tempMin", round1(rs.getDouble("temp_min")));
            p.put("tempMax", round1(rs.getDouble("temp_max")));
            p.put("tempAvg", round1(rs.getDouble("temp_avg")));
            Object sMax = rs.getObject("slope_max");
            Object sAvg = rs.getObject("slope_avg");
            p.put("slopeMax", sMax != null ? round3(((Number) sMax).doubleValue()) : null);
            p.put("slopeAvg", sAvg != null ? round3(((Number) sAvg).doubleValue()) : null);
            p.put("powerAvg", round1(rs.getDouble("power_avg")));
            Object mAvg = rs.getObject("mem_avg");
            p.put("memoryAvg", mAvg != null ? round1(((Number) mAvg).doubleValue()) : null);
            p.put("samples", rs.getLong("samples"));
            return p;
        }, params.toArray());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("deviceId", deviceId.toString());
        res.put("gpuId", gpuId != null ? gpuId.toString() : null);
        res.put("from", fromMs);
        res.put("to", toMs);
        res.put("intervalMs", bucketMs);
        res.put("aggregation", "MIN_MAX_AVG");
        res.put("points", points);
        return res;
    }

    private Double roundOrNull(Object o, int scale) {
        if (!(o instanceof Number n)) return null;
        double f = Math.pow(10, scale);
        return Math.round(n.doubleValue() * f) / f;
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
