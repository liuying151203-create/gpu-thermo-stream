-- ThermoStream v1 Core Schema (12 Core Tables)
-- Design aligned with architectural review:
--   * Rack -> Device -> GPU Card hierarchy (prevents 1 hot GPU from being hidden by average)
--   * Device 3-dimensional status: connectivity / health / monitoring
--   * Alarm status derived from ack_at & cleared_at timestamps (no contradictory booleans)
--   * Partial unique index uk_alarm_active_fingerprint for active alarm deduplication
--   * Separate action_version (for operator claims/acks/clears) from telemetry updates
--   * RANGE-partitioned telemetry history table + separate telemetry_latest snapshot table

CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- 1. Users & Roles (ADMIN / OPERATOR / VIEWER)
CREATE TABLE app_user (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    username        VARCHAR(64) NOT NULL UNIQUE,
    display_name    VARCHAR(64) NOT NULL,
    password_hash   VARCHAR(128) NOT NULL,
    role            VARCHAR(16) NOT NULL CHECK (role IN ('ADMIN', 'OPERATOR', 'VIEWER')),
    enabled         BOOLEAN NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_login_at   TIMESTAMPTZ
);

-- 2. Racks (Assets)
CREATE TABLE rack (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code            VARCHAR(32) NOT NULL UNIQUE,
    name            VARCHAR(128) NOT NULL,
    room            VARCHAR(64) NOT NULL DEFAULT 'DC-A',
    rated_power_kw  NUMERIC(8,2) NOT NULL DEFAULT 30.00,
    cooling_type    VARCHAR(16) NOT NULL DEFAULT 'AIR' CHECK (cooling_type IN ('AIR', 'LIQUID', 'HYBRID')),
    total_units     INT NOT NULL DEFAULT 42,
    notes           TEXT,
    archived_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- 3. GPU Servers (Devices)
CREATE TABLE device (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name                    VARCHAR(64) NOT NULL UNIQUE,
    rack_id                 UUID REFERENCES rack(id),
    unit_range              VARCHAR(32),
    ip_address              VARCHAR(45),
    gpu_model               VARCHAR(64) NOT NULL DEFAULT 'H100 SXM5',
    gpu_count               INT NOT NULL DEFAULT 8 CHECK (gpu_count BETWEEN 1 AND 16),
    driver_version          VARCHAR(32),
    sampling_interval_sec   INT NOT NULL DEFAULT 1 CHECK (sampling_interval_sec BETWEEN 1 AND 60),
    offline_timeout_sec     INT NOT NULL DEFAULT 30 CHECK (offline_timeout_sec BETWEEN 5 AND 3600),
    connectivity_status     VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN' CHECK (connectivity_status IN ('ONLINE', 'OFFLINE', 'UNKNOWN')),
    health_status           VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN' CHECK (health_status IN ('NORMAL', 'WARNING', 'CRITICAL', 'UNKNOWN')),
    monitoring_status       VARCHAR(16) NOT NULL DEFAULT 'ENABLED' CHECK (monitoring_status IN ('ENABLED', 'DISABLED', 'MAINTENANCE')),
    maintenance_until       TIMESTAMPTZ,
    maintenance_reason      VARCHAR(256),
    suppress_critical_notify BOOLEAN NOT NULL DEFAULT FALSE,
    last_received_at        TIMESTAMPTZ,
    last_sampled_at         TIMESTAMPTZ,
    last_boot_id            VARCHAR(64),
    last_sequence           BIGINT,
    notes                   TEXT,
    archived_at             TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_device_rack ON device(rack_id) WHERE archived_at IS NULL;
CREATE INDEX idx_device_connectivity ON device(connectivity_status) WHERE archived_at IS NULL;

-- 4. Device Credentials (SHA-256 hash stored, plaintext shown once on create/rotate)
CREATE TABLE device_credential (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    device_id       UUID NOT NULL REFERENCES device(id),
    token_prefix    VARCHAR(16) NOT NULL,
    token_hash      CHAR(64) NOT NULL UNIQUE,
    status          VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'REVOKED')),
    created_by      UUID REFERENCES app_user(id),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at      TIMESTAMPTZ,
    last_used_at    TIMESTAMPTZ
);

CREATE INDEX idx_device_cred_active ON device_credential(device_id) WHERE status = 'ACTIVE';

-- 5. Physical GPU Cards (telemetry & thermal alarm entity)
CREATE TABLE gpu_card (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    device_id       UUID NOT NULL REFERENCES device(id),
    gpu_uuid        VARCHAR(128) NOT NULL UNIQUE,
    gpu_index       INT NOT NULL,
    model           VARCHAR(64),
    memory_total_mb INT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    UNIQUE (device_id, gpu_index)
);

CREATE INDEX idx_gpu_card_device ON gpu_card(device_id);

-- 6. Historical Telemetry (Wide table, RANGE partitioned by sampled_at)
CREATE TABLE telemetry (
    device_id           UUID NOT NULL,
    gpu_id              UUID NOT NULL,
    sampled_at          TIMESTAMPTZ NOT NULL,
    received_at         TIMESTAMPTZ NOT NULL,
    temperature_c       REAL NOT NULL,
    power_w             REAL NOT NULL,
    memory_used_pct     REAL,
    fan_rpm             INT,
    slope_c_per_sec     REAL,
    boot_id             VARCHAR(64),
    sequence_no         BIGINT,
    message_id          UUID
) PARTITION BY RANGE (sampled_at);

-- Default fallback partition + current & next month partitions
CREATE TABLE telemetry_default PARTITION OF telemetry DEFAULT;
CREATE INDEX idx_telemetry_gpu_ts ON telemetry(gpu_id, sampled_at DESC);
CREATE INDEX idx_telemetry_device_ts ON telemetry(device_id, sampled_at DESC);

-- 7. Latest Telemetry Snapshot (1 row per GPU card, guarded against out-of-order overwrite)
CREATE TABLE telemetry_latest (
    gpu_id              UUID PRIMARY KEY REFERENCES gpu_card(id),
    device_id           UUID NOT NULL REFERENCES device(id),
    sampled_at          TIMESTAMPTZ NOT NULL,
    received_at         TIMESTAMPTZ NOT NULL,
    temperature_c       REAL NOT NULL,
    power_w             REAL NOT NULL,
    memory_used_pct     REAL,
    fan_rpm             INT,
    slope_c_per_sec     REAL,
    boot_id             VARCHAR(64),
    sequence_no         BIGINT
);

CREATE INDEX idx_telemetry_latest_device ON telemetry_latest(device_id);

-- 8. Alarm Rules (strictly 3 rule types, 1 active rule per scope+type)
CREATE TABLE alarm_rule (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name                    VARCHAR(128) NOT NULL,
    rule_type               VARCHAR(32) NOT NULL CHECK (rule_type IN ('HIGH_TEMPERATURE', 'THERMAL_SLOPE', 'DEVICE_OFFLINE')),
    scope_type              VARCHAR(16) NOT NULL CHECK (scope_type IN ('GLOBAL', 'RACK', 'DEVICE')),
    scope_id                UUID,
    severity                VARCHAR(16) NOT NULL CHECK (severity IN ('CRITICAL', 'MAJOR', 'MINOR', 'WARNING', 'INDETERMINATE')),
    enabled                 BOOLEAN NOT NULL DEFAULT TRUE,
    notify_enabled          BOOLEAN NOT NULL DEFAULT TRUE,
    notify_min_severity     VARCHAR(16) NOT NULL DEFAULT 'MAJOR',
    notify_repeat_min       INT NOT NULL DEFAULT 30,
    notify_on_recovery      BOOLEAN NOT NULL DEFAULT TRUE,
    config_json             JSONB NOT NULL,
    version                 INT NOT NULL DEFAULT 1,
    archived_at             TIMESTAMPTZ,
    updated_by              UUID REFERENCES app_user(id),
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Enforce max 1 non-archived rule per (rule_type, scope_type, scope_id)
CREATE UNIQUE INDEX uk_alarm_rule_scope_type
    ON alarm_rule (rule_type, scope_type, COALESCE(scope_id, '00000000-0000-0000-0000-000000000000'::uuid))
    WHERE archived_at IS NULL;

-- 9. Alarms (status computed from ack_at & cleared_at; action_version isolated from telemetry updates)
CREATE TABLE alarm (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    fingerprint             VARCHAR(256) NOT NULL,
    device_id               UUID NOT NULL REFERENCES device(id),
    gpu_id                  UUID REFERENCES gpu_card(id),
    rule_id                 UUID REFERENCES alarm_rule(id),
    rule_type               VARCHAR(32) NOT NULL,
    severity                VARCHAR(16) NOT NULL CHECK (severity IN ('CRITICAL', 'MAJOR', 'MINOR', 'WARNING', 'INDETERMINATE')),
    title                   VARCHAR(256) NOT NULL,
    -- Immutable snapshots at trigger time
    device_name_snapshot    VARCHAR(64) NOT NULL,
    rack_code_snapshot      VARCHAR(32),
    gpu_label_snapshot      VARCHAR(64),
    rule_name_snapshot      VARCHAR(128) NOT NULL,
    rule_version_snapshot   INT NOT NULL DEFAULT 1,
    rule_config_snapshot    JSONB NOT NULL,
    -- Dynamic peak / occurrence metrics (updated WITHOUT touching action_version!)
    started_at              TIMESTAMPTZ NOT NULL,
    last_triggered_at       TIMESTAMPTZ NOT NULL,
    occurrence_count        BIGINT NOT NULL DEFAULT 1,
    trigger_temp_c          REAL,
    peak_temp_c             REAL,
    trigger_slope           REAL,
    peak_slope              REAL,
    -- Matched lead time ONLY when subsequent HIGH_TEMPERATURE alarm fires on same GPU
    related_alarm_id        UUID REFERENCES alarm(id),
    lead_time_sec           INT,
    -- Operator workflow fields (guarded by action_version)
    assignee_id             UUID REFERENCES app_user(id),
    assigned_at             TIMESTAMPTZ,
    ack_at                  TIMESTAMPTZ,
    ack_by                  UUID REFERENCES app_user(id),
    cleared_at              TIMESTAMPTZ,
    cleared_by              UUID REFERENCES app_user(id),
    clear_reason            VARCHAR(32) CHECK (clear_reason IN ('AUTO_RECOVERY', 'MANUAL_CLEAR', 'RULE_DISABLED', 'DEVICE_ARCHIVED')),
    action_version          BIGINT NOT NULL DEFAULT 0,
    suppressed              BOOLEAN NOT NULL DEFAULT FALSE,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Critical guarantee: at most 1 ACTIVE (uncleared) alarm per fingerprint
CREATE UNIQUE INDEX uk_alarm_active_fingerprint
    ON alarm (fingerprint)
    WHERE cleared_at IS NULL;

CREATE INDEX idx_alarm_active_severity ON alarm(severity, started_at DESC) WHERE cleared_at IS NULL;
CREATE INDEX idx_alarm_device_time ON alarm(device_id, started_at DESC);
CREATE INDEX idx_alarm_gpu_time ON alarm(gpu_id, started_at DESC) WHERE gpu_id IS NOT NULL;

-- 10. Alarm Events / Activity Timeline & Comments
CREATE TABLE alarm_event (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_id        UUID NOT NULL REFERENCES alarm(id),
    event_type      VARCHAR(32) NOT NULL,
    actor_id        UUID REFERENCES app_user(id),
    actor_name      VARCHAR(64) NOT NULL,
    message         TEXT NOT NULL,
    metadata_json   JSONB,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_alarm_event_alarm ON alarm_event(alarm_id, created_at ASC);

-- 11. Audit Logs (immutable append-only)
CREATE TABLE audit_log (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_id        UUID REFERENCES app_user(id),
    actor_name      VARCHAR(64) NOT NULL,
    action          VARCHAR(64) NOT NULL,
    entity_type     VARCHAR(32) NOT NULL,
    entity_id       VARCHAR(64),
    entity_name     VARCHAR(128),
    result          VARCHAR(16) NOT NULL CHECK (result IN ('SUCCESS', 'FAILURE')),
    client_ip       VARCHAR(64),
    before_json     JSONB,
    after_json      JSONB,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_audit_log_time ON audit_log(created_at DESC);
CREATE INDEX idx_audit_log_entity ON audit_log(entity_type, entity_id);

-- 12. Notification Outbox (reliable webhook delivery with retry & dedup)
CREATE TABLE notification_outbox (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    alarm_id        UUID NOT NULL REFERENCES alarm(id),
    event_kind      VARCHAR(32) NOT NULL CHECK (event_kind IN ('TRIGGERED', 'REMINDER', 'RECOVERED')),
    channel         VARCHAR(32) NOT NULL DEFAULT 'WEBHOOK',
    payload_json    JSONB NOT NULL,
    status          VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'SKIPPED', 'FAILED')),
    attempt_count   INT NOT NULL DEFAULT 0,
    next_retry_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error      TEXT,
    sent_at         TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_notification_pending ON notification_outbox(next_retry_at) WHERE status = 'PENDING';
CREATE INDEX idx_notification_alarm ON notification_outbox(alarm_id, created_at DESC);

-- Helper: Create monthly telemetry partition if needed
DO $$
DECLARE
    m_start TIMESTAMPTZ := date_trunc('month', NOW());
    m_next  TIMESTAMPTZ := date_trunc('month', NOW() + interval '1 month');
    m_end   TIMESTAMPTZ := date_trunc('month', NOW() + interval '2 month');
    p1_name TEXT := 'telemetry_' || to_char(m_start, 'YYYY_MM');
    p2_name TEXT := 'telemetry_' || to_char(m_next, 'YYYY_MM');
BEGIN
    IF to_regclass('public.' || p1_name) IS NULL THEN
        EXECUTE format('CREATE TABLE %I PARTITION OF telemetry FOR VALUES FROM (%L) TO (%L)', p1_name, m_start, m_next);
    END IF;
    IF to_regclass('public.' || p2_name) IS NULL THEN
        EXECUTE format('CREATE TABLE %I PARTITION OF telemetry FOR VALUES FROM (%L) TO (%L)', p2_name, m_next, m_end);
    END IF;
END $$;
