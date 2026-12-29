-- Keep the backfill and its consistency check on the same historical dataset.
LOCK TABLE telemetry IN SHARE MODE;
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM telemetry
        WHERE message_id IS NOT NULL
        GROUP BY device_id, message_id
        HAVING COUNT(DISTINCT (boot_id, sequence_no, sampled_at)) > 1
    ) THEN
        RAISE EXCEPTION 'Conflicting telemetry metadata for a device_id/message_id pair';
    END IF;
END $$;

CREATE TABLE processed_telemetry_message (
    device_id UUID NOT NULL REFERENCES device(id),
    message_id UUID NOT NULL,
    boot_id VARCHAR(64) NOT NULL,
    sequence_no BIGINT NOT NULL,
    sampled_at TIMESTAMPTZ NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    -- Exclude history-only messages when reconstructing live windows after a restart.
    accepted_current BOOLEAN NOT NULL DEFAULT TRUE,
    PRIMARY KEY (device_id, message_id)
);
CREATE INDEX idx_processed_msg_time ON processed_telemetry_message(processed_at);

INSERT INTO processed_telemetry_message
    (device_id, message_id, boot_id, sequence_no, sampled_at, processed_at)
SELECT DISTINCT ON (device_id, message_id)
       device_id, message_id, boot_id, sequence_no, sampled_at, received_at
FROM telemetry
WHERE message_id IS NOT NULL AND boot_id IS NOT NULL AND sequence_no IS NOT NULL
ORDER BY device_id, message_id, received_at ASC
ON CONFLICT (device_id, message_id) DO NOTHING;

WITH keep AS (
    SELECT DISTINCT ON (device_id) device_id, id
    FROM device_credential WHERE status = 'ACTIVE'
    ORDER BY device_id, created_at DESC, id DESC
)
UPDATE device_credential c
SET status = 'REVOKED', revoked_at = NOW()
FROM keep k
WHERE c.device_id = k.device_id AND c.status = 'ACTIVE' AND c.id <> k.id;

CREATE UNIQUE INDEX uk_device_cred_single_active ON device_credential(device_id)
    WHERE status = 'ACTIVE';

ALTER TABLE alarm_event ALTER COLUMN actor_name TYPE VARCHAR(128);
ALTER TABLE alarm ADD COLUMN IF NOT EXISTS boot_id_snapshot VARCHAR(64);

ALTER TABLE notification_outbox
    ADD COLUMN notification_id UUID NOT NULL DEFAULT gen_random_uuid(),
    ADD COLUMN lease_owner VARCHAR(64),
    ADD COLUMN lease_expires_at TIMESTAMPTZ,
    ADD CONSTRAINT uq_notification_outbox_notification_id UNIQUE (notification_id),
    DROP CONSTRAINT notification_outbox_status_check,
    ADD CONSTRAINT notification_outbox_status_check
        CHECK (status IN ('PENDING', 'PROCESSING', 'RETRY', 'SENT', 'SKIPPED', 'FAILED'));

DROP INDEX idx_notification_pending;
CREATE INDEX idx_notification_poll ON notification_outbox(next_retry_at)
    WHERE status IN ('PENDING', 'RETRY');
CREATE INDEX idx_notification_lease ON notification_outbox(lease_expires_at)
    WHERE status = 'PROCESSING';

CREATE INDEX idx_telemetry_sampled_brin ON telemetry USING BRIN (sampled_at);
CREATE INDEX idx_alarm_active_device ON alarm(device_id, severity) WHERE cleared_at IS NULL;
CREATE INDEX idx_device_offline_scan ON device(last_received_at)
    WHERE archived_at IS NULL AND monitoring_status <> 'DISABLED' AND connectivity_status <> 'OFFLINE';
