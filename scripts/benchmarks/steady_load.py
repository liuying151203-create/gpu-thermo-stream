"""Steady-state & burst HTTP telemetry simulator (independent per-device worker pacing)."""
import argparse
import json
import os
import random
import time
import uuid
from concurrent.futures import ThreadPoolExecutor

from common import (
    ADMIN_PASS,
    ADMIN_USER,
    AuthSession,
    CREDS_FILE,
    LAST_25S_RUN_FILE,
    LAST_RUN_FILE,
    ingest_telemetry,
    load_bench_devices,
    wait_for_kafka_drain,
)


def send_one(dev, seq, boot_id, temp_offset=0.0):
    now = int(time.time() * 1000)
    gpu_count = int(dev.get("gpuCount", 8))
    gpus = []
    for idx in range(gpu_count):
        base = 58 + (sum(ord(c) for c in dev["name"]) % 10) + (idx % 3) * 1.4 + temp_offset
        temp = round(base + random.uniform(-1.2, 1.5), 1)
        gpus.append({
            "gpuUuid": f"GPU-{dev['id'][:8]}-{idx}",
            "gpuIndex": idx,
            "temperatureC": temp,
            "powerW": round(280 + (temp - 55) * 9.5 + random.uniform(-15, 20), 1),
            "memoryUsedPct": round(random.uniform(45, 92), 1),
            "fanRpm": int(3000 + max(0, temp - 50) * 120),
        })
    msg_id = str(uuid.uuid4())
    code, ms, _ = ingest_telemetry(dev["accessToken"], {
        "messageId": msg_id,
        "bootId": boot_id,
        "sequence": seq,
        "sampledAt": now,
        "gpus": gpus,
    })
    return code, ms, gpu_count


def run_device_worker(dev, boot_id, t_start, end_at, interval_sec):
    """Independent per-device pacer so slow responses on one device never stall other devices."""
    seq = 1
    tick = 0
    ok = 0
    err = 0
    gpu_points = 0
    latencies = []

    while time.perf_counter() < end_at:
        try:
            code, ms, gcount = send_one(dev, seq, boot_id)
            if code == 202:
                ok += 1
                gpu_points += gcount
                latencies.append(ms)
            else:
                err += 1
        except Exception as ex:
            err += 1
            print(f"[ERR] {dev['name']}: {ex}")
        seq += 1
        tick += 1
        next_deadline = t_start + tick * interval_sec
        sleep_for = next_deadline - time.perf_counter()
        if sleep_for > 0:
            if next_deadline > end_at:
                break
            time.sleep(sleep_for)
    return ok, err, gpu_points, latencies


def write_run_meta(path, meta):
    tmp_file = f"{path}.{os.getpid()}"
    with open(tmp_file, "w", encoding="utf-8") as f:
        json.dump(meta, f, indent=2)
    os.replace(tmp_file, path)


def main():
    parser = argparse.ArgumentParser(description="Steady-state & burst HTTP telemetry load generator.")
    parser.add_argument("duration_sec", nargs="?", type=float, default=60.0, help="Run duration in seconds")
    parser.add_argument("interval_sec", nargs="?", type=float, default=1.0, help="Tick interval per device in seconds")
    parser.add_argument("--wait-drain", action="store_true", help="Wait for Kafka lag == 0 after burst and assert <= 5.0s drain")
    parser.add_argument("--drain-timeout", type=float, default=5.0, help="Max seconds to wait for post-burst Kafka drain")
    parser.add_argument("--run-id", default=None, help="Optional runId for correlation in bootId and verification")
    args = parser.parse_args()

    devices = load_bench_devices(CREDS_FILE)
    if not devices:
        raise SystemExit(f"Run register_devices.py first (missing or empty {CREDS_FILE})")

    run_id = args.run_id or uuid.uuid4().hex[:8]
    boot_id = f"boot-{run_id}-{int(time.time())}"

    session = AuthSession()
    session.login(ADMIN_USER, ADMIN_PASS)
    before_status = session.get("/api/v1/pipeline/status")
    before_slope_alarms = before_status.get("alarmEngine", {}).get("created", 0)
    before_merged_alarms = before_status.get("alarmEngine", {}).get("merged", 0)

    t_start = time.perf_counter()
    end_at = t_start + args.duration_sec

    with ThreadPoolExecutor(max_workers=len(devices)) as pool:
        futs = [
            pool.submit(run_device_worker, d, boot_id, t_start, end_at, args.interval_sec)
            for d in devices
        ]
        results = [f.result() for f in futs]

    actual_elapsed_sec = max(0.001, time.perf_counter() - t_start)
    burst_completed_ms = int(time.time() * 1000)

    ok = sum(r[0] for r in results)
    err = sum(r[1] for r in results)
    gpu_points = sum(r[2] for r in results)
    latencies = sorted(ms for r in results for ms in r[3])

    p50 = latencies[len(latencies) // 2] if latencies else 0.0
    p99 = latencies[min(len(latencies) - 1, int(len(latencies) * 0.99))] if latencies else 0.0
    achieved_hz_per_dev = ok / (len(devices) * actual_elapsed_sec)
    print(
        f"Done: runId={run_id}, bootId={boot_id}, devices={len(devices)}, ok={ok}, err={err}, "
        f"gpu_points={gpu_points}, achievedHzPerDevice={achieved_hz_per_dev:.2f}Hz, "
        f"p50={p50:.1f}ms, p99={p99:.1f}ms"
    )

    drain_sec = None
    if args.wait_drain:
        after_status, drain_sec = wait_for_kafka_drain(
            session, burst_completed_ms, timeout_sec=args.drain_timeout
        )
        print(
            f"[DRAIN OK] kafka.lag=0 in {drain_sec:.2f}s "
            f"(collectionStatus={after_status['kafka']['collectionStatus']}, "
            f"dlqSent={after_status['kafka']['dlqSent']})"
        )
    else:
        time.sleep(1.0)
        after_status = session.get("/api/v1/pipeline/status")

    run_meta = {
        "runId": run_id,
        "bootId": boot_id,
        "durationSec": args.duration_sec,
        "intervalSec": args.interval_sec,
        "achievedHzPerDevice": round(achieved_hz_per_dev, 2),
        "devices": len(devices),
        "brokerAckedMessages": ok,
        "errors": err,
        "brokerAckedGpuPoints": gpu_points,
        "p50Ms": round(p50, 2),
        "p99Ms": round(p99, 2),
        "burstCompletedMs": burst_completed_ms,
        "drainSec": round(drain_sec, 3) if drain_sec is not None else None,
        "alarmCreatedDelta": after_status.get("alarmEngine", {}).get("created", 0) - before_slope_alarms,
        "alarmMergedDelta": after_status.get("alarmEngine", {}).get("merged", 0) - before_merged_alarms,
    }
    write_run_meta(LAST_RUN_FILE, run_meta)
    if args.duration_sec >= 24.0:
        write_run_meta(LAST_25S_RUN_FILE, run_meta)

    assert err == 0, f"Expected err=0, got err={err}"


if __name__ == "__main__":
    main()
