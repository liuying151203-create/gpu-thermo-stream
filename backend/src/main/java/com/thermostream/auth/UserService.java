package com.thermostream.auth;

import com.thermostream.common.AppUserPrincipal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class UserService implements UserDetailsService {
    private final JdbcTemplate jdbc;

    public UserService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public UserDetails loadUserByUsername(String username) throws UsernameNotFoundException {
        List<AppUserPrincipal> list = jdbc.query("""
                SELECT id, username, display_name, password_hash, role, enabled
                FROM app_user WHERE username = ?
                """, (rs, rowNum) -> new AppUserPrincipal(
                UUID.fromString(rs.getString("id")),
                rs.getString("username"),
                rs.getString("display_name"),
                rs.getString("password_hash"),
                rs.getString("role"),
                rs.getBoolean("enabled")
        ), username);
        if (list.isEmpty()) {
            throw new UsernameNotFoundException("User not found: " + username);
        }
        return list.get(0);
    }

    public void updateLastLogin(UUID userId) {
        jdbc.update("UPDATE app_user SET last_login_at = NOW() WHERE id = ?", userId);
    }

    public List<Map<String, Object>> listAssignees() {
        return jdbc.query("""
                SELECT id, username, display_name, role
                FROM app_user
                WHERE enabled = TRUE AND role IN ('ADMIN', 'OPERATOR')
                ORDER BY role, display_name
                """, (rs, rowNum) -> Map.of(
                "id", rs.getString("id"),
                "username", rs.getString("username"),
                "displayName", rs.getString("display_name"),
                "role", rs.getString("role")
        ));
    }
}
