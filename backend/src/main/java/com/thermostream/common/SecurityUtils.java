package com.thermostream.common;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Optional;

public final class SecurityUtils {
    private SecurityUtils() {
    }

    public static Optional<AppUserPrincipal> currentUserOptional() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AppUserPrincipal principal) {
            return Optional.of(principal);
        }
        return Optional.empty();
    }

    public static AppUserPrincipal currentUser() {
        return currentUserOptional().orElseThrow(() -> ApiException.unauthorized("请先登录"));
    }

    public static String currentClientIp() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest req = attrs.getRequest();
            String remoteAddr = req.getRemoteAddr();
            if (isTrustedProxy(remoteAddr)) {
                String forwarded = req.getHeader("X-Forwarded-For");
                if (forwarded != null && !forwarded.isBlank()) {
                    String first = forwarded.split(",")[0].trim();
                    if (!first.isEmpty()) {
                        return first.length() <= 64 ? first : first.substring(0, 64);
                    }
                }
            }
            return remoteAddr != null ? remoteAddr : "unknown";
        }
        return "internal";
    }

    static boolean isTrustedProxy(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(remoteAddr.trim());
            return addr.isLoopbackAddress();
        } catch (UnknownHostException ex) {
            return false;
        }
    }
}
