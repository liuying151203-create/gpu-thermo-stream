-- Initial seed data for local operations & RBAC testing.
-- Passwords are stored as BCrypt hashes via pgcrypto crypt('...', gen_salt('bf', 10)):
--   admin      / admin123     (ADMIN)
--   zhang_ops  / ops123       (OPERATOR)
--   li_ops     / ops123       (OPERATOR)
--   viewer     / viewer123    (VIEWER)

INSERT INTO app_user (username, display_name, password_hash, role) VALUES
    ('admin', '刘颖（管理员）', crypt('admin123', gen_salt('bf', 10)), 'ADMIN'),
    ('zhang_ops', '张运维', crypt('ops123', gen_salt('bf', 10)), 'OPERATOR'),
    ('li_ops', '李值班', crypt('ops123', gen_salt('bf', 10)), 'OPERATOR'),
    ('viewer', '值班大屏只读', crypt('viewer123', gen_salt('bf', 10)), 'VIEWER');

-- Default Racks (real editable assets, not hardcoded in frontend)
INSERT INTO rack (code, name, room, rated_power_kw, cooling_type, total_units, notes) VALUES
    ('A01', '算力机柜 A01', 'DC-A', 40.00, 'LIQUID', 42, 'H100 训练集群'),
    ('A02', '算力机柜 A02', 'DC-A', 40.00, 'LIQUID', 42, 'H100 训练集群'),
    ('A03', '算力机柜 A03', 'DC-A', 36.00, 'HYBRID', 42, '重点热监控机柜'),
    ('B01', '推理机柜 B01', 'DC-B', 32.00, 'AIR', 42, 'A100 在线推理集群');

-- Default Global Alarm Rules (3 strictly bounded rule types)
INSERT INTO alarm_rule (name, rule_type, scope_type, scope_id, severity, enabled, notify_enabled, notify_min_severity, notify_repeat_min, notify_on_recovery, config_json, version) VALUES
    (
        '全局 GPU 静态高温告警',
        'HIGH_TEMPERATURE',
        'GLOBAL',
        NULL,
        'CRITICAL',
        TRUE,
        TRUE,
        'MAJOR',
        15,
        TRUE,
        '{"triggerThreshold": 85.0, "clearThreshold": 80.0, "triggerConsecutive": 3, "clearConsecutive": 3}'::jsonb,
        1
    ),
    (
        '全局 GPU 快速温升斜率预警',
        'THERMAL_SLOPE',
        'GLOBAL',
        NULL,
        'MAJOR',
        TRUE,
        TRUE,
        'MAJOR',
        30,
        TRUE,
        '{"windowSec": 30, "triggerThreshold": 0.40, "clearThreshold": 0.20, "triggerConsecutive": 3, "clearConsecutive": 3, "minSamples": 5}'::jsonb,
        1
    ),
    (
        '全局设备心跳超时离线告警',
        'DEVICE_OFFLINE',
        'GLOBAL',
        NULL,
        'WARNING',
        TRUE,
        TRUE,
        'WARNING',
        30,
        TRUE,
        '{"timeoutMultiplier": 1.0}'::jsonb,
        1
    );
