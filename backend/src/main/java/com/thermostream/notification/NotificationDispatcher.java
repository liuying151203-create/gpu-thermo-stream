package com.thermostream.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.thermostream.alarm.AlarmService;
import com.thermostream.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class NotificationDispatcher {
    private static final Logger log = LoggerFactory.getLogger(NotificationDispatcher.class);

    private final JdbcTemplate jdbc;
    private final AppProperties props;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String leaseOwner = "dispatcher-" + UUID.randomUUID().toString().substring(0, 8);

    public NotificationDispatcher(JdbcTemplate jdbc, AppProperties props, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelayString = "${thermostream.notification.poll-interval-ms:5000}")
    public void dispatchPending() {
        List<Map<String, Object>> claimed = jdbc.query("""
                UPDATE notification_outbox
                SET status = 'PROCESSING', lease_owner = ?, lease_expires_at = NOW() + interval '60 seconds'
                WHERE id IN (
                    SELECT id FROM notification_outbox
                    WHERE (status IN ('PENDING', 'RETRY') AND next_retry_at <= NOW())
                       OR (status = 'PROCESSING' AND lease_expires_at < NOW())
                    ORDER BY created_at ASC
                    LIMIT 5
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING id::text, notification_id::text, alarm_id::text, event_kind, payload_json::text, attempt_count
                """, (rs, rowNum) -> {
            Map<String, Object> m = new HashMap<>();
            m.put("id", rs.getString("id"));
            m.put("notificationId", rs.getString("notification_id"));
            m.put("alarmId", rs.getString("alarm_id"));
            m.put("eventKind", rs.getString("event_kind"));
            m.put("payloadJson", rs.getString("payload_json"));
            m.put("attemptCount", rs.getInt("attempt_count"));
            return m;
        }, leaseOwner);

        if (claimed.isEmpty()) return;

        for (Map<String, Object> row : claimed) {
            UUID id = UUID.fromString((String) row.get("id"));
            String notificationId = (String) row.get("notificationId");
            UUID alarmId = UUID.fromString((String) row.get("alarmId"));
            String eventKind = (String) row.get("eventKind");
            String payload = (String) row.get("payloadJson");
            int attempts = ((Number) row.get("attemptCount")).intValue();

            if (!props.getNotification().isWebhookEnabled() || props.getNotification().getWebhookUrl().isBlank()) {
                markSkipped(id, "WEBHOOK_NOT_CONFIGURED");
                continue;
            }

            String policySkipReason = checkPolicySkipReason(id, alarmId, eventKind);
            if (policySkipReason != null) {
                markSkipped(id, policySkipReason);
                continue;
            }

            try {
                String body = enrichPayload(payload, notificationId, alarmId.toString(), eventKind);
                HttpRequest req = HttpRequest.newBuilder(URI.create(props.getNotification().getWebhookUrl()))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json")
                        .header("X-Notification-Id", notificationId)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() >= 200 && res.statusCode() < 300) {
                    jdbc.update("""
                            UPDATE notification_outbox
                            SET status = 'SENT', sent_at = NOW(), attempt_count = attempt_count + 1,
                                lease_owner = NULL, lease_expires_at = NULL, last_error = NULL
                            WHERE id = ? AND status = 'PROCESSING' AND lease_owner = ?
                            """, id, leaseOwner);
                } else {
                    markRetryOrFail(id, attempts + 1, "HTTP " + res.statusCode());
                }
            } catch (Exception ex) {
                log.debug("Webhook dispatch failed for {}: {}", id, ex.getMessage());
                markRetryOrFail(id, attempts + 1, ex.getMessage());
            }
        }
    }

    private String checkPolicySkipReason(UUID outboxId, UUID alarmId, String eventKind) {
        List<Map<String, Object>> meta = jdbc.queryForList("""
                SELECT a.severity, a.suppressed,
                       ar.notify_enabled, ar.notify_min_severity, ar.notify_repeat_min, ar.notify_on_recovery
                FROM alarm a
                LEFT JOIN alarm_rule ar ON ar.id = a.rule_id
                WHERE a.id = ?
                """, alarmId);
        if (meta.isEmpty()) {
            return "ALARM_NOT_FOUND";
        }
        Map<String, Object> row = meta.get(0);
        if (Boolean.TRUE.equals(row.get("suppressed"))) {
            return "SUPPRESSED";
        }
        if (row.get("notify_enabled") != null && !Boolean.TRUE.equals(row.get("notify_enabled"))) {
            return "NOTIFY_DISABLED";
        }
        if ("RECOVERED".equals(eventKind) && row.get("notify_on_recovery") != null
                && !Boolean.TRUE.equals(row.get("notify_on_recovery"))) {
            return "RECOVERY_NOTIFY_DISABLED";
        }
        String severity = (String) row.get("severity");
        String minSeverity = (String) row.get("notify_min_severity");
        if (minSeverity != null && !AlarmService.severityMeets(severity, minSeverity)) {
            return "BELOW_MIN_SEVERITY";
        }
        if ("REMINDER".equals(eventKind)) {
            int repeatMin = row.get("notify_repeat_min") instanceof Number n ? n.intValue() : 0;
            if (repeatMin <= 0) {
                return "REPEAT_DISABLED";
            }
            Integer recentSent = jdbc.queryForObject("""
                    SELECT count(*) FROM notification_outbox
                    WHERE alarm_id = ? AND id <> ?
                      AND event_kind IN ('TRIGGERED', 'REMINDER')
                      AND status = 'SENT'
                      AND sent_at > NOW() - make_interval(mins => ?)
                    """, Integer.class, alarmId, outboxId, repeatMin);
            if (recentSent != null && recentSent > 0) {
                return "REPEAT_INTERVAL_NOT_ELAPSED";
            }
        }
        return null;
    }

    private String enrichPayload(String payloadJson, String notificationId, String alarmId, String eventKind) {
        try {
            JsonNode node = payloadJson != null && !payloadJson.isBlank()
                    ? objectMapper.readTree(payloadJson)
                    : objectMapper.createObjectNode();
            if (node instanceof ObjectNode obj) {
                obj.put("notificationId", notificationId);
                if (!obj.has("alarmId")) {
                    obj.put("alarmId", alarmId);
                }
                if (!obj.has("eventKind")) {
                    obj.put("eventKind", eventKind);
                }
                return objectMapper.writeValueAsString(obj);
            }
        } catch (Exception ignored) {
        }
        return payloadJson != null ? payloadJson : "{\"notificationId\":\"" + notificationId + "\"}";
    }

    private void markSkipped(UUID id, String reason) {
        jdbc.update("""
                UPDATE notification_outbox
                SET status = 'SKIPPED', last_error = ?, lease_owner = NULL, lease_expires_at = NULL
                WHERE id = ? AND status = 'PROCESSING' AND lease_owner = ?
                """, reason, id, leaseOwner);
    }

    private void markRetryOrFail(UUID id, int attempts, String error) {
        if (attempts >= props.getNotification().getMaxRetries()) {
            jdbc.update("""
                    UPDATE notification_outbox
                    SET status = 'FAILED', attempt_count = ?, last_error = ?,
                        lease_owner = NULL, lease_expires_at = NULL
                    WHERE id = ? AND status = 'PROCESSING' AND lease_owner = ?
                    """, attempts, error, id, leaseOwner);
        } else {
            long backoffSec = (long) Math.pow(2, attempts) * 10L;
            jdbc.update("""
                    UPDATE notification_outbox
                    SET status = 'RETRY', attempt_count = ?, last_error = ?,
                        next_retry_at = NOW() + make_interval(secs => ?),
                        lease_owner = NULL, lease_expires_at = NULL
                    WHERE id = ? AND status = 'PROCESSING' AND lease_owner = ?
                    """, attempts, error, backoffSec, id, leaseOwner);
        }
    }
}
