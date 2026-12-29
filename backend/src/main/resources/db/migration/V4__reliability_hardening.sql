CREATE TABLE IF NOT EXISTS alarm_rule_state (
    id INT PRIMARY KEY CHECK (id = 1),
    epoch BIGINT NOT NULL DEFAULT 1,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
INSERT INTO alarm_rule_state (id, epoch) VALUES (1, 1) ON CONFLICT (id) DO NOTHING;

-- AlarmRuleService may clear alarms before it increments the epoch. Serialize
-- before the rule write so that the clear sees all earlier consumer commits.
-- The service remains the sole owner of the epoch increment.
CREATE OR REPLACE FUNCTION lock_alarm_rule_state() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM epoch FROM alarm_rule_state WHERE id = 1 FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Missing alarm_rule_state singleton';
    END IF;
    RETURN NULL;
END;
$$;

CREATE OR REPLACE TRIGGER lock_alarm_rule_state_before_write
    BEFORE INSERT OR UPDATE OR DELETE ON alarm_rule
    FOR EACH STATEMENT EXECUTE FUNCTION lock_alarm_rule_state();
