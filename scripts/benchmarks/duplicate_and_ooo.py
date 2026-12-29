"""Duplicate message & out-of-order telemetry test script with API and PG verification."""
import time
import uuid

from common import (
    ADMIN_PASS,
    ADMIN_USER,
    AuthSession,
    CREDS_FILE,
    ingest_telemetry,
    load_bench_devices,
    pg_scalar,
)


def main():
    devices = load_bench_devices(CREDS_FILE)
    if not devices:
        raise SystemExit(f"Run register_devices.py first (missing {CREDS_FILE})")
    dev = devices[0]

    session = AuthSession()
    session.login(ADMIN_USER, ADMIN_PASS)
    before = session.get("/api/v1/pipeline/status")
    before_dup = before["dedup"]["duplicateDropped"]
    before_ooo = before["dedup"]["outOfOrderCount"]

    run_tag = uuid.uuid4().hex[:8]
    dup_boot_id = f"dedup-{run_tag}"
    ooo_boot_id = f"ooo-{run_tag}"

    now = int(time.time() * 1000)
    fixed_msg_id = str(uuid.uuid4())
    gpus = [{
        "gpuUuid": f"GPU-{dev['id'][:8]}-0",
        "gpuIndex": 0,
        "temperatureC": 66.6,
        "powerW": 310.0,
        "memoryUsedPct": 60.0,
        "fanRpm": 3800,
    }]

    # Send same messageId 5 times (expect >= 4 dedup drops)
    for i in range(5):
        code, _, _ = ingest_telemetry(dev["accessToken"], {
            "messageId": fixed_msg_id,
            "bootId": dup_boot_id,
            "sequence": 100,
            "sampledAt": now,
            "gpus": gpus,
        })
        assert code == 202, f"Expected HTTP 202 for dup {i + 1}, got {code}"
        print(f"[DUP {i + 1}/5] HTTP {code}")

    # Send fresh message on new bootId, then late message 30s older (must NOT overwrite telemetry_latest)
    code1, _, _ = ingest_telemetry(dev["accessToken"], {
        "messageId": str(uuid.uuid4()),
        "bootId": ooo_boot_id,
        "sequence": 200,
        "sampledAt": now + 2000,
        "gpus": [{**gpus[0], "temperatureC": 68.5}],
    })
    code2, _, _ = ingest_telemetry(dev["accessToken"], {
        "messageId": str(uuid.uuid4()),
        "bootId": ooo_boot_id,
        "sequence": 199,
        "sampledAt": now - 30000,
        "gpus": [{**gpus[0], "temperatureC": 99.9}],
    })
    assert code1 == 202 and code2 == 202
    print(f"[FRESH] HTTP {code1} (68.5°C) | [LATE -30s] HTTP {code2} (99.9°C must NOT overwrite latest)")

    # Poll pipeline status until batch consumer processes all 7 messages
    deadline = time.time() + 6.0
    after = before
    while time.time() <= deadline:
        after = session.get("/api/v1/pipeline/status")
        dup_delta = after["dedup"]["duplicateDropped"] - before_dup
        ooo_delta = after["dedup"]["outOfOrderCount"] - before_ooo
        if dup_delta >= 4 and ooo_delta >= 1:
            break
        time.sleep(0.25)

    dup_delta = after["dedup"]["duplicateDropped"] - before_dup
    ooo_delta = after["dedup"]["outOfOrderCount"] - before_ooo
    assert dup_delta >= 4, f"Expected dedup.duplicateDropped delta >= 4, got {dup_delta}"
    assert ooo_delta >= 1, f"Expected dedup.outOfOrderCount delta >= 1, got {ooo_delta}"

    # Verify /telemetry/latest kept 68.5°C (never overwritten by 99.9°C)
    latest = session.get(f"/api/v1/devices/{dev['id']}/telemetry/latest")
    gpu0 = next((g for g in latest if g["gpuIndex"] == 0), None)
    assert gpu0 is not None, "Missing GPU 0 in telemetry/latest"
    assert abs(float(gpu0["temperatureC"]) - 68.5) < 0.05, (
        f"Expected /latest GPU 0 temperatureC=68.5, got {gpu0['temperatureC']}"
    )

    # Verify PG idempotency: exactly 1 row in processed_telemetry_message and 1 row in telemetry for fixed_msg_id
    proc_cnt = pg_scalar(
        f"SELECT COUNT(*) FROM processed_telemetry_message WHERE device_id = '{dev['id']}' AND message_id = '{fixed_msg_id}'",
        int,
    )
    tel_cnt = pg_scalar(
        f"SELECT COUNT(*) FROM telemetry WHERE device_id = '{dev['id']}' AND message_id = '{fixed_msg_id}'",
        int,
    )
    assert proc_cnt == 1, f"Expected 1 processed_telemetry_message row for duplicate messageId, got {proc_cnt}"
    assert tel_cnt == 1, f"Expected 1 telemetry row for duplicate messageId, got {tel_cnt}"

    print(
        f"PASS: dedupDropped+={dup_delta}, outOfOrder+={ooo_delta}, "
        f"latest={gpu0['temperatureC']}°C, pg_rows={tel_cnt} (bootIds={dup_boot_id},{ooo_boot_id})"
    )


if __name__ == "__main__":
    main()
