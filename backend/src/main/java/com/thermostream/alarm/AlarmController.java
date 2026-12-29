package com.thermostream.alarm;

import com.thermostream.audit.AuditService;
import com.thermostream.common.ApiException;
import com.thermostream.common.PageResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

@RestController
@RequestMapping("/api/v1/alarms")
public class AlarmController {
    private static final DateTimeFormatter CSV_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private final AlarmService alarmService;
    private final AuditService audit;

    public AlarmController(AlarmService alarmService, AuditService audit) {
        this.alarmService = alarmService;
        this.audit = audit;
    }

    public record VersionRequest(@NotNull Long expectedVersion) {
    }

    public record AssignRequest(@NotNull UUID assigneeId, @NotNull Long expectedVersion) {
    }

    public record CommentRequest(@NotBlank String message) {
    }

    public record BatchItem(@NotNull UUID id, @NotNull Long expectedVersion) {
    }

    public record BatchActionRequest(@NotBlank String action, @NotNull List<@Valid BatchItem> items) {
    }

    @GetMapping
    public PageResponse<Map<String, Object>> list(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID deviceId,
            @RequestParam(required = false) UUID assigneeId,
            @RequestParam(required = false) Boolean activeOnly,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "15") int size
    ) {
        return alarmService.list(q, severity, status, deviceId, assigneeId, activeOnly, page, size);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return alarmService.getAlarm(id).orElseThrow(() -> ApiException.notFound("ALARM_NOT_FOUND", "告警不存在"));
    }

    @GetMapping("/{id}/events")
    public List<Map<String, Object>> events(@PathVariable UUID id) {
        return alarmService.getEvents(id);
    }

    @GetMapping("/{id}/curve")
    public Map<String, Object> curve(@PathVariable UUID id) {
        return alarmService.getAlarmCurve(id);
    }

    @PostMapping("/{id}/claim")
    public Map<String, Object> claim(@PathVariable UUID id, @Valid @RequestBody VersionRequest req) {
        return alarmService.claim(id, req.expectedVersion());
    }

    @PutMapping("/{id}/assignee")
    public Map<String, Object> assign(@PathVariable UUID id, @Valid @RequestBody AssignRequest req) {
        return alarmService.assign(id, req.assigneeId(), req.expectedVersion());
    }

    @PostMapping("/{id}/ack")
    public Map<String, Object> ack(@PathVariable UUID id, @Valid @RequestBody VersionRequest req) {
        return alarmService.acknowledge(id, req.expectedVersion());
    }

    @PostMapping("/{id}/clear")
    public Map<String, Object> clear(@PathVariable UUID id, @Valid @RequestBody VersionRequest req) {
        return alarmService.clear(id, req.expectedVersion());
    }

    @PostMapping("/{id}/comments")
    public Map<String, Object> comment(@PathVariable UUID id, @Valid @RequestBody CommentRequest req) {
        return alarmService.addComment(id, req.message());
    }

    @PostMapping("/batch-actions")
    public Map<String, Object> batch(@Valid @RequestBody BatchActionRequest req) {
        if (req.items().size() > 100) {
            throw ApiException.badRequest("BATCH_TOO_LARGE", "单次批量处理上限为 100 条");
        }
        int succeeded = 0;
        int failed = 0;
        List<Map<String, Object>> results = new ArrayList<>();
        for (BatchItem item : req.items()) {
            try {
                switch (req.action().toUpperCase()) {
                    case "CLAIM" -> alarmService.claim(item.id(), item.expectedVersion());
                    case "ACK" -> alarmService.acknowledge(item.id(), item.expectedVersion());
                    case "CLEAR" -> alarmService.clear(item.id(), item.expectedVersion());
                    default -> throw ApiException.badRequest("INVALID_ACTION", "不支持的批量动作: " + req.action());
                }
                succeeded++;
                results.add(Map.of("id", item.id().toString(), "success", true));
            } catch (ApiException ex) {
                failed++;
                results.add(Map.of("id", item.id().toString(), "success", false, "code", ex.getCode(), "message", ex.getMessage()));
            }
        }
        return Map.of("total", req.items().size(), "succeeded", succeeded, "failed", failed, "results", results);
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> exportCsv(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID deviceId
    ) {
        List<Map<String, Object>> rows = alarmService.exportRows(q, severity, status, deviceId);
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("告警ID,设备,机柜,GPU,规则类型,级别,状态,处理人,峰值温度(°C),峰值斜率(°C/s),触发次数,提前预警(s),开始时间,清除原因\n");
        for (Map<String, Object> r : rows) {
            sb.append(csvCell(r.get("id"))).append(',')
                    .append(csvCell(r.get("deviceName"))).append(',')
                    .append(csvCell(r.get("rackCode"))).append(',')
                    .append(csvCell(r.get("gpuLabel"))).append(',')
                    .append(csvCell(r.get("ruleType"))).append(',')
                    .append(csvCell(r.get("severity"))).append(',')
                    .append(csvCell(r.get("status"))).append(',')
                    .append(csvCell(r.get("assigneeName"))).append(',')
                    .append(csvCell(r.get("peakTempC"))).append(',')
                    .append(csvCell(r.get("peakSlope"))).append(',')
                    .append(csvCell(r.get("occurrenceCount"))).append(',')
                    .append(csvCell(r.get("leadTimeSec"))).append(',')
                    .append(csvCell(CSV_FMT.format(Instant.ofEpochMilli(((Number) r.get("startedAt")).longValue())))).append(',')
                    .append(csvCell(r.get("clearReason"))).append('\n');
        }
        audit.record("ALARM_EXPORTED", "ALARM", null, rows.size() + " 条告警", null, Map.of("count", rows.size()));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"thermostream-alarms.csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private String csvCell(Object val) {
        if (val == null) return "";
        String s = String.valueOf(val);
        boolean dangerous = false;
        if (!s.isEmpty()) {
            char rawFirst = s.charAt(0);
            if (rawFirst == '=' || rawFirst == '+' || rawFirst == '-' || rawFirst == '@' || rawFirst == '\t' || rawFirst == '\r') {
                dangerous = true;
            } else {
                String trimmedLeading = s.stripLeading();
                if (!trimmedLeading.isEmpty()) {
                    char trimmedFirst = trimmedLeading.charAt(0);
                    if (trimmedFirst == '=' || trimmedFirst == '+' || trimmedFirst == '-' || trimmedFirst == '@') {
                        dangerous = true;
                    }
                }
            }
        }
        if (dangerous) {
            s = "'" + s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }
}
