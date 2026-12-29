"""Thermal ramp injection script: ramps GPU 0 from 62°C -> 90°C then cools to 72°C to verify
THERMAL_SLOPE early warning, HIGH_TEMPERATURE alarm, REAL leadTimeSec linking, and AUTO_RECOVERY."""
import argparse
import time
import uuid

from common import (
    ADMIN_PASS,
    ADMIN_USER,
    AuthSession,
    CREDS_FILE,
    ingest_telemetry,
    load_bench_devices,
)


def main():
    parser = argparse.ArgumentParser(description="Thermal ramp verification script.")
    parser.add_argument("device_idx", nargs="?", type=int, default=0, help="Device index in .bench_devices.json")
    args = parser.parse_args()

    devices = load_bench_devices(CREDS_FILE)
    if not devices:
        raise SystemExit(f"Run register_devices.py first (missing {CREDS_FILE})")
    dev = devices[args.device_idx]
    gpu_count = int(dev.get("gpuCount", 8))

    session = AuthSession()
    session.login(ADMIN_USER, ADMIN_PASS)

    boot_id = f"ramp-{uuid.uuid4().hex[:8]}-{int(time.time())}"
    ramp_start_ms = int(time.time() * 1000)
    print(f"Ramping GPU 0 on {dev['name']} (bootId={boot_id}, 62°C -> 90.5°C -> 72°C)...")

    # Phase 1: baseline (6 ticks), Phase 2: ramp +0.9°C/s (32 ticks), Phase 3: cool down (24 ticks)
    seq = 1
    temp = 62.0
    schedule = [("base", 6), ("ramp", 32), ("cool", 24)]
    for phase, steps in schedule:
        for _ in range(steps):
            if phase == "ramp":
                temp = min(90.5, temp + 0.9)
            elif phase == "cool":
                temp = max(72.0, temp - 1.2)
            gpus = []
            for gi in range(gpu_count):
                gt = temp if gi == 0 else 61.5 + (gi % 3) * 0.8
                gpus.append({
                    "gpuUuid": f"GPU-{dev['id'][:8]}-{gi}",
                    "gpuIndex": gi,
                    "temperatureC": round(gt, 1),
                    "powerW": round(280 + (gt - 55) * 10, 1),
                    "memoryUsedPct": 78.0 if gi == 0 else 55.0,
                    "fanRpm": int(3400 + max(0, gt - 50) * 130),
                })
            code, _, _ = ingest_telemetry(dev["accessToken"], {
                "messageId": str(uuid.uuid4()),
                "bootId": boot_id,
                "sequence": seq,
                "sampledAt": int(time.time() * 1000),
                "gpus": gpus,
            })
            print(f"[{phase}] seq={seq:02d} gpu0={temp:.1f}°C -> HTTP {code}")
            seq += 1
            time.sleep(1.0)

    # Poll /api/v1/alarms until batch flush & auto-recovery settle
    deadline = time.time() + 10.0
    slope_alarm = None
    static_alarm = None
    while time.time() <= deadline:
        alarms = session.get(f"/api/v1/alarms?deviceId={dev['id']}&page=1&size=50").get("items", [])
        recent = [
            a for a in alarms
            if a.get("startedAt", 0) >= ramp_start_ms - 1000
            and a.get("gpuLabel") == "GPU 0"
        ]
        slope_alarm = next((a for a in recent if a.get("ruleType") == "THERMAL_SLOPE"), None)
        static_alarm = next((a for a in recent if a.get("ruleType") == "HIGH_TEMPERATURE"), None)
        if (
            slope_alarm
            and static_alarm
            and slope_alarm.get("relatedAlarmId") == static_alarm.get("id")
            and (slope_alarm.get("leadTimeSec") or 0) > 0
            and slope_alarm.get("clearReason") == "AUTO_RECOVERY"
            and static_alarm.get("clearReason") == "AUTO_RECOVERY"
        ):
            break
        time.sleep(0.5)

    assert slope_alarm is not None, "Expected THERMAL_SLOPE alarm to fire during thermal ramp"
    assert static_alarm is not None, "Expected HIGH_TEMPERATURE alarm to fire during thermal ramp"
    assert slope_alarm.get("relatedAlarmId") == static_alarm.get("id"), (
        f"Expected THERMAL_SLOPE.relatedAlarmId={static_alarm.get('id')}, got {slope_alarm.get('relatedAlarmId')}"
    )
    assert (slope_alarm.get("leadTimeSec") or 0) > 0, (
        f"Expected leadTimeSec > 0, got {slope_alarm.get('leadTimeSec')}"
    )
    assert slope_alarm.get("clearReason") == "AUTO_RECOVERY", (
        f"Expected THERMAL_SLOPE AUTO_RECOVERY, got {slope_alarm.get('clearReason')}"
    )
    assert static_alarm.get("clearReason") == "AUTO_RECOVERY", (
        f"Expected HIGH_TEMPERATURE AUTO_RECOVERY, got {static_alarm.get('clearReason')}"
    )

    print(
        f"PASS: THERMAL_SLOPE={slope_alarm['id'][:8]} linked HIGH_TEMPERATURE={static_alarm['id'][:8]} "
        f"with leadTimeSec={slope_alarm['leadTimeSec']}s and both AUTO_RECOVERY cleared."
    )


if __name__ == "__main__":
    main()
