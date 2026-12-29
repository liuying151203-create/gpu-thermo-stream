package com.thermostream.rule;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.alarm.AlarmService;
import com.thermostream.audit.AuditService;
import com.thermostream.common.ApiException;
import com.thermostream.common.AppUserPrincipal;
import com.thermostream.common.SecurityUtils;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class AlarmRuleService {
    private static final Set<String> VALID_SEVERITIES = Set.of("CRITICAL", "MAJOR", "MINOR", "WARNING", "INDETERMINATE");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final AuditService audit;
    private final AlarmService alarmService;
    private final AtomicLong ruleEpoch = new AtomicLong(1);

    public AlarmRuleService(JdbcTemplate jdbc, ObjectMapper objectMapper, AuditService audit, AlarmService alarmService) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.alarmService = alarmService;
    }

    public long getRuleEpoch() {
        return ruleEpoch.get();
    }

    public record ResolvedRule(
            UUID id,
            String name,
            String ruleType,
            String scopeType,
            UUID scopeId,
            String severity,
            boolean enabled,
            boolean notifyEnabled,
            String notifyMinSeverity,
            int notifyRepeatMin,
            boolean notifyOnRecovery,
            int version,
            Map<String, Object> config
    ) {
        public double getDouble(String key, double def) {
            Object v = config.get(key);
            return v instanceof Number n ? n.doubleValue() : def;
        }

        public int getInt(String key, int def) {
            Object v = config.get(key);
            return v instanceof Number n ? n.intValue() : def;
        }
    }

    public List<ResolvedRule> loadAllActiveRules() {
        return jdbc.query("""
                SELECT id, name, rule_type, scope_type, scope_id, severity, enabled,
                       notify_enabled, notify_min_severity, notify_repeat_min, notify_on_recovery,
                       config_json::text, version
                FROM alarm_rule
                WHERE archived_at IS NULL AND enabled = TRUE
                """, (rs, rowNum) -> new ResolvedRule(
                UUID.fromString(rs.getString("id")),
                rs.getString("name"),
                rs.getString("rule_type"),
                rs.getString("scope_type"),
                rs.getString("scope_id") != null ? UUID.fromString(rs.getString("scope_id")) : null,
                rs.getString("severity"),
                rs.getBoolean("enabled"),
                rs.getBoolean("notify_enabled"),
                rs.getString("notify_min_severity"),
                rs.getInt("notify_repeat_min"),
                rs.getBoolean("notify_on_recovery"),
                rs.getInt("version"),
                parseConfig(rs.getString("config_json"))
        ));
    }

    /**
     * Strict scope precedence: DEVICE > RACK > GLOBAL
     */
    public Optional<ResolvedRule> resolveRule(List<ResolvedRule> activeRules, String ruleType, UUID deviceId, UUID rackId) {
        ResolvedRule rackMatch = null;
        ResolvedRule globalMatch = null;
        for (ResolvedRule r : activeRules) {
            if (!r.ruleType().equals(ruleType)) continue;
            if ("DEVICE".equals(r.scopeType()) && deviceId.equals(r.scopeId())) {
                return Optional.of(r);
            }
            if ("RACK".equals(r.scopeType()) && rackId != null && rackId.equals(r.scopeId())) {
                rackMatch = r;
            }
            if ("GLOBAL".equals(r.scopeType())) {
                globalMatch = r;
            }
        }
        return Optional.ofNullable(rackMatch != null ? rackMatch : globalMatch);
    }

    public List<Map<String, Object>> resolveEffectiveRulesForApi(UUID deviceId, UUID rackId) {
        List<ResolvedRule> all = loadAllActiveRules();
        List<Map<String, Object>> result = new ArrayList<>();
        for (String type : List.of("HIGH_TEMPERATURE", "THERMAL_SLOPE", "DEVICE_OFFLINE")) {
            resolveRule(all, type, deviceId, rackId).ifPresent(r -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.id().toString());
                m.put("name", r.name());
                m.put("ruleType", r.ruleType());
                m.put("scopeType", r.scopeType());
                m.put("scopeId", r.scopeId() != null ? r.scopeId().toString() : null);
                m.put("severity", r.severity());
                m.put("version", r.version());
                m.put("config", r.config());
                result.add(m);
            });
        }
        return result;
    }

    public List<Map<String, Object>> listAllRules() {
        return jdbc.query("""
                SELECT ar.id, ar.name, ar.rule_type, ar.scope_type, ar.scope_id, ar.severity, ar.enabled,
                       ar.notify_enabled, ar.notify_min_severity, ar.notify_repeat_min, ar.notify_on_recovery,
                       ar.config_json::text, ar.version, ar.updated_at,
                       COALESCE(r.code, d.name, '全局默认') AS scope_label
                FROM alarm_rule ar
                LEFT JOIN rack r ON ar.scope_type = 'RACK' AND r.id = ar.scope_id
                LEFT JOIN device d ON ar.scope_type = 'DEVICE' AND d.id = ar.scope_id
                WHERE ar.archived_at IS NULL
                ORDER BY ar.rule_type,
                         CASE ar.scope_type WHEN 'GLOBAL' THEN 0 WHEN 'RACK' THEN 1 ELSE 2 END,
                         ar.created_at ASC
                """, (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("name", rs.getString("name"));
            m.put("ruleType", rs.getString("rule_type"));
            m.put("scopeType", rs.getString("scope_type"));
            m.put("scopeId", rs.getString("scope_id"));
            m.put("scopeLabel", rs.getString("scope_label"));
            m.put("severity", rs.getString("severity"));
            m.put("enabled", rs.getBoolean("enabled"));
            m.put("notifyEnabled", rs.getBoolean("notify_enabled"));
            m.put("notifyMinSeverity", rs.getString("notify_min_severity"));
            m.put("notifyRepeatMin", rs.getInt("notify_repeat_min"));
            m.put("notifyOnRecovery", rs.getBoolean("notify_on_recovery"));
            m.put("config", parseConfig(rs.getString("config_json")));
            m.put("version", rs.getInt("version"));
            Timestamp updatedAt = rs.getTimestamp("updated_at");
            m.put("updatedAt", updatedAt != null ? updatedAt.getTime() : null);
            return m;
        });
    }

    public Map<String, Object> getRule(UUID id) {
        return listAllRules().stream()
                .filter(m -> id.toString().equals(m.get("id")))
                .findFirst()
                .orElseThrow(() -> ApiException.notFound("RULE_NOT_FOUND", "告警规则不存在"));
    }

    public record RuleUpsertRequest(
            @NotBlank String name,
            @NotBlank @Pattern(regexp = "HIGH_TEMPERATURE|THERMAL_SLOPE|DEVICE_OFFLINE") String ruleType,
            @NotBlank @Pattern(regexp = "GLOBAL|RACK|DEVICE") String scopeType,
            UUID scopeId,
            @NotBlank @Pattern(regexp = "CRITICAL|MAJOR|MINOR|WARNING|INDETERMINATE") String severity,
            Boolean enabled,
            Boolean notifyEnabled,
            String notifyMinSeverity,
            Integer notifyRepeatMin,
            Boolean notifyOnRecovery,
            @NotNull Map<String, Object> config
    ) {
    }

    @Transactional
    public Map<String, Object> create(@Valid RuleUpsertRequest req) {
        if (!"GLOBAL".equals(req.scopeType()) && req.scopeId() == null) {
            throw ApiException.badRequest("MISSING_SCOPE_ID", "机柜级或设备级规则必须指定 scopeId");
        }
        validateConfig(req.ruleType(), req.config());
        String notifyMinSeverity = validateNotifyMinSeverity(
                req.notifyMinSeverity() != null ? req.notifyMinSeverity().trim() : "MAJOR");
        int notifyRepeatMin = req.notifyRepeatMin() != null ? req.notifyRepeatMin() : 30;
        if (notifyRepeatMin < 0) {
            throw ApiException.badRequest("INVALID_NOTIFY_REPEAT", "重复通知间隔不能为负数");
        }

        UUID actorId = SecurityUtils.currentUserOptional().map(AppUserPrincipal::getId).orElse(null);
        String id = jdbc.queryForObject("""
                INSERT INTO alarm_rule (name, rule_type, scope_type, scope_id, severity, enabled,
                                        notify_enabled, notify_min_severity, notify_repeat_min, notify_on_recovery,
                                        config_json, version, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, 1, ?)
                RETURNING id::text
                """, String.class,
                req.name().trim(), req.ruleType(), req.scopeType(),
                "GLOBAL".equals(req.scopeType()) ? null : req.scopeId(),
                req.severity(),
                req.enabled() == null || req.enabled(),
                req.notifyEnabled() == null || req.notifyEnabled(),
                notifyMinSeverity,
                notifyRepeatMin,
                req.notifyOnRecovery() == null || req.notifyOnRecovery(),
                toJson(req.config()), actorId);
        advanceRuleEpoch();
        Map<String, Object> created = getRule(UUID.fromString(id));
        audit.record("RULE_CREATED", "ALARM_RULE", id, req.name().trim(), null, created);
        return created;
    }

    @Transactional
    public Map<String, Object> update(UUID id, RuleUpsertRequest req) {
        Map<String, Object> before = getRule(id);
        String ruleType = (String) before.get("ruleType");
        if (req.ruleType() != null && !req.ruleType().equals(ruleType)) {
            throw ApiException.badRequest("IMMUTABLE_RULE_TYPE", "不允许修改已有规则的类型");
        }
        validateConfig(ruleType, req.config());

        boolean effectiveEnabled = req.enabled() != null
                ? req.enabled()
                : Boolean.TRUE.equals(before.get("enabled"));
        boolean effectiveNotifyEnabled = req.notifyEnabled() != null
                ? req.notifyEnabled()
                : Boolean.TRUE.equals(before.get("notifyEnabled"));
        String effectiveNotifyMinSeverity = validateNotifyMinSeverity(
                (req.notifyMinSeverity() != null && !req.notifyMinSeverity().isBlank())
                        ? req.notifyMinSeverity().trim()
                        : (String) before.get("notifyMinSeverity"));
        int effectiveNotifyRepeatMin = req.notifyRepeatMin() != null
                ? req.notifyRepeatMin()
                : ((Number) before.get("notifyRepeatMin")).intValue();
        if (effectiveNotifyRepeatMin < 0) {
            throw ApiException.badRequest("INVALID_NOTIFY_REPEAT", "重复通知间隔不能为负数");
        }
        boolean effectiveNotifyOnRecovery = req.notifyOnRecovery() != null
                ? req.notifyOnRecovery()
                : Boolean.TRUE.equals(before.get("notifyOnRecovery"));

        UUID actorId = SecurityUtils.currentUserOptional().map(AppUserPrincipal::getId).orElse(null);
        jdbc.update("""
                UPDATE alarm_rule
                SET name = ?, severity = ?, enabled = ?,
                    notify_enabled = ?, notify_min_severity = ?, notify_repeat_min = ?, notify_on_recovery = ?,
                    config_json = ?::jsonb, version = version + 1, updated_by = ?, updated_at = NOW()
                WHERE id = ? AND archived_at IS NULL
                """,
                req.name().trim(), req.severity(), effectiveEnabled,
                effectiveNotifyEnabled, effectiveNotifyMinSeverity, effectiveNotifyRepeatMin, effectiveNotifyOnRecovery,
                toJson(req.config()), actorId, id);

        if (!effectiveEnabled) {
            alarmService.clearAlarmsForRule(id, "RULE_DISABLED", "规则已停用，活动告警自动清除");
        }

        advanceRuleEpoch();
        Map<String, Object> after = getRule(id);
        audit.record("RULE_UPDATED", "ALARM_RULE", id.toString(), req.name().trim(), before, after);
        return after;
    }

    @Transactional
    public Map<String, Object> toggleEnabled(UUID id, boolean enabled) {
        Map<String, Object> before = getRule(id);
        UUID actorId = SecurityUtils.currentUserOptional().map(AppUserPrincipal::getId).orElse(null);
        jdbc.update("""
                UPDATE alarm_rule SET enabled = ?, version = version + 1, updated_by = ?, updated_at = NOW()
                WHERE id = ? AND archived_at IS NULL
                """, enabled, actorId, id);
        if (!enabled) {
            alarmService.clearAlarmsForRule(id, "RULE_DISABLED", "规则已停用，活动告警自动清除");
        }
        advanceRuleEpoch();
        Map<String, Object> after = getRule(id);
        audit.record(enabled ? "RULE_ENABLED" : "RULE_DISABLED", "ALARM_RULE", id.toString(), (String) after.get("name"), before, after);
        return after;
    }

    @Transactional
    public void archive(UUID id) {
        Map<String, Object> before = getRule(id);
        if ("GLOBAL".equals(before.get("scopeType"))) {
            throw ApiException.badRequest("CANNOT_ARCHIVE_GLOBAL_RULE", "全局默认规则不可删除，只能停用或调整阈值");
        }
        jdbc.update("UPDATE alarm_rule SET archived_at = NOW(), enabled = FALSE, updated_at = NOW() WHERE id = ?", id);
        alarmService.clearAlarmsForRule(id, "RULE_DISABLED", "规则已归档，活动告警自动清除");
        advanceRuleEpoch();
        audit.record("RULE_ARCHIVED", "ALARM_RULE", id.toString(), (String) before.get("name"), before, Map.of("archived", true));
    }

    private void advanceRuleEpoch() {
        Long dbEpoch = jdbc.queryForObject(
                "UPDATE alarm_rule_state SET epoch = epoch + 1, updated_at = NOW() WHERE id = 1 RETURNING epoch",
                Long.class);
        if (dbEpoch != null) {
            ruleEpoch.set(dbEpoch);
        } else {
            ruleEpoch.incrementAndGet();
        }
    }

    private String validateNotifyMinSeverity(String sev) {
        if (sev == null || !VALID_SEVERITIES.contains(sev)) {
            throw ApiException.badRequest("INVALID_NOTIFY_SEVERITY", "通知最低级别无效: " + sev);
        }
        return sev;
    }

    private void validateConfig(String ruleType, Map<String, Object> cfg) {
        if ("HIGH_TEMPERATURE".equals(ruleType)) {
            double trig = finiteNum(cfg, "triggerThreshold", 85);
            double clr = finiteNum(cfg, "clearThreshold", 80);
            int trigConsec = intNum(cfg, "triggerConsecutive", 3);
            int clrConsec = intNum(cfg, "clearConsecutive", 3);
            if (clr >= trig) {
                throw ApiException.badRequest("INVALID_HYSTERESIS", "恢复阈值必须小于触发阈值（迟滞带防止频繁抖动）");
            }
            if (trigConsec < 1 || clrConsec < 1) {
                throw ApiException.badRequest("INVALID_CONSECUTIVE", "连续触发/恢复次数必须至少为 1");
            }
        } else if ("THERMAL_SLOPE".equals(ruleType)) {
            double trig = finiteNum(cfg, "triggerThreshold", 0.4);
            double clr = finiteNum(cfg, "clearThreshold", 0.2);
            double win = finiteNum(cfg, "windowSec", 30);
            int minSamples = intNum(cfg, "minSamples", 5);
            int trigConsec = intNum(cfg, "triggerConsecutive", 3);
            int clrConsec = intNum(cfg, "clearConsecutive", 3);
            if (clr >= trig) {
                throw ApiException.badRequest("INVALID_HYSTERESIS", "斜率恢复阈值必须小于触发阈值");
            }
            if (win < 5 || win > 300) {
                throw ApiException.badRequest("INVALID_WINDOW", "滑动窗口长度必须在 5 到 300 秒之间");
            }
            if (minSamples < 2) {
                throw ApiException.badRequest("INVALID_MIN_SAMPLES", "最少样本数必须至少为 2");
            }
            if (trigConsec < 1 || clrConsec < 1) {
                throw ApiException.badRequest("INVALID_CONSECUTIVE", "连续触发/恢复次数必须至少为 1");
            }
            if (cfg.containsKey("minSpanSec") && cfg.get("minSpanSec") != null) {
                double minSpanSec = finiteNum(cfg, "minSpanSec", -1);
                if (minSpanSec <= 0 || minSpanSec > win) {
                    throw ApiException.badRequest("INVALID_MIN_SPAN", "最小有效时间跨度 minSpanSec 必须满足 0 < minSpanSec <= windowSec");
                }
            }
        } else if ("DEVICE_OFFLINE".equals(ruleType)) {
            if (cfg.containsKey("timeoutMultiplier") && cfg.get("timeoutMultiplier") != null) {
                double mult = finiteNum(cfg, "timeoutMultiplier", 1.0);
                if (mult <= 0) {
                    throw ApiException.badRequest("INVALID_TIMEOUT_MULTIPLIER", "离线超时倍率必须大于 0");
                }
            }
        }
    }

    private double finiteNum(Map<String, Object> cfg, String key, double def) {
        Object v = cfg.get(key);
        if (v == null) return def;
        if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw ApiException.badRequest("INVALID_RULE_PARAM", "规则参数 " + key + " 必须是有效数值");
        }
        return n.doubleValue();
    }

    private int intNum(Map<String, Object> cfg, String key, int def) {
        Object v = cfg.get(key);
        if (v == null) return def;
        if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw ApiException.badRequest("INVALID_RULE_PARAM", "规则参数 " + key + " 必须是有效整数");
        }
        return n.intValue();
    }

    private Map<String, Object> parseConfig(String text) {
        try {
            return objectMapper.readValue(text, new TypeReference<>() {
            });
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }
}
