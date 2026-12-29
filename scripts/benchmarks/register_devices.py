"""Register realistic GPU servers via official REST API while preserving existing .bench_devices.json tokens."""
import argparse
import sys

from common import (
    ADMIN_PASS,
    ADMIN_USER,
    AuthSession,
    CREDS_FILE,
    load_bench_devices,
    save_bench_devices,
)


def main():
    parser = argparse.ArgumentParser(description="Register benchmark GPU servers safely.")
    parser.add_argument("count", nargs="?", type=int, default=12, help="Number of benchmark devices")
    parser.add_argument("--rotate-existing", action="store_true", help="Rotate tokens for server devices missing from .bench_devices.json")
    args = parser.parse_args()

    session = AuthSession()
    session.login(ADMIN_USER, ADMIN_PASS)
    racks = session.get("/api/v1/racks")
    if not racks:
        raise SystemExit("No racks found.")

    # Fetch existing server devices so we never lose local tokens for already-registered servers
    server_devices = {}
    page = 1
    while True:
        res = session.get(f"/api/v1/devices?page={page}&size=100")
        for item in res.get("items", []):
            server_devices[item["name"]] = item
        if page * 100 >= res.get("total", 0) or not res.get("items"):
            break
        page += 1

    existing_creds = load_bench_devices(CREDS_FILE)
    creds_by_name = {d["name"]: d for d in existing_creds if isinstance(d, dict) and d.get("name")}

    models = ["H100 SXM5", "A100 80G", "L40S"]
    created = 0
    preserved = 0
    rotated = 0

    for i in range(args.count):
        rack = racks[i % len(racks)]
        name = f"GPU-{rack['code']}-{i // len(racks) + 1:02d}"

        if name in server_devices:
            srv = server_devices[name]
            if name in creds_by_name and creds_by_name[name].get("accessToken"):
                creds_by_name[name]["id"] = srv["id"]
                creds_by_name[name]["rackCode"] = srv.get("rackCode") or rack["code"]
                creds_by_name[name]["gpuCount"] = srv.get("gpuCount", 8)
                preserved += 1
                print(f"[KEEP] {name} (id={srv['id'][:8]}) preserved existing token")
                continue

            if args.rotate_existing:
                rot = session.post(f"/api/v1/devices/{srv['id']}/credentials/rotate")[1]
                creds_by_name[name] = {
                    "id": srv["id"],
                    "name": name,
                    "rackCode": srv.get("rackCode") or rack["code"],
                    "gpuCount": srv.get("gpuCount", 8),
                    "accessToken": rot["accessToken"],
                }
                rotated += 1
                print(f"[ROTATE] {name} (id={srv['id'][:8]}) rotated token")
            else:
                print(f"[WARN] {name} exists on server without local token (pass --rotate-existing to issue new token)")
            continue

        _, res = session.post("/api/v1/devices", {
            "name": name,
            "rackId": rack["id"],
            "unitRange": f"U{(i % 8) * 4 + 1}-U{(i % 8) * 4 + 4}",
            "ipAddress": f"10.18.{i // 20 + 1}.{10 + (i % 200)}",
            "gpuModel": models[i % len(models)],
            "gpuCount": 8,
            "driverVersion": "560.35.03",
            "samplingIntervalSec": 1,
            "offlineTimeoutSec": 25,
            "notes": "benchmark registered node",
        })
        creds_by_name[name] = {
            "id": res["device"]["id"],
            "name": name,
            "rackCode": rack["code"],
            "gpuCount": res["device"].get("gpuCount", 8),
            "accessToken": res["accessToken"],
        }
        created += 1
        print(f"[OK] created {name} (id={res['device']['id'][:8]})")

    # Preserve ordering: requested devices first, then any additional previously stored devices
    ordered_names = []
    for i in range(args.count):
        rack = racks[i % len(racks)]
        n = f"GPU-{rack['code']}-{i // len(racks) + 1:02d}"
        if n in creds_by_name and n not in ordered_names:
            ordered_names.append(n)
    for d in existing_creds:
        n = d.get("name")
        if n and n in creds_by_name and n not in ordered_names:
            ordered_names.append(n)

    merged = [creds_by_name[n] for n in ordered_names]
    if not merged and existing_creds:
        raise SystemExit("Refusing to overwrite .bench_devices.json with empty list.")

    save_bench_devices(merged, CREDS_FILE)
    print(f"Saved {len(merged)} device credentials to {CREDS_FILE} (created={created}, preserved={preserved}, rotated={rotated})")


if __name__ == "__main__":
    main()
