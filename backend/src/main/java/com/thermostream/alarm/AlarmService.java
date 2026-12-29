package com.thermostream.alarm;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.audit.AuditService;
import com.thermostream.common.ApiException;
import com.thermostream.common.AppUserPrincipal;
import com.thermostream.common.PageResponse;
import com.thermostream.common.SecurityUtils;
import com.thermostream.pipeline.PipelineMetricsService;
import com.thermostream.rule.AlarmRuleService;
import com.thermostream.ws.StreamWebSocketHandler;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.*;

@Service
public class AlarmService {
    private static final int MAX_EXPORT_ROWS = 10_000;
    private static final long LEAD_TIME_LOOKBACK_MS = 10 * 60 * 1000L;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AuditService audit;
    private final StreamWebSocketHandler ws;
    private final PipelineMetricsService metrics;

    public AlarmService(JdbcTemplate jdbc, ObjectMapper objectMapper, AuditService audit,
                        StreamWebSocketHandler ws, PipelineMetricsService metrics) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.ws = ws;
        this.metrics = metrics;
    }

    /**
     * Upsert active alarm by stable fingerprint.
     * IMPORTANT: peak/occurrence updates NEVER increment action_version, so concurrent operator claims don't falsely conflict!
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void triggerOrUpdate(
            String fingerprint, UUID deviceId, UUID gpuId, String deviceName, String rackCode, String gpuLabel,
            AlarmRuleService.ResolvedRule rule, String title, Double currentTemp, Double currentSlope,
            boolean suppressed, long sampledAtMs, String bootId
    ) {
        // Strict device -> alarm lock order across all AlarmService write paths
        jdbc.queryForList("SELECT id FROM device WHERE id = ? FOR UPDATE", UUID.class, deviceId);

        List<Map<String, Object>> existing = jdbc.query("""
                SELECT id, peak_temp_c, peak_slope, occurrence_count, boot_id_snapshot
                FROM alarm
                WHERE fingerprint = ? AND cleared_at IS NULL
                FOR UPDATE
                """, (rs, rowNum) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", rs.getString("id"));
            Object pt = rs.getObject("peak_temp_c");
            Object ps = rs.getObject("peak_slope");
            m.put("peakTemp", pt instanceof Number n ? n.doubleValue() : null);
            m.put("peakSlope", ps instanceof Number n ? n.doubleValue() : null);
            m.put("count", rs.getLong("occurrence_count"));
            m.put("bootIdSnapshot", rs.getString("boot_id_snapshot"));
            return m;
        }, fingerprint);

        Timestamp sampleTs = Timestamp.from(Instant.ofEpochMilli(sampledAtMs));

        if (!existing.isEmpty()) {
            UUID alarmId = UUID.fromString((String) existing.get(0).get("id"));
            Double existingPeakTemp = (Double) existing.get(0).get("peakTemp");
            Double existingPeakSlope = (Double) existing.get(0).get("peakSlope");
            Double newPeakTemp = maxNullable(existingPeakTemp, currentTemp);
            Double newPeakSlope = maxNullable(existingPeakSlope, currentSlope);

            int merged = jdbc.update("""
                    UPDATE alarm
                    SET last_triggered_at = GREATEST(last_triggered_at, ?),
                        occurrence_count = occurrence_count + 1,
                        peak_temp_c = ?,
                        peak_slope = ?,
                        suppressed = ?,
                        updated_at = NOW()
                    WHERE id = ? AND cleared_at IS NULL
                    """,
                    sampleTs,
                    new SqlParameterValue(Types.REAL, newPeakTemp),
                    new SqlParameterValue(Types.REAL, newPeakSlope),
                    suppressed,
                    alarmId
            );

            if (merged > 0) {
                maybeEnqueueRepeatReminder(alarmId, rule, suppressed, deviceName, gpuLabel, title, currentTemp, currentSlope);
                afterCommit(() -> metrics.alarmsMerged.incrementAndGet());
            }
            return;
        }

        UUID alarmId = UUID.randomUUID();
        String ruleCfgJson = toJson(rule.config());
        int insertedRows = jdbc.update("""
                INSERT INTO alarm (
                    id, fingerprint, device_id, gpu_id, rule_id, rule_type, severity, title,
                    device_name_snapshot, rack_code_snapshot, gpu_label_snapshot,
                    rule_name_snapshot, rule_version_snapshot, rule_config_snapshot,
                    boot_id_snapshot,
                    started_at, last_triggered_at, occurrence_count,
                    trigger_temp_c, peak_temp_c, trigger_slope, peak_slope, suppressed
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, 1, ?, ?, ?, ?, ?)
                ON CONFLICT (fingerprint) WHERE cleared_at IS NULL DO NOTHING
                """,
                alarmId, fingerprint, deviceId, gpuId, rule.id(), rule.ruleType(), rule.severity(), title,
                deviceName, rackCode, gpuLabel,
                rule.name(), rule.version(), ruleCfgJson,
                new SqlParameterValue(Types.VARCHAR, bootId),
                sampleTs, sampleTs,
                new SqlParameterValue(Types.REAL, currentTemp),
                new SqlParameterValue(Types.REAL, currentTemp),
                new SqlParameterValue(Types.REAL, currentSlope),
                new SqlParameterValue(Types.REAL, currentSlope),
                suppressed
        );

        if (insertedRows == 0) {
            afterCommit(() -> metrics.alarmsMerged.incrementAndGet());
            return;
        }

        Map<String, Object> triggerMeta = new LinkedHashMap<>();
        triggerMeta.put("tempC", currentTemp);
        triggerMeta.put("slope", currentSlope);
        if (bootId != null) {
            triggerMeta.put("bootId", bootId);
        }
        addEvent(alarmId, "TRIGGERED", null, rule.name(),
                String.format("规则 [%s v%d] 触发告警：%s", rule.name(), rule.version(), title),
                triggerMeta);

        Map<String, Object> linkedSlopeAlarm = null;
        // If HIGH_TEMPERATURE fired on a GPU, match any recent THERMAL_SLOPE alarm on the same GPU & boot cycle
        // to compute REAL leadTimeSec = static_start - slope_start (never fabricated!)
        if ("HIGH_TEMPERATURE".equals(rule.ruleType()) && gpuId != null) {
            Timestamp lookbackTs = Timestamp.from(Instant.ofEpochMilli(sampledAtMs - LEAD_TIME_LOOKBACK_MS));
            List<Map<String, Object>> slopeAlarms = bootId != null
                    ? jdbc.query("""
                            SELECT id, started_at
                            FROM alarm
                            WHERE gpu_id = ?
                              AND rule_type = 'THERMAL_SLOPE'
                              AND related_alarm_id IS NULL
                              AND started_at < ?
                              AND started_at >= ?
                              AND boot_id_snapshot = ?
                            ORDER BY started_at DESC
                            LIMIT 1
                            """, (rs, rowNum) -> {
                        Map<String, Object> m = new HashMap<>();
                        m.put("id", rs.getString("id"));
                        m.put("startedAt", rs.getTimestamp("started_at").getTime());
                        return m;
                    }, gpuId, sampleTs, lookbackTs, bootId)
                    : jdbc.query("""
                            SELECT id, started_at
                            FROM alarm
                            WHERE gpu_id = ?
                              AND rule_type = 'THERMAL_SLOPE'
                              AND related_alarm_id IS NULL
                              AND started_at < ?
                              AND started_at >= ?
                              AND boot_id_snapshot IS NULL
                            ORDER BY started_at DESC
                            LIMIT 1
                            """, (rs, rowNum) -> {
                        Map<String, Object> m = new HashMap<>();
                        m.put("id", rs.getString("id"));
                        m.put("startedAt", rs.getTimestamp("started_at").getTime());
                        return m;
                    }, gpuId, sampleTs, lookbackTs);

            if (!slopeAlarms.isEmpty()) {
                UUID slopeAlarmId = UUID.fromString((String) slopeAlarms.get(0).get("id"));
                long slopeStartedMs = ((Number) slopeAlarms.get(0).get("startedAt")).longValue();
                int leadSec = (int) Math.max(1L, Math.round((sampledAtMs - slopeStartedMs) / 1000.0));
                int linked = jdbc.update("""
                        UPDATE alarm
                        SET related_alarm_id = ?, lead_time_sec = ?, updated_at = NOW()
                        WHERE id = ? AND related_alarm_id IS NULL
                        """, alarmId, leadSec, slopeAlarmId);
                if (linked > 0) {
                    Map<String, Object> linkMeta = new LinkedHashMap<>();
                    linkMeta.put("relatedAlarmId", alarmId.toString());
                    linkMeta.put("leadTimeSec", leadSec);
                    addEvent(slopeAlarmId, "LINKED_STATIC_ALARM", null, "规则引擎",
                            String.format("该 GPU 随后在 %d 秒后触及静态高温阈值，已关联真实提前预警时长。", leadSec),
                            linkMeta);
                    linkedSlopeAlarm = getAlarm(slopeAlarmId).orElse(null);
                }
            }
        }

        syncDeviceHealthFromActiveAlarms(deviceId);

        Map<String, Object> notifyPayload = new LinkedHashMap<>();
        notifyPayload.put("alarmId", alarmId.toString());
        notifyPayload.put("event", "TRIGGERED");
        notifyPayload.put("deviceName", deviceName);
        notifyPayload.put("gpu", gpuLabel != null ? gpuLabel : "-");
        notifyPayload.put("severity", rule.severity());
        notifyPayload.put("title", title);
        notifyPayload.put("tempC", currentTemp);
        notifyPayload.put("slopeCPerSec", currentSlope);
        notifyPayload.put("suppressed", suppressed);
        enqueueNotification(alarmId, rule, "TRIGGERED", suppressed, notifyPayload);

        Map<String, Object> createdAlarm = getAlarm(alarmId).orElse(null);
        Map<String, Object> updatedSlopeAlarm = linkedSlopeAlarm;
        afterCommit(() -> {
            metrics.alarmsCreated.incrementAndGet();
            if (createdAlarm != null) {
                ws.broadcastChannel("ALARMS", "ALARM_CREATED", createdAlarm);
            }
            if (updatedSlopeAlarm != null) {
                ws.broadcastChannel("ALARMS", "ALARM_UPDATED", updatedSlopeAlarm);
            }
        });
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void triggerOrUpdate(
            String fingerprint, UUID deviceId, UUID gpuId, String deviceName, String rackCode, String gpuLabel,
            AlarmRuleService.ResolvedRule rule, String title, Double currentTemp, Double currentSlope,
            boolean suppressed, long sampledAtMs
    ) {
        triggerOrUpdate(fingerprint, deviceId, gpuId, deviceName, rackCode, gpuLabel,
                rule, title, currentTemp, currentSlope, suppressed, sampledAtMs, null);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void autoClear(String fingerprint, String reason, String note) {
        jdbc.queryForList("""
                SELECT id FROM device
                WHERE id IN (SELECT device_id FROM alarm WHERE fingerprint = ? AND cleared_at IS NULL)
                ORDER BY id FOR UPDATE
                """, UUID.class, fingerprint);

        List<Map<String, Object>> cleared = jdbc.query("""
                UPDATE alarm
                SET cleared_at = NOW(), clear_reason = ?, action_version = action_version + 1, updated_at = NOW()
                WHERE fingerprint = ? AND cleared_at IS NULL
                RETURNING id::text, device_id::text, rule_id::text, severity, suppressed, device_name_snapshot
                """, (rs, rowNum) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", rs.getString("id"));
            m.put("deviceId", rs.getString("device_id"));
            m.put("ruleId", rs.getString("rule_id"));
            m.put("severity", rs.getString("severity"));
            m.put("suppressed", rs.getBoolean("suppressed"));
            m.put("deviceName", rs.getString("device_name_snapshot"));
            return m;
        }, reason, fingerprint);

        if (cleared.isEmpty()) {
            return;
        }

        Set<UUID> affectedDevices = new LinkedHashSet<>();
        List<Map<String, Object>> clearedDtos = new ArrayList<>();

        for (Map<String, Object> row : cleared) {
            UUID alarmId = UUID.fromString((String) row.get("id"));
            UUID deviceId = UUID.fromString((String) row.get("deviceId"));
            affectedDevices.add(deviceId);

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("reason", reason);
            addEvent(alarmId, "AUTO_CLEARED", null, "规则引擎", note, meta);

            enqueueRecoveryNotification(alarmId, row, reason);
        }

        for (UUID deviceId : affectedDevices) {
            syncDeviceHealthFromActiveAlarms(deviceId);
        }

        for (Map<String, Object> row : cleared) {
            UUID alarmId = UUID.fromString((String) row.get("id"));
            getAlarm(alarmId).ifPresent(clearedDtos::add);
        }

        int recoveredCount = cleared.size();
        afterCommit(() -> {
            metrics.alarmsRecovered.addAndGet(recoveredCount);
            for (Map<String, Object> dto : clearedDtos) {
                ws.broadcastChannel("ALARMS", "ALARM_CLEARED", dto);
            }
        });
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public int clearAlarmsForRule(UUID ruleId, String reason, String note) {
        jdbc.queryForList("""
                SELECT id FROM device
                WHERE id IN (SELECT DISTINCT device_id FROM alarm WHERE rule_id = ? AND cleared_at IS NULL)
                ORDER BY id FOR UPDATE
                """, UUID.class, ruleId);

        List<Map<String, Object>> cleared = jdbc.query("""
                UPDATE alarm
                SET cleared_at = NOW(), clear_reason = ?, action_version = action_version + 1, updated_at = NOW()
                WHERE rule_id = ? AND cleared_at IS NULL
                RETURNING id::text, device_id::text
                """, (rs, rowNum) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", rs.getString("id"));
            m.put("deviceId", rs.getString("device_id"));
            return m;
        }, reason, ruleId);

        return finalizeBulkClear(cleared, reason, note);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public int clearAlarmsForDevice(UUID deviceId, String reason, String note) {
        jdbc.queryForList("SELECT id FROM device WHERE id = ? FOR UPDATE", UUID.class, deviceId);

        List<Map<String, Object>> cleared = jdbc.query("""
                UPDATE alarm
                SET cleared_at = NOW(), clear_reason = ?, action_version = action_version + 1, updated_at = NOW()
                WHERE device_id = ? AND cleared_at IS NULL
                RETURNING id::text, device_id::text
                """, (rs, rowNum) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", rs.getString("id"));
            m.put("deviceId", rs.getString("device_id"));
            return m;
        }, reason, deviceId);

        int count = finalizeBulkClear(cleared, reason, note);
        if (count == 0) {
            // Ensure device health still reflects DISABLED/archived or current active alarms
            syncDeviceHealthFromActiveAlarms(deviceId);
        }
        return count;
    }

    private int finalizeBulkClear(List<Map<String, Object>> cleared, String reason, String note) {
        if (cleared.isEmpty()) {
            return 0;
        }
        Optional<AppUserPrincipal> actor = SecurityUtils.currentUserOptional();
        UUID actorId = actor.map(AppUserPrincipal::getId).orElse(null);
        String actorName = actor.map(AppUserPrincipal::getDisplayName).orElse("系统");

        Set<UUID> affectedDevices = new LinkedHashSet<>();
        List<Map<String, Object>> clearedDtos = new ArrayList<>();

        for (Map<String, Object> row : cleared) {
            UUID alarmId = UUID.fromString((String) row.get("id"));
            UUID deviceId = UUID.fromString((String) row.get("deviceId"));
            affectedDevices.add(deviceId);

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("reason", reason);
            addEvent(alarmId, reason, actorId, actorName, note, meta);
        }

        for (UUID deviceId : affectedDevices) {
            syncDeviceHealthFromActiveAlarms(deviceId);
        }

        for (Map<String, Object> row : cleared) {
            UUID alarmId = UUID.fromString((String) row.get("id"));
            getAlarm(alarmId).ifPresent(clearedDtos::add);
        }

        afterCommit(() -> {
            for (Map<String, Object> dto : clearedDtos) {
                ws.broadcastChannel("ALARMS", "ALARM_CLEARED", dto);
            }
        });
        return cleared.size();
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public String syncDeviceHealthFromActiveAlarms(UUID deviceId) {
        List<String> severities = jdbc.queryForList("""
                SELECT severity FROM alarm WHERE device_id = ? AND cleared_at IS NULL
                """, String.class, deviceId);

        String health;
        if (severities.contains("CRITICAL")) {
            health = "CRITICAL";
        } else if (severities.contains("MAJOR") || severities.contains("MINOR") || severities.contains("WARNING")) {
            health = "WARNING";
        } else if (severities.contains("INDETERMINATE")) {
            health = "UNKNOWN";
        } else {
            List<String> statuses = jdbc.queryForList(
                    "SELECT monitoring_status FROM device WHERE id = ?", String.class, deviceId);
            String monStatus = statuses.isEmpty() ? null : statuses.get(0);
            health = "DISABLED".equals(monStatus) ? "UNKNOWN" : "NORMAL";
        }

        jdbc.update("UPDATE device SET health_status = ?, updated_at = NOW() WHERE id = ?", health, deviceId);
        return health;
    }

    public PageResponse<Map<String, Object>> list(String q, String severity, String status, UUID deviceId,
                                                  UUID assigneeId, Boolean activeOnly, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, size));
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        appendFilters(where, params, q, severity, status, deviceId, assigneeId, activeOnly);

        Long total = jdbc.queryForObject(
                "SELECT count(*) FROM alarm a LEFT JOIN app_user u ON u.id = a.assignee_id" + where,
                Long.class, params.toArray());
        params.add(safeSize);
        params.add((safePage - 1) * safeSize);

        List<Map<String, Object>> items = jdbc.query(alarmSelectSql() + where + " " + """
                ORDER BY (CASE WHEN a.cleared_at IS NULL THEN 0 ELSE 1 END),
                         CASE a.severity WHEN 'CRITICAL' THEN 0 WHEN 'MAJOR' THEN 1 WHEN 'MINOR' THEN 2 WHEN 'WARNING' THEN 3 ELSE 4 END,
                         a.started_at DESC
                LIMIT ? OFFSET ?
                """, (rs, rowNum) -> mapAlarm(rs), params.toArray());

        return new PageResponse<>(items, total != null ? total : 0, safePage, safeSize);
    }

    public List<Map<String, Object>> exportRows(String q, String severity, String status, UUID deviceId) {
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        appendFilters(where, params, q, severity, status, deviceId, null, false);
        params.add(MAX_EXPORT_ROWS);

        return jdbc.query(alarmSelectSql() + where + " " + """
                ORDER BY (CASE WHEN a.cleared_at IS NULL THEN 0 ELSE 1 END),
                         CASE a.severity WHEN 'CRITICAL' THEN 0 WHEN 'MAJOR' THEN 1 WHEN 'MINOR' THEN 2 WHEN 'WARNING' THEN 3 ELSE 4 END,
                         a.started_at DESC
                LIMIT ?
                """, (rs, rowNum) -> mapAlarm(rs), params.toArray());
    }

    private void appendFilters(StringBuilder where, List<Object> params, String q, String severity,
                               String status, UUID deviceId, UUID assigneeId, Boolean activeOnly) {
        if (deviceId != null) {
            where.append(" AND a.device_id = ?");
            params.add(deviceId);
        }
        if (assigneeId != null) {
            where.append(" AND a.assignee_id = ?");
            params.add(assigneeId);
        }
        if (severity != null && !severity.isBlank()) {
            where.append(" AND a.severity = ?");
            params.add(severity.trim());
        }
        if (Boolean.TRUE.equals(activeOnly)) {
            where.append(" AND a.cleared_at IS NULL");
        }
        if (status != null && !status.isBlank()) {
            switch (status.trim()) {
                case "ACTIVE" -> where.append(" AND a.cleared_at IS NULL");
                case "CLEARED" -> where.append(" AND a.cleared_at IS NOT NULL");
                case "UNACK" -> where.append(" AND a.ack_at IS NULL");
                case "ACTIVE_UNACK" -> where.append(" AND a.cleared_at IS NULL AND a.ack_at IS NULL");
                case "ACTIVE_ACK" -> where.append(" AND a.cleared_at IS NULL AND a.ack_at IS NOT NULL");
                case "CLEARED_UNACK" -> where.append(" AND a.cleared_at IS NOT NULL AND a.ack_at IS NULL");
                case "CLEARED_ACK" -> where.append(" AND a.cleared_at IS NOT NULL AND a.ack_at IS NOT NULL");
            }
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (LOWER(a.device_name_snapshot) LIKE ? OR LOWER(a.title) LIKE ? OR LOWER(COALESCE(a.rack_code_snapshot,'')) LIKE ? OR LOWER(COALESCE(u.display_name,'')) LIKE ?)");
            String like = "%" + q.trim().toLowerCase() + "%";
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
        }
    }

    public Optional<Map<String, Object>> getAlarm(UUID id) {
        List<Map<String, Object>> list = jdbc.query(alarmSelectSql() + " WHERE a.id = ?", (rs, rowNum) -> mapAlarm(rs), id);
        return list.stream().findFirst();
    }

    public List<Map<String, Object>> getEvents(UUID alarmId) {
        return jdbc.query("""
                SELECT id, event_type, actor_name, message, metadata_json::text, created_at
                FROM alarm_event WHERE alarm_id = ? ORDER BY created_at ASC
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("eventType", rs.getString("event_type"));
            m.put("actorName", rs.getString("actor_name"));
            m.put("message", rs.getString("message"));
            m.put("metadata", parseJson(rs.getString("metadata_json")));
            m.put("createdAt", rs.getTimestamp("created_at").getTime());
            return m;
        }, alarmId);
    }

    /**
     * Telemetry curve in [startedAt - 5m, min(clearedAt + 5m, startedAt + 24h)], bucketed into <= 600 points.
     * For device-wide alarms (gpuId == null), first aggregates per sampled_at across GPUs before bucketing.
     */
    public Map<String, Object> getAlarmCurve(UUID alarmId) {
        Map<String, Object> alarm = getAlarm(alarmId).orElseThrow(() -> ApiException.notFound("ALARM_NOT_FOUND", "告警不存在"));
        UUID deviceId = UUID.fromString((String) alarm.get("deviceId"));
        String gpuIdStr = (String) alarm.get("gpuId");
        long startMs = ((Number) alarm.get("startedAt")).longValue();
        Long clearedMs = alarm.get("clearedAt") instanceof Number n ? n.longValue() : null;

        long fromMs = startMs - 5 * 60 * 1000L;
        long endCandidateMs = (clearedMs != null ? clearedMs : System.currentTimeMillis()) + 5 * 60 * 1000L;
        long toMs = Math.max(fromMs + 1000L, Math.min(endCandidateMs, startMs + 24L * 60 * 60 * 1000L));

        long spanMs = toMs - fromMs;
        long bucketMs = Math.max(1000L, (long) Math.ceil((double) spanMs / 599.0));
        double bucketSec = bucketMs / 1000.0;

        Timestamp fromTs = Timestamp.from(Instant.ofEpochMilli(fromMs));
        Timestamp toTs = Timestamp.from(Instant.ofEpochMilli(toMs));

        List<Map<String, Object>> points;
        if (gpuIdStr != null) {
            points = jdbc.query("""
                    SELECT
                        (floor(extract(epoch from sampled_at) / ?) * ?) AS bucket_epoch,
                        AVG(temperature_c) AS avg_temp,
                        MAX(slope_c_per_sec) AS max_slope,
                        AVG(power_w) AS avg_power
                    FROM telemetry
                    WHERE device_id = ? AND gpu_id = ? AND sampled_at >= ? AND sampled_at <= ?
                    GROUP BY bucket_epoch
                    ORDER BY bucket_epoch ASC
                    LIMIT 600
                    """, (rs, rowNum) -> mapCurvePoint(rs),
                    bucketSec, bucketSec, deviceId, UUID.fromString(gpuIdStr), fromTs, toTs);
        } else {
            points = jdbc.query("""
                    WITH per_sample AS (
                        SELECT sampled_at,
                               AVG(temperature_c) AS dev_temp,
                               MAX(slope_c_per_sec) AS dev_slope,
                               SUM(power_w) AS dev_power
                        FROM telemetry
                        WHERE device_id = ? AND sampled_at >= ? AND sampled_at <= ?
                        GROUP BY sampled_at
                    )
                    SELECT
                        (floor(extract(epoch from sampled_at) / ?) * ?) AS bucket_epoch,
                        AVG(dev_temp) AS avg_temp,
                        MAX(dev_slope) AS max_slope,
                        AVG(dev_power) AS avg_power
                    FROM per_sample
                    GROUP BY bucket_epoch
                    ORDER BY bucket_epoch ASC
                    LIMIT 600
                    """, (rs, rowNum) -> mapCurvePoint(rs),
                    deviceId, fromTs, toTs, bucketSec, bucketSec);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("alarmId", alarmId.toString());
        res.put("startedAt", startMs);
        res.put("clearedAt", clearedMs);
        res.put("peakTempC", alarm.get("peakTempC"));
        res.put("ruleConfig", alarm.get("ruleConfigSnapshot"));
        res.put("ruleType", alarm.get("ruleType"));
        res.put("points", points);
        return res;
    }

    private Map<String, Object> mapCurvePoint(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("ts", Math.round(rs.getDouble("bucket_epoch") * 1000.0));
        Object avgTemp = rs.getObject("avg_temp");
        Object maxSlope = rs.getObject("max_slope");
        Object avgPower = rs.getObject("avg_power");
        p.put("temperatureC", avgTemp instanceof Number n ? round1(n.doubleValue()) : null);
        p.put("slopeCPerSec", maxSlope instanceof Number n ? round3(n.doubleValue()) : null);
        p.put("powerW", avgPower instanceof Number n ? round1(n.doubleValue()) : null);
        return p;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public Map<String, Object> claim(UUID alarmId, long expectedVersion) {
        AppUserPrincipal user = SecurityUtils.currentUser();
        lockParentDeviceForAlarm(alarmId);
        int updated = jdbc.update("""
                UPDATE alarm
                SET assignee_id = ?, assigned_at = NOW(), action_version = action_version + 1, updated_at = NOW()
                WHERE id = ? AND assignee_id IS NULL AND cleared_at IS NULL AND action_version = ?
                """, user.getId(), alarmId, expectedVersion);

        if (updated == 0) {
            Map<String, Object> latest = getAlarm(alarmId).orElseThrow(() -> ApiException.notFound("ALARM_NOT_FOUND", "告警不存在"));
            String code = latest.get("assigneeId") != null ? "ALARM_ALREADY_CLAIMED"
                    : latest.get("clearedAt") != null ? "ALARM_ALREADY_CLEARED" : "VERSION_CONFLICT";
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("currentVersion", latest.get("actionVersion"));
            details.put("assigneeName", latest.get("assigneeName") != null ? latest.get("assigneeName") : "");
            throw ApiException.conflict(code, "告警认领冲突：已被其他人员认领或版本已变化", details);
        }
        Map<String, Object> claimMeta = new LinkedHashMap<>();
        claimMeta.put("newVersion", expectedVersion + 1);
        addEvent(alarmId, "CLAIMED", user.getId(), user.getDisplayName(),
                user.getDisplayName() + " 认领了该告警", claimMeta);
        audit.record("ALARM_CLAIMED", "ALARM", alarmId.toString(), alarmId.toString(),
                Map.of("actionVersion", expectedVersion),
                Map.of("assignee", user.getDisplayName(), "actionVersion", expectedVersion + 1));
        Map<String, Object> after = getAlarm(alarmId).orElseThrow();
        afterCommit(() -> ws.broadcastChannel("ALARMS", "ALARM_UPDATED", after));
        return after;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public Map<String, Object> assign(UUID alarmId, UUID assigneeId, long expectedVersion) {
        AppUserPrincipal user = SecurityUtils.currentUser();
        List<String> targets = jdbc.queryForList("""
                SELECT display_name FROM app_user
                WHERE id = ? AND enabled = TRUE AND role IN ('ADMIN', 'OPERATOR')
                """, String.class, assigneeId);
        if (targets.isEmpty()) {
            throw ApiException.badRequest("INVALID_ASSIGNEE", "目标处理人不存在、已禁用或无告警处理权限");
        }
        String targetName = targets.get(0);
        lockParentDeviceForAlarm(alarmId);

        int updated = jdbc.update("""
                UPDATE alarm
                SET assignee_id = ?, assigned_at = NOW(), action_version = action_version + 1, updated_at = NOW()
                WHERE id = ? AND cleared_at IS NULL AND action_version = ?
                """, assigneeId, alarmId, expectedVersion);
        if (updated == 0) {
            Map<String, Object> latest = getAlarm(alarmId).orElseThrow(() -> ApiException.notFound("ALARM_NOT_FOUND", "告警不存在"));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("currentVersion", latest.get("actionVersion"));
            throw ApiException.conflict("VERSION_CONFLICT", "转派失败：告警状态已变化", details);
        }
        addEvent(alarmId, "ASSIGNED", user.getId(), user.getDisplayName(),
                String.format("%s 将告警指派给 %s", user.getDisplayName(), targetName), null);
        audit.record("ALARM_ASSIGNED", "ALARM", alarmId.toString(), targetName, null, Map.of("assigneeId", assigneeId.toString()));
        Map<String, Object> after = getAlarm(alarmId).orElseThrow();
        afterCommit(() -> ws.broadcastChannel("ALARMS", "ALARM_UPDATED", after));
        return after;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public Map<String, Object> acknowledge(UUID alarmId, long expectedVersion) {
        AppUserPrincipal user = SecurityUtils.currentUser();
        lockParentDeviceForAlarm(alarmId);
        int updated = jdbc.update("""
                UPDATE alarm
                SET ack_at = NOW(), ack_by = ?, action_version = action_version + 1, updated_at = NOW()
                WHERE id = ? AND ack_at IS NULL AND action_version = ?
                """, user.getId(), alarmId, expectedVersion);
        if (updated == 0) {
            Map<String, Object> latest = getAlarm(alarmId).orElseThrow(() -> ApiException.notFound("ALARM_NOT_FOUND", "告警不存在"));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("currentVersion", latest.get("actionVersion"));
            throw ApiException.conflict("VERSION_CONFLICT", "确认失败：告警已确认或版本已变化", details);
        }
        addEvent(alarmId, "ACKED", user.getId(), user.getDisplayName(), user.getDisplayName() + " 确认已知晓该告警", null);
        audit.record("ALARM_ACKED", "ALARM", alarmId.toString(), alarmId.toString(), null, Map.of("ackedBy", user.getDisplayName()));
        Map<String, Object> after = getAlarm(alarmId).orElseThrow();
        afterCommit(() -> ws.broadcastChannel("ALARMS", "ALARM_UPDATED", after));
        return after;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public Map<String, Object> clear(UUID alarmId, long expectedVersion) {
        AppUserPrincipal user = SecurityUtils.currentUser();
        lockParentDeviceForAlarm(alarmId);
        int updated = jdbc.update("""
                UPDATE alarm
                SET cleared_at = NOW(), cleared_by = ?, clear_reason = 'MANUAL_CLEAR',
                    action_version = action_version + 1, updated_at = NOW()
                WHERE id = ? AND cleared_at IS NULL AND action_version = ?
                """, user.getId(), alarmId, expectedVersion);
        if (updated == 0) {
            Map<String, Object> latest = getAlarm(alarmId).orElseThrow(() -> ApiException.notFound("ALARM_NOT_FOUND", "告警不存在"));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("currentVersion", latest.get("actionVersion"));
            throw ApiException.conflict("VERSION_CONFLICT", "清除失败：告警已清除或版本已变化", details);
        }
        addEvent(alarmId, "MANUAL_CLEARED", user.getId(), user.getDisplayName(), user.getDisplayName() + " 手动清除了告警", null);
        audit.record("ALARM_CLEARED", "ALARM", alarmId.toString(), alarmId.toString(), null, Map.of("clearedBy", user.getDisplayName()));
        Map<String, Object> after = getAlarm(alarmId).orElseThrow();
        UUID deviceId = UUID.fromString((String) after.get("deviceId"));
        syncDeviceHealthFromActiveAlarms(deviceId);
        afterCommit(() -> ws.broadcastChannel("ALARMS", "ALARM_CLEARED", after));
        return after;
    }

    public Map<String, Object> addComment(UUID alarmId, String message) {
        getAlarm(alarmId).orElseThrow(() -> ApiException.notFound("ALARM_NOT_FOUND", "告警不存在"));
        AppUserPrincipal user = SecurityUtils.currentUser();
        addEvent(alarmId, "COMMENT", user.getId(), user.getDisplayName(), message.trim(), null);
        return Map.of("ok", true);
    }

    private void lockParentDeviceForAlarm(UUID alarmId) {
        jdbc.queryForList(
                "SELECT d.id FROM alarm a JOIN device d ON d.id = a.device_id WHERE a.id = ? FOR UPDATE OF d",
                UUID.class, alarmId);
    }

    private void addEvent(UUID alarmId, String type, UUID actorId, String actorName, String message, Object meta) {
        jdbc.update("""
                INSERT INTO alarm_event (alarm_id, event_type, actor_id, actor_name, message, metadata_json)
                VALUES (?, ?, ?, ?, ?, ?::jsonb)
                """, alarmId, type, actorId, actorName, message, meta != null ? toJson(meta) : null);
    }

    private void enqueueNotification(UUID alarmId, AlarmRuleService.ResolvedRule rule, String eventKind,
                                     boolean suppressed, Map<String, Object> payload) {
        if (!rule.notifyEnabled()) return;
        String status;
        String skipReason = null;
        if (suppressed) {
            status = "SKIPPED";
            skipReason = "SUPPRESSED";
        } else if (!severityMeets(rule.severity(), rule.notifyMinSeverity())) {
            status = "SKIPPED";
            skipReason = "BELOW_MIN_SEVERITY";
        } else {
            status = "PENDING";
        }
        jdbc.update("""
                INSERT INTO notification_outbox (alarm_id, event_kind, channel, payload_json, status, last_error)
                VALUES (?, ?, 'WEBHOOK', ?::jsonb, ?, ?)
                """, alarmId, eventKind, toJson(payload), status, new SqlParameterValue(Types.VARCHAR, skipReason));
    }

    private void maybeEnqueueRepeatReminder(UUID alarmId, AlarmRuleService.ResolvedRule rule, boolean suppressed,
                                            String deviceName, String gpuLabel, String title,
                                            Double currentTemp, Double currentSlope) {
        if (!rule.notifyEnabled() || suppressed || rule.notifyRepeatMin() <= 0) {
            return;
        }
        if (!severityMeets(rule.severity(), rule.notifyMinSeverity())) {
            return;
        }
        Integer recentCount = jdbc.queryForObject("""
                SELECT count(*) FROM notification_outbox
                WHERE alarm_id = ?
                  AND event_kind IN ('TRIGGERED', 'REMINDER')
                  AND status IN ('PENDING', 'PROCESSING', 'RETRY', 'SENT')
                  AND created_at > NOW() - make_interval(mins => ?)
                """, Integer.class, alarmId, rule.notifyRepeatMin());
        if (recentCount != null && recentCount == 0) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("alarmId", alarmId.toString());
            payload.put("event", "REMINDER");
            payload.put("deviceName", deviceName);
            payload.put("gpu", gpuLabel != null ? gpuLabel : "-");
            payload.put("severity", rule.severity());
            payload.put("title", title);
            payload.put("tempC", currentTemp);
            payload.put("slopeCPerSec", currentSlope);
            payload.put("suppressed", false);
            jdbc.update("""
                    INSERT INTO notification_outbox (alarm_id, event_kind, channel, payload_json, status)
                    VALUES (?, 'REMINDER', 'WEBHOOK', ?::jsonb, 'PENDING')
                    """, alarmId, toJson(payload));
        }
    }

    private void enqueueRecoveryNotification(UUID alarmId, Map<String, Object> alarmRow, String reason) {
        String ruleIdStr = (String) alarmRow.get("ruleId");
        boolean notifyEnabled = true;
        boolean notifyOnRecovery = true;
        String notifyMinSeverity = "WARNING";
        if (ruleIdStr != null) {
            List<Map<String, Object>> ruleRows = jdbc.queryForList("""
                    SELECT notify_enabled, notify_min_severity, notify_on_recovery
                    FROM alarm_rule WHERE id = ?
                    """, UUID.fromString(ruleIdStr));
            if (!ruleRows.isEmpty()) {
                Map<String, Object> r = ruleRows.get(0);
                notifyEnabled = Boolean.TRUE.equals(r.get("notify_enabled"));
                notifyOnRecovery = Boolean.TRUE.equals(r.get("notify_on_recovery"));
                notifyMinSeverity = (String) r.get("notify_min_severity");
            }
        }
        if (!notifyEnabled || !notifyOnRecovery) {
            return;
        }
        boolean suppressed = Boolean.TRUE.equals(alarmRow.get("suppressed"));
        String severity = (String) alarmRow.get("severity");

        String status;
        String skipReason = null;
        if (suppressed) {
            status = "SKIPPED";
            skipReason = "SUPPRESSED";
        } else if (!severityMeets(severity, notifyMinSeverity)) {
            status = "SKIPPED";
            skipReason = "BELOW_MIN_SEVERITY";
        } else {
            status = "PENDING";
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("alarmId", alarmId.toString());
        payload.put("deviceName", alarmRow.get("deviceName"));
        payload.put("severity", severity);
        payload.put("event", "RECOVERED");
        payload.put("reason", reason);
        jdbc.update("""
                INSERT INTO notification_outbox (alarm_id, event_kind, channel, payload_json, status, last_error)
                VALUES (?, 'RECOVERED', 'WEBHOOK', ?::jsonb, ?, ?)
                """, alarmId, toJson(payload), status, new SqlParameterValue(Types.VARCHAR, skipReason));
    }

    public static boolean severityMeets(String actualSeverity, String minSeverity) {
        return severityRank(actualSeverity) >= severityRank(minSeverity);
    }

    public static int severityRank(String severity) {
        if (severity == null) return 0;
        return switch (severity.toUpperCase(Locale.ROOT)) {
            case "CRITICAL" -> 4;
            case "MAJOR" -> 3;
            case "MINOR" -> 2;
            case "WARNING" -> 1;
            default -> 0;
        };
    }

    private static Double maxNullable(Double a, Double b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.max(a, b);
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private String alarmSelectSql() {
        return """
                SELECT a.id, a.fingerprint, a.device_id, a.gpu_id, a.rule_id, a.rule_type, a.severity, a.title,
                       a.device_name_snapshot, a.rack_code_snapshot, a.gpu_label_snapshot,
                       a.rule_name_snapshot, a.rule_version_snapshot, a.rule_config_snapshot::text,
                       a.started_at, a.last_triggered_at, a.occurrence_count,
                       a.trigger_temp_c, a.peak_temp_c, a.trigger_slope, a.peak_slope,
                       a.related_alarm_id, a.lead_time_sec,
                       a.assignee_id, u.display_name AS assignee_name, a.assigned_at,
                       a.ack_at, ua.display_name AS ack_by_name,
                       a.cleared_at, uc.display_name AS cleared_by_name, a.clear_reason,
                       a.action_version, a.suppressed
                FROM alarm a
                LEFT JOIN app_user u ON u.id = a.assignee_id
                LEFT JOIN app_user ua ON ua.id = a.ack_by
                LEFT JOIN app_user uc ON uc.id = a.cleared_by
                """;
    }

    private Map<String, Object> mapAlarm(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp ackAt = rs.getTimestamp("ack_at");
        Timestamp clearedAt = rs.getTimestamp("cleared_at");
        String status = (clearedAt != null && ackAt != null) ? "CLEARED_ACK"
                : (clearedAt != null) ? "CLEARED_UNACK"
                : (ackAt != null) ? "ACTIVE_ACK" : "ACTIVE_UNACK";

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("fingerprint", rs.getString("fingerprint"));
        m.put("deviceId", rs.getString("device_id"));
        m.put("gpuId", rs.getString("gpu_id"));
        m.put("ruleId", rs.getString("rule_id"));
        m.put("ruleType", rs.getString("rule_type"));
        m.put("severity", rs.getString("severity"));
        m.put("status", status);
        m.put("title", rs.getString("title"));
        m.put("deviceName", rs.getString("device_name_snapshot"));
        m.put("rackCode", rs.getString("rack_code_snapshot"));
        m.put("gpuLabel", rs.getString("gpu_label_snapshot"));
        m.put("ruleName", rs.getString("rule_name_snapshot"));
        m.put("ruleVersion", rs.getInt("rule_version_snapshot"));
        m.put("ruleConfigSnapshot", parseJson(rs.getString("rule_config_snapshot")));
        m.put("startedAt", rs.getTimestamp("started_at").getTime());
        m.put("lastTriggeredAt", rs.getTimestamp("last_triggered_at").getTime());
        m.put("occurrenceCount", rs.getLong("occurrence_count"));
        m.put("triggerTempC", rs.getObject("trigger_temp_c") != null ? round1(rs.getDouble("trigger_temp_c")) : null);
        m.put("peakTempC", rs.getObject("peak_temp_c") != null ? round1(rs.getDouble("peak_temp_c")) : null);
        m.put("triggerSlope", rs.getObject("trigger_slope") != null ? round3(rs.getDouble("trigger_slope")) : null);
        m.put("peakSlope", rs.getObject("peak_slope") != null ? round3(rs.getDouble("peak_slope")) : null);
        m.put("relatedAlarmId", rs.getString("related_alarm_id"));
        m.put("leadTimeSec", rs.getObject("lead_time_sec"));
        m.put("assigneeId", rs.getString("assignee_id"));
        m.put("assigneeName", rs.getString("assignee_name"));
        Timestamp assignedAt = rs.getTimestamp("assigned_at");
        m.put("assignedAt", assignedAt != null ? assignedAt.getTime() : null);
        m.put("ackAt", ackAt != null ? ackAt.getTime() : null);
        m.put("ackByName", rs.getString("ack_by_name"));
        m.put("clearedAt", clearedAt != null ? clearedAt.getTime() : null);
        m.put("clearedByName", rs.getString("cleared_by_name"));
        m.put("clearReason", rs.getString("clear_reason"));
        m.put("actionVersion", rs.getLong("action_version"));
        m.put("suppressed", rs.getBoolean("suppressed"));
        return m;
    }

    private Object parseJson(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            return objectMapper.readValue(text, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception ex) {
            return text;
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
