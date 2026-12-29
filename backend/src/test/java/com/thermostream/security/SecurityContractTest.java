package com.thermostream.security;

import com.thermostream.audit.AuditController;
import com.thermostream.audit.AuditService;
import com.thermostream.auth.AuthController;
import com.thermostream.auth.UserService;
import com.thermostream.common.AppUserPrincipal;
import com.thermostream.common.GlobalExceptionHandler;
import com.thermostream.common.SecurityUtils;
import com.thermostream.config.AppProperties;
import com.thermostream.config.SecurityConfig;
import com.thermostream.device.DeviceController;
import com.thermostream.device.DeviceService;
import com.thermostream.alarm.AlarmService;
import com.thermostream.pipeline.PipelineMetricsService;
import com.thermostream.rule.AlarmRuleService;
import com.thermostream.telemetry.TelemetryIngestController;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        AuthController.class,
        AuditController.class,
        DeviceController.class,
        TelemetryIngestController.class,
        GlobalExceptionHandler.class,
        SecurityContractTest.StubActuatorController.class
})
@Import({
        SecurityConfig.class,
        AppProperties.class,
        PipelineMetricsService.class,
        SecurityContractTest.StubActuatorController.class
})
class SecurityContractTest {

    @RestController
    static class StubActuatorController {
        @GetMapping("/actuator/health")
        public Map<String, String> health() {
            return Map.of("status", "UP");
        }

        @GetMapping("/actuator/metrics/jvm.memory.used")
        public Map<String, String> metric() {
            return Map.of("name", "jvm.memory.used");
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthenticationManager authenticationManager;
    @MockitoBean
    private UserService userService;
    @MockitoBean
    private AuditService auditService;
    @MockitoBean
    private JdbcTemplate jdbcTemplate;
    @MockitoBean
    private DeviceService deviceService;
    @MockitoBean
    private AlarmRuleService alarmRuleService;
    @MockitoBean
    private AlarmService alarmService;
    @MockitoBean
    private KafkaTemplate<String, String> kafkaTemplate;

    @AfterEach
    void cleanupRequestContext() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
    }

    @Test
    void loginAndLogoutEnforceCsrfAndRotateSessionId() throws Exception {
        // Missing CSRF token on login/logout must be rejected with 403
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/auth/logout"))
                .andExpect(status().isForbidden());

        // Fetch CSRF token + cookie
        MvcResult csrfRes = mockMvc.perform(get("/api/v1/auth/csrf"))
                .andExpect(status().isOk())
                .andReturn();
        Cookie csrfCookie = csrfRes.getResponse().getCookie("TS_CSRF");
        assertNotNull(csrfCookie);

        AppUserPrincipal principal = new AppUserPrincipal(
                UUID.randomUUID(), "admin", "管理员", "hash", "ADMIN", true);
        when(authenticationManager.authenticate(any()))
                .thenReturn(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        MockHttpSession preSession = new MockHttpSession();
        String initialSessionId = preSession.getId();

        MvcResult loginRes = mockMvc.perform(post("/api/v1/auth/login")
                        .session(preSession)
                        .cookie(csrfCookie)
                        .header("X-CSRF-TOKEN", csrfCookie.getValue())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.username").value("admin"))
                .andReturn();

        assertNotEquals(initialSessionId, loginRes.getRequest().getSession(false).getId(),
                "Login must rotate session ID to prevent session fixation");

        // Logout with valid CSRF token succeeds
        mockMvc.perform(post("/api/v1/auth/logout")
                        .session((MockHttpSession) loginRes.getRequest().getSession(false))
                        .cookie(csrfCookie)
                        .header("X-CSRF-TOKEN", csrfCookie.getValue()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true));
    }

    @Test
    void rbacProtectsCredentialsAuditLogsAndActuatorMetrics() throws Exception {
        UUID devId = UUID.randomUUID();
        when(deviceService.getDeviceSummary(devId)).thenReturn(Optional.of(Map.of("id", devId.toString())));
        when(jdbcTemplate.queryForObject(any(String.class), any(Class.class), any(Object[].class))).thenReturn(0L);
        when(jdbcTemplate.query(any(String.class), any(org.springframework.jdbc.core.RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());

        // /actuator/health is permitAll
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());

        // Unauthenticated -> 401
        mockMvc.perform(get("/actuator/metrics/jvm.memory.used")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/audit-logs")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/devices/" + devId + "/credentials")).andExpect(status().isUnauthorized());

        // OPERATOR / VIEWER -> 403
        var operator = SecurityMockMvcRequestPostProcessors.user("zhang_ops").roles("OPERATOR");
        var viewer = SecurityMockMvcRequestPostProcessors.user("viewer").roles("VIEWER");
        var admin = SecurityMockMvcRequestPostProcessors.user("admin").roles("ADMIN");

        mockMvc.perform(get("/actuator/metrics/jvm.memory.used").with(operator)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/audit-logs").with(operator)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/devices/" + devId + "/credentials").with(operator)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/devices/" + devId + "/credentials/rotate")
                        .with(operator)
                        .cookie(new Cookie("TS_CSRF", "test-csrf-token"))
                        .header("X-CSRF-TOKEN", "test-csrf-token"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/audit-logs").with(viewer)).andExpect(status().isForbidden());

        // ADMIN -> 200
        mockMvc.perform(get("/actuator/metrics/jvm.memory.used").with(admin)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/audit-logs").with(admin)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/devices/" + devId + "/credentials").with(admin)).andExpect(status().isOk());
    }

    @Test
    void ingestEndpointsAreCsrfExemptAndEnforceStrictHttp400ValidationAndBrokerAck() throws Exception {
        UUID devId = UUID.randomUUID();
        var authDevice = new DeviceService.AuthenticatedDevice(
                devId, "GPU-A01-01", UUID.randomUUID(), "A01", "ENABLED", UUID.randomUUID(), 8);
        when(deviceService.authenticateByToken("valid-dev-token")).thenReturn(Optional.of(authDevice));
        when(kafkaTemplate.send(any(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        // Malformed JSON -> 400 (never 500)
        mockMvc.perform(post("/api/v1/ingest/telemetry")
                        .header("Authorization", "Bearer valid-dev-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{malformed-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // Invalid messageId (non-UUID) & negative sequence -> 400
        String badPayload = """
                {
                  "messageId": "not-a-uuid",
                  "bootId": "boot-1",
                  "sequence": -1,
                  "sampledAt": 1767000000000,
                  "gpus": [{"gpuUuid": "GPU-1", "gpuIndex": 0, "temperatureC": 65.0, "powerW": 300.0}]
                }
                """;
        mockMvc.perform(post("/api/v1/ingest/telemetry")
                        .header("Authorization", "Bearer valid-dev-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badPayload))
                .andExpect(status().isBadRequest());

        // Out-of-range temperature -> 400
        String outOfRangeTemp = String.format("""
                {
                  "messageId": "%s",
                  "bootId": "boot-1",
                  "sequence": 1,
                  "sampledAt": 1767000000000,
                  "gpus": [{"gpuUuid": "GPU-1", "gpuIndex": 0, "temperatureC": 250.0, "powerW": 300.0}]
                }
                """, UUID.randomUUID());
        mockMvc.perform(post("/api/v1/ingest/telemetry")
                        .header("Authorization", "Bearer valid-dev-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(outOfRangeTemp))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // gpuIndex >= device.gpuCount() -> 400
        String badGpuIndex = String.format("""
                {
                  "messageId": "%s",
                  "bootId": "boot-1",
                  "sequence": 2,
                  "sampledAt": %d,
                  "gpus": [{"gpuUuid": "GPU-8", "gpuIndex": 8, "temperatureC": 65.0, "powerW": 300.0}]
                }
                """, UUID.randomUUID(), System.currentTimeMillis());
        mockMvc.perform(post("/api/v1/ingest/telemetry")
                        .header("Authorization", "Bearer valid-dev-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badGpuIndex))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // Valid payload -> 202 ACCEPTED post-broker-ack
        String validPayload = String.format("""
                {
                  "messageId": "%s",
                  "bootId": "boot-1",
                  "sequence": 3,
                  "sampledAt": %d,
                  "gpus": [{"gpuUuid": "GPU-0", "gpuIndex": 0, "temperatureC": 65.0, "powerW": 300.0}]
                }
                """, UUID.randomUUID(), System.currentTimeMillis());
        mockMvc.perform(post("/api/v1/ingest/telemetry")
                        .header("Authorization", "Bearer valid-dev-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.accepted").value(true));

        // Broker failure -> 503 KAFKA_UNAVAILABLE
        when(kafkaTemplate.send(any(), any(), any()))
                .thenReturn(CompletableFuture.failedFuture(new org.apache.kafka.common.KafkaException("broker down")));
        mockMvc.perform(post("/api/v1/ingest/telemetry")
                        .header("Authorization", "Bearer valid-dev-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("KAFKA_UNAVAILABLE"));
    }

    @Test
    void currentClientIpTrustsXForwardedForOnlyFromLoopbackOrPrivateProxies() {
        MockHttpServletRequest loopbackReq = new MockHttpServletRequest();
        loopbackReq.setRemoteAddr("127.0.0.1");
        loopbackReq.addHeader("X-Forwarded-For", "198.51.100.42, 10.0.0.1");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(loopbackReq));
        assertEquals("198.51.100.42", SecurityUtils.currentClientIp());

        MockHttpServletRequest publicReq = new MockHttpServletRequest();
        publicReq.setRemoteAddr("203.0.113.9");
        publicReq.addHeader("X-Forwarded-For", "198.51.100.42");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(publicReq));
        assertEquals("203.0.113.9", SecurityUtils.currentClientIp());
    }
}
