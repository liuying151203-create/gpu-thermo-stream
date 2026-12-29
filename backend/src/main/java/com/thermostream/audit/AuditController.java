package com.thermostream.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.common.PageResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/audit-logs")
public class AuditController {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AuditController(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @GetMapping
    public PageResponse<Map<String, Object>> list(
            @RequestParam(required = false) String entityType,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(100, Math.max(1, size));
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();

        if (entityType != null && !entityType.isBlank()) {
            where.append(" AND entity_type = ?");
            params.add(entityType.trim());
        }
        if (action != null && !action.isBlank()) {
            where.append(" AND action = ?");
            params.add(action.trim());
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (LOWER(actor_name) LIKE ? OR LOWER(COALESCE(entity_name,'')) LIKE ? OR LOWER(action) LIKE ?)");
            String like = "%" + q.trim().toLowerCase() + "%";
            params.add(like);
            params.add(like);
            params.add(like);
        }

        Long total = jdbc.queryForObject("SELECT count(*) FROM audit_log" + where, Long.class, params.toArray());
        params.add(safeSize);
        params.add((safePage - 1) * safeSize);

        List<Map<String, Object>> items = jdbc.query("""
                SELECT id, actor_name, action, entity_type, entity_id, entity_name, result, client_ip,
                       before_json::text, after_json::text, created_at
                FROM audit_log
                """ + where + " ORDER BY created_at DESC LIMIT ? OFFSET ?", (rs, rowNum) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("actorName", rs.getString("actor_name"));
            m.put("action", rs.getString("action"));
            m.put("entityType", rs.getString("entity_type"));
            m.put("entityId", rs.getString("entity_id"));
            m.put("entityName", rs.getString("entity_name"));
            m.put("result", rs.getString("result"));
            m.put("clientIp", rs.getString("client_ip"));
            m.put("before", parseJson(rs.getString("before_json")));
            m.put("after", parseJson(rs.getString("after_json")));
            Timestamp ts = rs.getTimestamp("created_at");
            m.put("createdAt", ts != null ? ts.getTime() : null);
            return m;
        }, params.toArray());

        return new PageResponse<>(items, total != null ? total : 0, safePage, safeSize);
    }

    private Object parseJson(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(text, Object.class);
        } catch (Exception ex) {
            return text;
        }
    }
}
