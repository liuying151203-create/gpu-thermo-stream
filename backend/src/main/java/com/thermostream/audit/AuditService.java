package com.thermostream.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.thermostream.common.AppUserPrincipal;
import com.thermostream.common.SecurityUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
public class AuditService {
    private static final Logger log = LoggerFactory.getLogger(AuditService.class);
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AuditService(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public void record(String action, String entityType, String entityId, String entityName, Object beforeObj, Object afterObj) {
        var userOpt = SecurityUtils.currentUserOptional();
        UUID actorId = userOpt.map(AppUserPrincipal::getId).orElse(null);
        String actorName = userOpt.map(AppUserPrincipal::getDisplayName).orElse("SYSTEM");
        recordExplicit(actorId, actorName, action, entityType, entityId, entityName, "SUCCESS", SecurityUtils.currentClientIp(), beforeObj, afterObj);
    }

    public void recordExplicit(UUID actorId, String actorName, String action, String entityType, String entityId,
                               String entityName, String result, String clientIp, Object beforeObj, Object afterObj) {
        String beforeJson = toJson(beforeObj);
        String afterJson = toJson(afterObj);
        try {
            jdbc.update("""
                    INSERT INTO audit_log (actor_id, actor_name, action, entity_type, entity_id, entity_name, result, client_ip, before_json, after_json)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb)
                    """, actorId, actorName, action, entityType, entityId, entityName, result, clientIp, beforeJson, afterJson);
        } catch (RuntimeException ex) {
            log.error("Failed to write audit log: action={} entity={}/{}", action, entityType, entityId, ex);
            throw ex;
        }
    }

    private String toJson(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            return null;
        }
    }
}
