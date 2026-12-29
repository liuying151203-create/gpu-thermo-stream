package com.thermostream.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

@ConfigurationProperties(prefix = "thermostream")
public class AppProperties {
    private KafkaProps kafka = new KafkaProps();
    private IngestProps ingest = new IngestProps();
    private Security security = new Security();
    private CorsProps cors = new CorsProps();
    private NotificationProps notification = new NotificationProps();
    private RetentionProps retention = new RetentionProps();

    public KafkaProps getKafka() {
        return kafka;
    }

    public void setKafka(KafkaProps kafka) {
        this.kafka = kafka;
    }

    public IngestProps getIngest() {
        return ingest;
    }

    public void setIngest(IngestProps ingest) {
        this.ingest = ingest;
    }

    public Security getSecurity() { return security; }
    public void setSecurity(Security security) { this.security = security; }

    public CorsProps getCors() {
        return cors;
    }

    public void setCors(CorsProps cors) {
        this.cors = cors;
    }

    public NotificationProps getNotification() {
        return notification;
    }

    public void setNotification(NotificationProps notification) {
        this.notification = notification;
    }

    public RetentionProps getRetention() {
        return retention;
    }

    public void setRetention(RetentionProps retention) {
        this.retention = retention;
    }

    public static class KafkaProps {
        private String telemetryTopic = "thermostream.telemetry.v1";
        private String dlqTopic = "thermostream.telemetry.dlq.v1";
        private int partitions = 12;

        public String getTelemetryTopic() {
            return telemetryTopic;
        }

        public void setTelemetryTopic(String telemetryTopic) {
            this.telemetryTopic = telemetryTopic;
        }

        public String getDlqTopic() {
            return dlqTopic;
        }

        public void setDlqTopic(String dlqTopic) {
            this.dlqTopic = dlqTopic;
        }

        public int getPartitions() {
            return partitions;
        }

        public void setPartitions(int partitions) {
            this.partitions = partitions;
        }
    }

    public static class IngestProps {
        private int batchFlushSize = 200;
        private long batchFlushIntervalMs = 500;
        private long offlineScanIntervalMs = 5000;
        private long maxClockSkewMs = 60_000L;
        private long ingestBrokerAckTimeoutMs = 5_000L;
        private long dlqAckTimeoutMs = 5_000L;
        private int retiredBootHistorySize = 32;
        private int maxCachedDeviceSnapshots = 10_000;
        private long snapshotIdleTtlMs = 1_800_000L;
        private double defaultMinSpanSec = 0;

        public long getMaxClockSkewMs() { return maxClockSkewMs; }
        public void setMaxClockSkewMs(long value) { maxClockSkewMs = value; }

        public long getIngestBrokerAckTimeoutMs() { return ingestBrokerAckTimeoutMs; }
        public void setIngestBrokerAckTimeoutMs(long value) { ingestBrokerAckTimeoutMs = value; }

        public long getDlqAckTimeoutMs() { return dlqAckTimeoutMs; }
        public void setDlqAckTimeoutMs(long value) { dlqAckTimeoutMs = value; }

        public int getRetiredBootHistorySize() { return retiredBootHistorySize; }
        public void setRetiredBootHistorySize(int value) { retiredBootHistorySize = value; }

        public int getMaxCachedDeviceSnapshots() { return maxCachedDeviceSnapshots; }
        public void setMaxCachedDeviceSnapshots(int value) { maxCachedDeviceSnapshots = value; }

        public long getSnapshotIdleTtlMs() { return snapshotIdleTtlMs; }
        public void setSnapshotIdleTtlMs(long value) { snapshotIdleTtlMs = value; }

        public double getDefaultMinSpanSec() { return defaultMinSpanSec; }
        public void setDefaultMinSpanSec(double value) { defaultMinSpanSec = value; }

        public int getBatchFlushSize() {
            return batchFlushSize;
        }

        public void setBatchFlushSize(int batchFlushSize) {
            this.batchFlushSize = batchFlushSize;
        }

        public long getBatchFlushIntervalMs() {
            return batchFlushIntervalMs;
        }

        public void setBatchFlushIntervalMs(long batchFlushIntervalMs) {
            this.batchFlushIntervalMs = batchFlushIntervalMs;
        }

        public long getOfflineScanIntervalMs() {
            return offlineScanIntervalMs;
        }

        public void setOfflineScanIntervalMs(long offlineScanIntervalMs) {
            this.offlineScanIntervalMs = offlineScanIntervalMs;
        }
    }

    public static class Security {
        private List<String> trustedProxies = List.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");
        private boolean strictProd;

        public List<String> getTrustedProxies() { return trustedProxies; }
        public void setTrustedProxies(List<String> value) { trustedProxies = value; }
        public boolean isStrictProd() { return strictProd; }
        public void setStrictProd(boolean value) { strictProd = value; }
    }

    @Component
    @Profile("prod")
    @DependsOnDatabaseInitialization
    static class ProductionGuard {
        ProductionGuard(Environment env, AppProperties props, JdbcTemplate jdbc) {
            if (!props.getSecurity().isStrictProd()) {
                throw new IllegalStateException("Production requires thermostream.security.strict-prod");
            }
            String password = env.getRequiredProperty("POSTGRES_PASSWORD");
            if (password.isBlank() || "thermostream_dev".equals(password)) {
                throw new IllegalStateException("Set a non-default POSTGRES_PASSWORD");
            }
            if (env.getRequiredProperty("KAFKA_BOOTSTRAP_SERVERS").isBlank()) {
                throw new IllegalStateException("Set KAFKA_BOOTSTRAP_SERVERS");
            }
            if (env.getRequiredProperty("THERMOSTREAM_ALLOWED_ORIGINS").isBlank()
                    || props.getCors().getAllowedOrigins().stream().anyMatch(s -> s.isBlank() || s.contains("*"))) {
                throw new IllegalStateException("Set explicit THERMOSTREAM_ALLOWED_ORIGINS");
            }
            // Check V2's public credentials after Flyway, before the server starts accepting requests.
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (
                        SELECT 1 FROM app_user u JOIN (VALUES
                            ('admin', 'admin123'), ('zhang_ops', 'ops123'),
                            ('li_ops', 'ops123'), ('viewer', 'viewer123')
                        ) AS seed(username, password) ON u.username = seed.username
                        WHERE u.enabled AND u.password_hash = crypt(seed.password, u.password_hash)
                    )
                    """, Boolean.class))) {
                throw new IllegalStateException("Rotate or disable enabled V2 default accounts before production startup");
            }
        }
    }

    public static class CorsProps {
        private List<String> allowedOrigins = List.of("http://127.0.0.1:5173", "http://localhost:5173");

        public List<String> getAllowedOrigins() {
            return allowedOrigins;
        }

        public void setAllowedOrigins(List<String> allowedOrigins) {
            this.allowedOrigins = allowedOrigins;
        }
    }

    public static class NotificationProps {
        private boolean webhookEnabled = false;
        private String webhookUrl = "";
        private long pollIntervalMs = 5000;
        private int maxRetries = 4;

        public boolean isWebhookEnabled() {
            return webhookEnabled;
        }

        public void setWebhookEnabled(boolean webhookEnabled) {
            this.webhookEnabled = webhookEnabled;
        }

        public String getWebhookUrl() {
            return webhookUrl;
        }

        public void setWebhookUrl(String webhookUrl) {
            this.webhookUrl = webhookUrl;
        }

        public long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public void setPollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
        }

        public int getMaxRetries() {
            return maxRetries;
        }

        public void setMaxRetries(int maxRetries) {
            this.maxRetries = maxRetries;
        }
    }

    public static class RetentionProps {
        private int rawTelemetryDays = 7;

        public int getRawTelemetryDays() {
            return rawTelemetryDays;
        }

        public void setRawTelemetryDays(int rawTelemetryDays) {
            this.rawTelemetryDays = rawTelemetryDays;
        }
    }
}
