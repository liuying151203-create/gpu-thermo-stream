"""Concurrent alarm claim test with threading.Barrier on an isolated temporary test alarm."""
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

from common import (
    ADMIN_PASS,
    ADMIN_USER,
    AuthSession,
    CREDS_FILE,
    ingest_telemetry,
    load_bench_devices,
)


def create_unclaimed_test_alarm(admin_session):
    """Always create an isolated unclaimed HIGH_TEMPERATURE alarm on GPU 7 of bench_devices[0]."""
    devices = load_bench_devices(CREDS_FILE)
    if not devices:
        raise SystemExit("Run register_devices.py first (.bench_devices.json is missing).")
    dev = devices[0]
    gpu_count = int(dev.get("gpuCount", 8))
    target_idx = gpu_count - 1
    boot_id = f"claim-{uuid.uuid4().hex[:8]}"
    start_ms = int(time.time() * 1000)

    # Ensure GPU 7 is not already carrying an active alarm from an interrupted test
    existing = admin_session.get(f"/api/v1/alarms?deviceId={dev['id']}&activeOnly=true&page=1&size=50")
    for a in existing.get("items", []):
        if a.get("ruleType") == "HIGH_TEMPERATURE" and a.get("gpuLabel") == f"GPU {target_idx}":
            admin_session.post(f"/api/v1/alarms/{a['id']}/clear", {"expectedVersion": a["actionVersion"]})

    for seq in range(1, 5):
        gpus = []
        for gi in range(gpu_count):
            temp = 91.0 if gi == target_idx else 62.0
            gpus.append({
                "gpuUuid": f"GPU-{dev['id'][:8]}-{gi}",
                "gpuIndex": gi,
                "temperatureC": temp,
                "powerW": 450.0 if gi == target_idx else 280.0,
                "memoryUsedPct": 70.0,
                "fanRpm": 4500,
            })
        ingest_telemetry(dev["accessToken"], {
            "messageId": str(uuid.uuid4()),
            "bootId": boot_id,
            "sequence": seq,
            "sampledAt": int(time.time() * 1000),
            "gpus": gpus,
        })
        time.sleep(0.15)

    deadline = time.time() + 6.0
    while time.time() <= deadline:
        res = admin_session.get(f"/api/v1/alarms?deviceId={dev['id']}&activeOnly=true&page=1&size=50")
        found = next(
            (
                a for a in res.get("items", [])
                if not a.get("assigneeId")
                and a.get("ruleType") == "HIGH_TEMPERATURE"
                and a.get("gpuLabel") == f"GPU {target_idx}"
                and a.get("startedAt", 0) >= start_ms - 1000
            ),
            None,
        )
        if found:
            return found
        time.sleep(0.25)

    raise SystemExit("Failed to trigger isolated unclaimed test alarm for concurrent_claim.py.")


def main():
    concurrency = int(sys.argv[1]) if len(sys.argv) > 1 else 20
    admin = AuthSession()
    admin.login(ADMIN_USER, ADMIN_PASS)

    target = create_unclaimed_test_alarm(admin)
    alarm_id = target["id"]
    ver = int(target["actionVersion"])

    try:
        print(f"Testing {concurrency}-way barrier-synchronized claim on isolated alarm {alarm_id} (actionVersion={ver})")

        creds = [("admin", "admin123"), ("zhang_ops", "ops123"), ("li_ops", "ops123")]
        sessions = []
        for i in range(concurrency):
            s = AuthSession()
            s.login(*creds[i % len(creds)])
            sessions.append(s)

        barrier = threading.Barrier(concurrency)

        def attempt(sess):
            barrier.wait(timeout=10)
            return sess.post(f"/api/v1/alarms/{alarm_id}/claim", {"expectedVersion": ver}, allow_error=True)

        with ThreadPoolExecutor(max_workers=concurrency) as pool:
            results = list(pool.map(attempt, sessions))

        ok = [r for r in results if r[0] == 200]
        conflicts = [r for r in results if r[0] == 409]
        other = [r for r in results if r[0] not in (200, 409)]
        print(f"Result: 200 OK = {len(ok)}, 409 Conflict = {len(conflicts)}, Other = {len(other)}")

        assert len(ok) == 1, f"Expected 1 HTTP 200, got {len(ok)} (other={other})"
        assert len(conflicts) == concurrency - 1, f"Expected {concurrency - 1} HTTP 409, got {len(conflicts)}"
        assert len(other) == 0, f"Unexpected non-200/409 statuses: {other}"

        winner_body = ok[0][1]
        assert winner_body.get("actionVersion") == ver + 1, (
            f"Expected actionVersion={ver + 1}, got {winner_body.get('actionVersion')}"
        )

        events = admin.get(f"/api/v1/alarms/{alarm_id}/events")
        claimed_events = [e for e in events if e.get("eventType") == "CLAIMED"]
        assert len(claimed_events) == 1, f"Expected exactly 1 CLAIMED event, got {len(claimed_events)}"
        print(
            f"PASS: 1x HTTP 200 + {len(conflicts)}x HTTP 409 | "
            f"winner={winner_body.get('assigneeName')} | actionVersion={ver}->{winner_body.get('actionVersion')} | CLAIMED=1"
        )
    finally:
        latest = admin.get(f"/api/v1/alarms/{alarm_id}")
        if not latest.get("clearedAt"):
            admin.post(f"/api/v1/alarms/{alarm_id}/clear", {"expectedVersion": latest["actionVersion"]})
            print(f"Cleaned up isolated test alarm {alarm_id}.")


if __name__ == "__main__":
    main()
