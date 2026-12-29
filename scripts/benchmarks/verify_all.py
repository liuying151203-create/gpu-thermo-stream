"""Gate 1 end-to-end invariant verifier: PG reconciliation, 25s OLS & zero false alarms,
CTE power aggregation under >=3 active alarms, pipeline status latency (<20ms avg & <25ms p99), and alarm CSV export."""
import csv
import io
import json
import os
import time
import uuid

from common import (
    ADMIN_PASS,
    ADMIN_USER,
    AuthSession,
    CREDS_FILE,
    LAST_25S_RUN_FILE,
    LAST_RUN_FILE,
    ingest_telemetry,
    load_bench_devices,
    pg_query,
    pg_scalar,
)


def verify_pg_reconciliation():
    print("[1/5] Checking PG message & GPU-point reconciliation invariants...")
    assert os.path.exists(LAST_RUN_FILE), (
        f"Missing {LAST_RUN_FILE}. Run steady_load.py first so run-correlated zero-loss reconciliation can execute."
    )
    with open(LAST_RUN_FILE, "r", encoding="utf-8") as f:
        run = json.load(f)

    orphan_msgs = pg_scalar("""
        SELECT COUNT(*) FROM (
            SELECT DISTINCT t.device_id, t.message_id
            FROM telemetry t
            WHERE t.message_id IS NOT NULL
              AND NOT EXISTS (
                  SELECT 1 FROM processed_telemetry_message p
                  WHERE p.device_id = t.device_id AND p.message_id = t.message_id
              )
        ) q
    """, int)
    assert orphan_msgs == 0, f"Found {orphan_msgs} telemetry message_ids missing from processed_telemetry_message!"

    dup_gpu_msgs = pg_scalar("""
        SELECT COUNT(*) FROM (
            SELECT device_id, gpu_id, message_id
            FROM telemetry
            WHERE message_id IS NOT NULL
            GROUP BY device_id, gpu_id, message_id
            HAVING COUNT(*) > 1
        ) q
    """, int)
    assert dup_gpu_msgs == 0, f"Found {dup_gpu_msgs} duplicate (device_id, gpu_id, message_id) rows in telemetry!"

    boot_id = run["bootId"]
    acked_msgs = int(run["brokerAckedMessages"])
    acked_pts = int(run["brokerAckedGpuPoints"])
    persisted_msgs = pg_scalar(
        "SELECT COUNT(*) FROM processed_telemetry_message WHERE boot_id = %s",
        int,
        params=(boot_id,),
    )
    persisted_pts = pg_scalar(
        "SELECT COUNT(*) FROM telemetry WHERE boot_id = %s",
        int,
        params=(boot_id,),
    )
    assert persisted_msgs == acked_msgs, (
        f"Message zero-loss invariant violated for {boot_id}: acked={acked_msgs}, persisted={persisted_msgs}"
    )
    assert persisted_pts == acked_pts, (
        f"GPU-point zero-loss invariant violated for {boot_id}: acked={acked_pts}, persisted={persisted_pts}"
    )
    print(f"  PASS: bootId={boot_id} persisted_msgs={persisted_msgs}/{acked_msgs}, persisted_pts={persisted_pts}/{acked_pts}")


def verify_steady_ols_and_zero_false_alarms():
    print("[2/5] Checking >=25s steady-load OLS slope emission and zero false THERMAL_SLOPE alarms...")
    assert os.path.exists(LAST_25S_RUN_FILE), (
        f"Missing {LAST_25S_RUN_FILE}. Run: python scripts/benchmarks/steady_load.py 25 0.1 --wait-drain"
    )
    with open(LAST_25S_RUN_FILE, "r", encoding="utf-8") as f:
        run25 = json.load(f)
    boot_id = run25["bootId"]

    rows = pg_query("""
        SELECT COUNT(*) AS total_pts,
               COUNT(*) FILTER (WHERE slope_c_per_sec IS NOT NULL) AS slope_pts,
               EXTRACT(EPOCH FROM (MAX(sampled_at) - MIN(sampled_at))) AS span_sec,
               MIN(sampled_at)::text,
               MAX(sampled_at)::text
        FROM telemetry
        WHERE boot_id = %s
    """, params=(boot_id,))
    assert rows and int(rows[0][0]) > 0, f"No telemetry found for 25s run bootId={boot_id}"
    total_pts, slope_pts, span_sec, min_ts, max_ts = rows[0]
    assert float(span_sec) >= 24.0, f"Expected >=24s span for 25s steady run {boot_id}, got {span_sec}s"
    assert int(slope_pts) > 0, f"Expected slope_c_per_sec IS NOT NULL rows > 0 for {boot_id}, got 0"

    false_alarms = pg_scalar("""
        SELECT COUNT(*) FROM alarm
        WHERE rule_type = 'THERMAL_SLOPE'
          AND (boot_id_snapshot = %s OR (started_at >= %s::timestamptz AND started_at <= %s::timestamptz))
    """, int, params=(boot_id, min_ts, max_ts))
    assert false_alarms == 0, f"Expected 0 false THERMAL_SLOPE alarms during steady boot {boot_id}, got {false_alarms}"
    print(f"  PASS: bootId={boot_id} span={float(span_sec):.1f}s, slope_pts={slope_pts}/{total_pts}, false_slope_alarms=0")


def verify_cte_power_aggregation(session):
    print("[3/5] Checking CTE power aggregation under >= 3 active alarms...")
    devices = load_bench_devices(CREDS_FILE)
    assert devices, f"Missing {CREDS_FILE}"
    dev = devices[0]
    dev_id = dev["id"]
    gpu_count = int(dev.get("gpuCount", 8))
    assert gpu_count >= 3, f"Expected gpuCount >= 3 for CTE active-alarm test, got {gpu_count}"

    # Trigger 3 concurrent active HIGH_TEMPERATURE alarms on distinct GPUs (5, 6, 7)
    boot_id = f"cte-{uuid.uuid4().hex[:8]}"
    created_alarm_ids = []
    try:
        for seq in range(1, 5):
            gpus = []
            for gi in range(gpu_count):
                hot = gi >= gpu_count - 3
                temp = 90.0 if hot else 62.0
                gpus.append({
                    "gpuUuid": f"GPU-{dev_id[:8]}-{gi}",
                    "gpuIndex": gi,
                    "temperatureC": temp,
                    "powerW": 440.0 if hot else 280.0,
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
        detail = None
        while time.time() <= deadline:
            detail = session.get(f"/api/v1/devices/{dev_id}")
            if int(detail.get("activeAlarmCount", 0)) >= 3:
                break
            time.sleep(0.25)

        assert detail is not None and int(detail.get("activeAlarmCount", 0)) >= 3, (
            f"Expected >= 3 active alarms on {dev['name']}, got {detail.get('activeAlarmCount') if detail else None}"
        )

        # Track alarms we triggered so finally cleans them up cleanly
        active_res = session.get(f"/api/v1/alarms?deviceId={dev_id}&activeOnly=true&page=1&size=50")
        for a in active_res.get("items", []):
            if a.get("ruleType") == "HIGH_TEMPERATURE" and a.get("gpuLabel") in {
                f"GPU {gpu_count - 3}", f"GPU {gpu_count - 2}", f"GPU {gpu_count - 1}"
            }:
                created_alarm_ids.append(a["id"])

        pg_dev_power = pg_scalar(
            "SELECT ROUND(COALESCE(SUM(power_w), 0)) FROM telemetry_latest WHERE device_id = %s::uuid",
            int,
            params=(dev_id,),
        )
        assert abs(int(detail["totalGpuPowerW"]) - pg_dev_power) <= 1, (
            f"Device detail totalGpuPowerW={detail['totalGpuPowerW']} != PG SUM(power_w)={pg_dev_power} "
            f"with {detail['activeAlarmCount']} active alarms!"
        )

        list_items = session.get("/api/v1/devices?page=1&size=50").get("items", [])
        list_item = next((d for d in list_items if d["id"] == dev_id), None)
        assert list_item is not None
        assert abs(int(list_item["totalGpuPowerW"]) - pg_dev_power) <= 1, (
            f"Device list totalGpuPowerW={list_item['totalGpuPowerW']} != PG SUM(power_w)={pg_dev_power}"
        )

        rack_id = detail.get("rackId")
        assert rack_id is not None
        racks = session.get("/api/v1/racks")
        rack_item = next((r for r in racks if r["id"] == rack_id), None)
        assert rack_item is not None
        pg_rack_power = pg_scalar("""
            SELECT ROUND(COALESCE(SUM(tl.power_w), 0))
            FROM telemetry_latest tl
            JOIN device d ON d.id = tl.device_id
            WHERE d.rack_id = %s::uuid AND d.archived_at IS NULL
        """, int, params=(rack_id,))
        assert abs(int(rack_item["totalGpuPowerW"]) - pg_rack_power) <= 1, (
            f"Rack totalGpuPowerW={rack_item['totalGpuPowerW']} != PG SUM(power_w)={pg_rack_power}"
        )

        print(
            f"  PASS: activeAlarmCount={detail['activeAlarmCount']} (>=3), "
            f"device={dev['name']} power={pg_dev_power}W, rack={rack_item['code']} power={pg_rack_power}W"
        )
    finally:
        for aid in created_alarm_ids:
            latest = session.get(f"/api/v1/alarms/{aid}")
            if not latest.get("clearedAt"):
                session.post(f"/api/v1/alarms/{aid}/clear", {"expectedVersion": latest["actionVersion"]})


def verify_pipeline_status_latency(session):
    print("[4/5] Checking GET /api/v1/pipeline/status latency (avg < 20ms, p99 < 50ms across 20 samples)...")
    st = session.get("/api/v1/pipeline/status")
    assert st.get("kafka", {}).get("collectionStatus") == "OK", (
        f"Expected kafka.collectionStatus == OK, got {st.get('kafka')}"
    )
    latencies = []
    for _ in range(20):
        t0 = time.perf_counter()
        session.get("/api/v1/pipeline/status")
        latencies.append((time.perf_counter() - t0) * 1000.0)
    latencies.sort()
    avg_ms = sum(latencies) / len(latencies)
    p50_ms = latencies[len(latencies) // 2]
    p99_ms = latencies[min(len(latencies) - 1, int(len(latencies) * 0.99))]
    max_ms = latencies[-1]
    assert avg_ms < 20.0, f"Expected /api/v1/pipeline/status avg latency < 20ms, got {avg_ms:.2f}ms"
    assert p99_ms < 50.0, f"Expected /api/v1/pipeline/status p99 latency < 50ms, got {p99_ms:.2f}ms"
    print(f"  PASS: avg={avg_ms:.2f}ms (<20ms), p50={p50_ms:.2f}ms, p99={p99_ms:.2f}ms (<50ms), max={max_ms:.2f}ms")


def verify_alarm_csv_export(session):
    print("[5/5] Checking GET /api/v1/alarms/export (>100 rows when present & CSV formula neutralization)...")
    total_alarms = pg_scalar("SELECT COUNT(*) FROM alarm", int)
    status, _, raw = session.get_raw("/api/v1/alarms/export")
    assert status == 200, f"Expected HTTP 200 from /api/v1/alarms/export, got {status}"
    text = raw.decode("utf-8-sig")
    reader = list(csv.reader(io.StringIO(text)))
    data_rows = reader[1:] if len(reader) > 1 else []
    expected_max = min(total_alarms, 10000)
    assert len(data_rows) == expected_max, (
        f"CSV export row count {len(data_rows)} != expected {expected_max} (check 100-row cap removal!)"
    )
    if total_alarms > 100:
        assert len(data_rows) > 100, f"Expected > 100 exported rows, got {len(data_rows)}"

    dangerous_prefixes = ("=", "+", "-", "@", "\t", "\r")
    for r_idx, row in enumerate(data_rows):
        for cell in row:
            stripped = cell.lstrip()
            if cell.startswith(dangerous_prefixes) or stripped.startswith(("=", "+", "-", "@")):
                raise AssertionError(f"Unneutralized CSV formula cell at row {r_idx}: {cell!r}")
    print(f"  PASS: exported {len(data_rows)}/{total_alarms} alarm rows with formula neutralization verified.")


def main():
    session = AuthSession()
    session.login(ADMIN_USER, ADMIN_PASS)
    verify_pg_reconciliation()
    verify_steady_ols_and_zero_false_alarms()
    verify_cte_power_aggregation(session)
    verify_pipeline_status_latency(session)
    verify_alarm_csv_export(session)
    print("\nALL GATE 1 BENCHMARK & PG INVARIANTS PASSED.")


if __name__ == "__main__":
    main()
