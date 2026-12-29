package com.thermostream.device;

import com.thermostream.audit.AuditService;
import com.thermostream.common.ApiException;
import com.thermostream.common.SecurityUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class DeviceService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long AUTH_CACHE_TTL_MS = 30_000L;
    private static final int MAX_AUTH_CACHE_SIZE = 10_000;
    private static final long LAST_USED_THROTTLE_MS = 30_000L;

    private final JdbcTemplate jdbc;
    private final AuditService audit;

    private record CachedAuth(AuthenticatedDevice device, long expiresAtMs) {
    }

    private final ConcurrentHashMap<String, CachedAuth> authCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastUsedUpdateMs = new ConcurrentHashMap<>();
    private final AtomicLong authCacheGeneration = new AtomicLong();
    private final Object authCacheWriteLock = new Object();

    public DeviceService(JdbcTemplate jdbc, AuditService audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private String generatePlainToken() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return "ts_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Transactional
    public Map<String, Object> createDeviceWithToken(String name, UUID rackId, String unitRange, String ipAddress,
                                                     String gpuModel, int gpuCount, String driverVersion,
                                                     int samplingIntervalSec, int offlineTimeoutSec, String notes) {
        UUID deviceId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO device (id, name, rack_id, unit_range, ip_address, gpu_model, gpu_count, driver_version,
                                    sampling_interval_sec, offline_timeout_sec, notes)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, deviceId, name.trim(), rackId, unitRange, ipAddress, gpuModel, gpuCount,
                driverVersion, samplingIntervalSec, offlineTimeoutSec, notes);

        // Pre-create physical GPU card placeholders (can be updated with real UUID on first report)
        for (int i = 0; i < gpuCount; i++) {
            String gpuUuid = "GPU-" + deviceId.toString().substring(0, 8) + "-" + i;
            jdbc.update("""
                    INSERT INTO gpu_card (device_id, gpu_uuid, gpu_index, model)
                    VALUES (?, ?, ?, ?)
                    """, deviceId, gpuUuid, i, gpuModel);
        }

        String plainToken = generatePlainToken();
        String prefix = plainToken.substring(0, 10) + "...";
        String hash = sha256Hex(plainToken);
        UUID actorId = SecurityUtils.currentUserOptional().map(u -> u.getId()).orElse(null);
        jdbc.update("""
                INSERT INTO device_credential (device_id, token_prefix, token_hash, status, created_by)
                VALUES (?, ?, ?, 'ACTIVE', ?)
                """, deviceId, prefix, hash, actorId);

        Map<String, Object> device = getDeviceSummary(deviceId).orElseThrow();
        audit.record("DEVICE_CREATED", "DEVICE", deviceId.toString(), name.trim(), null,
                Map.of("name", name.trim(), "rackId", rackId != null ? rackId.toString() : "", "gpuModel", gpuModel, "gpuCount", gpuCount));

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("device", device);
        res.put("accessToken", plainToken); // Plaintext returned ONCE only
        res.put("tokenPrefix", prefix);
        return res;
    }

    @Transactional
    public Map<String, Object> rotateToken(UUID deviceId) {
        List<String> lockedNames = jdbc.queryForList(
                "SELECT name FROM device WHERE id = ? AND archived_at IS NULL FOR UPDATE",
                String.class, deviceId);
        if (lockedNames.isEmpty()) {
            throw ApiException.notFound("DEVICE_NOT_FOUND", "设备不存在");
        }
        String deviceName = lockedNames.get(0);

        jdbc.update("""
                UPDATE device_credential SET status = 'REVOKED', revoked_at = NOW()
                WHERE device_id = ? AND status = 'ACTIVE'
                """, deviceId);
        String plainToken = generatePlainToken();
        String prefix = plainToken.substring(0, 10) + "...";
        UUID actorId = SecurityUtils.currentUserOptional().map(u -> u.getId()).orElse(null);
        jdbc.update("""
                INSERT INTO device_credential (device_id, token_prefix, token_hash, status, created_by)
                VALUES (?, ?, ?, 'ACTIVE', ?)
                """, deviceId, prefix, sha256Hex(plainToken), actorId);

        invalidateAuthCache(deviceId);
        audit.record("TOKEN_ROTATED", "DEVICE", deviceId.toString(), deviceName, null, Map.of("tokenPrefix", prefix));
        return Map.of("accessToken", plainToken, "tokenPrefix", prefix, "rotatedAt", Instant.now().toEpochMilli());
    }

    @Transactional
    public void revokeToken(UUID deviceId) {
        List<String> lockedNames = jdbc.queryForList(
                "SELECT name FROM device WHERE id = ? AND archived_at IS NULL FOR UPDATE",
                String.class, deviceId);
        if (lockedNames.isEmpty()) {
            throw ApiException.notFound("DEVICE_NOT_FOUND", "设备不存在");
        }
        String deviceName = lockedNames.get(0);

        jdbc.update("""
                UPDATE device_credential SET status = 'REVOKED', revoked_at = NOW()
                WHERE device_id = ? AND status = 'ACTIVE'
                """, deviceId);

        invalidateAuthCache(deviceId);
        audit.record("TOKEN_REVOKED", "DEVICE", deviceId.toString(), deviceName, null, Map.of("revoked", true));
    }

    public Optional<AuthenticatedDevice> authenticateByToken(String plainToken) {
        if (plainToken == null || plainToken.isBlank()) {
            return Optional.empty();
        }
        String hash = sha256Hex(plainToken.trim());
        long now = System.currentTimeMillis();

        CachedAuth cached = authCache.get(hash);
        if (cached != null) {
            if (cached.expiresAtMs() > now) {
                maybeTouchLastUsed(cached.device().credentialId(), now);
                return Optional.of(cached.device());
            }
            authCache.remove(hash, cached);
        }

        long genBefore = authCacheGeneration.get();

        List<AuthenticatedDevice> list = jdbc.query("""
                SELECT d.id, d.name, d.rack_id, r.code AS rack_code, d.monitoring_status, c.id AS cred_id, d.gpu_count
                FROM device_credential c
                JOIN device d ON d.id = c.device_id
                LEFT JOIN rack r ON r.id = d.rack_id
                WHERE c.token_hash = ? AND c.status = 'ACTIVE' AND d.archived_at IS NULL
                """, (rs, rowNum) -> new AuthenticatedDevice(
                UUID.fromString(rs.getString("id")),
                rs.getString("name"),
                rs.getString("rack_id") != null ? UUID.fromString(rs.getString("rack_id")) : null,
                rs.getString("rack_code"),
                rs.getString("monitoring_status"),
                UUID.fromString(rs.getString("cred_id")),
                rs.getInt("gpu_count")
        ), hash);
        if (list.isEmpty()) {
            return Optional.empty();
        }

        AuthenticatedDevice dev = list.get(0);
        putAuthCacheBounded(hash, new CachedAuth(dev, now + AUTH_CACHE_TTL_MS), now, genBefore);
        maybeTouchLastUsed(dev.credentialId(), now);
        return Optional.of(dev);
    }

    public void invalidateAuthCache(UUID deviceId) {
        if (deviceId == null) {
            return;
        }
        removeDeviceFromCache(deviceId);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    removeDeviceFromCache(deviceId);
                }
            });
        }
    }

    private void removeDeviceFromCache(UUID deviceId) {
        synchronized (authCacheWriteLock) {
            authCacheGeneration.incrementAndGet();
            authCache.entrySet().removeIf(e -> {
                if (deviceId.equals(e.getValue().device().id())) {
                    lastUsedUpdateMs.remove(e.getValue().device().credentialId());
                    return true;
                }
                return false;
            });
        }
    }

    private void putAuthCacheBounded(String hash, CachedAuth entry, long now, long genBefore) {
        synchronized (authCacheWriteLock) {
            if (authCacheGeneration.get() != genBefore) {
                return;
            }
            if (authCache.size() >= MAX_AUTH_CACHE_SIZE) {
                authCache.entrySet().removeIf(e -> e.getValue().expiresAtMs() <= now);
                if (authCache.size() >= MAX_AUTH_CACHE_SIZE) {
                    Iterator<String> it = authCache.keySet().iterator();
                    int toRemove = authCache.size() - MAX_AUTH_CACHE_SIZE + 1;
                    while (it.hasNext() && toRemove-- > 0) {
                        it.next();
                        it.remove();
                    }
                }
            }
            authCache.put(hash, entry);
        }
    }

    private void maybeTouchLastUsed(UUID credentialId, long now) {
        AtomicBoolean shouldUpdate = new AtomicBoolean(false);
        lastUsedUpdateMs.compute(credentialId, (id, prev) -> {
            if (prev == null || (now - prev) >= LAST_USED_THROTTLE_MS) {
                shouldUpdate.set(true);
                return now;
            }
            return prev;
        });
        if (shouldUpdate.get()) {
            if (lastUsedUpdateMs.size() > MAX_AUTH_CACHE_SIZE) {
                lastUsedUpdateMs.entrySet().removeIf(e -> (now - e.getValue()) >= LAST_USED_THROTTLE_MS * 2);
            }
            jdbc.update("UPDATE device_credential SET last_used_at = NOW() WHERE id = ?", credentialId);
        }
    }

    public record AuthenticatedDevice(UUID id, String name, UUID rackId, String rackCode, String monitoringStatus, UUID credentialId, int gpuCount) {
    }

    public Optional<Map<String, Object>> getDeviceSummary(UUID id) {
        List<Map<String, Object>> list = jdbc.query("""
                WITH gpu_stats AS (
                    SELECT device_id,
                           MAX(temperature_c) AS max_temp_c,
                           MAX(slope_c_per_sec) AS max_slope,
                           COALESCE(SUM(power_w), 0) AS total_gpu_power_w
                    FROM telemetry_latest
                    WHERE device_id = ?
                    GROUP BY device_id
                ),
                alarm_stats AS (
                    SELECT device_id,
                           COUNT(*) AS active_alarm_count
                    FROM alarm
                    WHERE device_id = ? AND cleared_at IS NULL
                    GROUP BY device_id
                )
                SELECT d.id, d.name, d.rack_id, r.code AS rack_code, d.unit_range, d.ip_address,
                       d.gpu_model, d.gpu_count, d.driver_version, d.sampling_interval_sec, d.offline_timeout_sec,
                       d.connectivity_status, d.health_status, d.monitoring_status,
                       d.maintenance_until, d.maintenance_reason, d.suppress_critical_notify,
                       d.last_received_at, d.last_sampled_at, d.notes, d.created_at,
                       gs.max_temp_c,
                       gs.max_slope,
                       COALESCE(gs.total_gpu_power_w, 0) AS total_gpu_power_w,
                       COALESCE(als.active_alarm_count, 0) AS active_alarm_count
                FROM device d
                LEFT JOIN rack r ON r.id = d.rack_id
                LEFT JOIN gpu_stats gs ON gs.device_id = d.id
                LEFT JOIN alarm_stats als ON als.device_id = d.id
                WHERE d.id = ? AND d.archived_at IS NULL
                """, (rs, rowNum) -> mapDeviceRow(rs), id, id, id);
        return list.stream().findFirst();
    }

    public static Map<String, Object> mapDeviceRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("name", rs.getString("name"));
        m.put("rackId", rs.getString("rack_id"));
        m.put("rackCode", rs.getString("rack_code"));
        m.put("unitRange", rs.getString("unit_range"));
        m.put("ipAddress", rs.getString("ip_address"));
        m.put("gpuModel", rs.getString("gpu_model"));
        m.put("gpuCount", rs.getInt("gpu_count"));
        m.put("driverVersion", rs.getString("driver_version"));
        m.put("samplingIntervalSec", rs.getInt("sampling_interval_sec"));
        m.put("offlineTimeoutSec", rs.getInt("offline_timeout_sec"));
        m.put("connectivityStatus", rs.getString("connectivity_status"));
        m.put("healthStatus", rs.getString("health_status"));
        m.put("monitoringStatus", rs.getString("monitoring_status"));
        Timestamp maintUntil = rs.getTimestamp("maintenance_until");
        m.put("maintenanceUntil", maintUntil != null ? maintUntil.getTime() : null);
        m.put("maintenanceReason", rs.getString("maintenance_reason"));
        m.put("suppressCriticalNotify", rs.getBoolean("suppress_critical_notify"));
        Timestamp lastRecv = rs.getTimestamp("last_received_at");
        Timestamp lastSamp = rs.getTimestamp("last_sampled_at");
        m.put("lastReceivedAt", lastRecv != null ? lastRecv.getTime() : null);
        m.put("lastSampledAt", lastSamp != null ? lastSamp.getTime() : null);
        m.put("notes", rs.getString("notes"));
        Object maxTemp = rs.getObject("max_temp_c");
        Object maxSlope = rs.getObject("max_slope");
        m.put("maxTempC", maxTemp != null ? round1(((Number) maxTemp).doubleValue()) : null);
        m.put("maxSlope", maxSlope != null ? round2(((Number) maxSlope).doubleValue()) : null);
        m.put("totalGpuPowerW", maxTemp != null ? Math.round(rs.getDouble("total_gpu_power_w")) : null);
        m.put("activeAlarmCount", rs.getInt("active_alarm_count"));
        Timestamp createdAt = rs.getTimestamp("created_at");
        m.put("createdAt", createdAt != null ? createdAt.getTime() : null);
        return m;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
