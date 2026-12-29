package com.thermostream.auth;

import com.thermostream.audit.AuditService;
import com.thermostream.common.ApiException;
import com.thermostream.common.AppUserPrincipal;
import com.thermostream.common.SecurityUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private final AuthenticationManager authManager;
    private final UserService userService;
    private final AuditService auditService;

    public AuthController(AuthenticationManager authManager, UserService userService, AuditService auditService) {
        this.authManager = authManager;
        this.userService = userService;
        this.auditService = auditService;
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {
    }

    @GetMapping("/auth/csrf")
    public Map<String, String> csrf(CsrfToken token) {
        return Map.of("token", token.getToken(), "headerName", token.getHeaderName());
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@Valid @RequestBody LoginRequest req, HttpServletRequest request, CsrfToken csrfToken) {
        String ip = SecurityUtils.currentClientIp();
        try {
            Authentication auth = authManager.authenticate(
                    new UsernamePasswordAuthenticationToken(req.username().trim(), req.password())
            );
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(auth);
            SecurityContextHolder.setContext(context);
            HttpSession session = request.getSession(true);
            request.changeSessionId();
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);

            AppUserPrincipal user = (AppUserPrincipal) auth.getPrincipal();
            userService.updateLastLogin(user.getId());
            auditService.recordExplicit(user.getId(), user.getDisplayName(), "LOGIN", "USER",
                    user.getId().toString(), user.getUsername(), "SUCCESS", ip, null, null);

            return Map.of(
                    "user", Map.of(
                            "id", user.getId().toString(),
                            "username", user.getUsername(),
                            "displayName", user.getDisplayName(),
                            "role", user.getRole()
                    ),
                    "csrfToken", csrfToken.getToken()
            );
        } catch (BadCredentialsException ex) {
            try {
                auditService.recordExplicit(null, req.username(), "LOGIN", "USER",
                        null, req.username(), "FAILURE", ip, null, Map.of("reason", "INVALID_CREDENTIALS"));
            } catch (RuntimeException auditEx) {
                log.warn("Failed to record login failure audit for {}", req.username(), auditEx);
            }
            throw ApiException.unauthorized("用户名或密码错误");
        }
    }

    @PostMapping("/auth/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        SecurityUtils.currentUserOptional().ifPresent(u ->
                auditService.recordExplicit(u.getId(), u.getDisplayName(), "LOGOUT", "USER",
                        u.getId().toString(), u.getUsername(), "SUCCESS", SecurityUtils.currentClientIp(), null, null)
        );
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        return Map.of("ok", true);
    }

    @GetMapping("/auth/me")
    public Map<String, Object> me() {
        AppUserPrincipal user = SecurityUtils.currentUser();
        return Map.of(
                "id", user.getId().toString(),
                "username", user.getUsername(),
                "displayName", user.getDisplayName(),
                "role", user.getRole()
        );
    }

    @GetMapping("/users/assignees")
    public List<Map<String, Object>> assignees() {
        return userService.listAssignees();
    }
}
