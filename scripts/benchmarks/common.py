"""Shared HTTP/CSRF, benchmark credential, PostgreSQL, and Kafka-drain helpers."""
import http.cookiejar
import json
import math
import os
import re
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime

BASE_URL = os.environ.get("TS_BASE_URL", "http://127.0.0.1:8090")
ADMIN_USER = os.environ.get("TS_ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("TS_ADMIN_PASS", "admin123")
BENCH_DIR = os.path.dirname(os.path.abspath(__file__))
CREDS_FILE = os.path.join(BENCH_DIR, ".bench_devices.json")
LAST_RUN_FILE = os.path.join(BENCH_DIR, ".last_steady_run.tmp")
LAST_25S_RUN_FILE = os.path.join(BENCH_DIR, ".last_25s_run.tmp")

PG_HOST = os.environ.get("POSTGRES_HOST", "127.0.0.1")
PG_PORT = int(os.environ.get("POSTGRES_PORT", "15432"))
PG_DB = os.environ.get("POSTGRES_DB", "thermostream")
PG_USER = os.environ.get("POSTGRES_USER", "thermostream")
PG_PASSWORD = os.environ.get("POSTGRES_PASSWORD", "thermostream_dev")
PG_CONTAINER = os.environ.get("TS_PG_CONTAINER", "thermostream-postgres")


class AuthSession:
    """Cookie + CSRF-aware HTTP client for ThermoStream REST API."""

    def __init__(self, base_url=BASE_URL):
        self.base_url = base_url.rstrip("/")
        self.cj = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cj))

    def _csrf_header(self):
        for c in self.cj:
            if c.name == "TS_CSRF":
                return c.value
        return None

    def request(self, method, path, body=None, timeout=15, allow_error=False):
        headers = {"Content-Type": "application/json"}
        csrf = self._csrf_header()
        if csrf:
            headers["X-CSRF-TOKEN"] = csrf
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(self.base_url + path, data=data, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=timeout) as resp:
                raw = resp.read().decode("utf-8")
                return resp.status, (json.loads(raw) if raw else {})
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", "ignore")
            try:
                parsed = json.loads(raw) if raw else {}
            except json.JSONDecodeError:
                parsed = {"raw": raw}
            if allow_error:
                return e.code, parsed
            raise RuntimeError(f"{method} {path} -> HTTP {e.code}: {raw}")

    def get_raw(self, path, timeout=30):
        req = urllib.request.Request(self.base_url + path, method="GET")
        with self.opener.open(req, timeout=timeout) as resp:
            return resp.status, dict(resp.headers), resp.read()

    def login(self, username=ADMIN_USER, password=ADMIN_PASS):
        self.request("GET", "/api/v1/auth/csrf")
        status, data = self.request("POST", "/api/v1/auth/login", {"username": username, "password": password})
        if status != 200:
            raise RuntimeError(f"Login failed for {username}: HTTP {status}")
        return data

    def get(self, path, timeout=15):
        _, data = self.request("GET", path, timeout=timeout)
        return data

    def post(self, path, body=None, timeout=15, allow_error=False):
        return self.request("POST", path, body=body, timeout=timeout, allow_error=allow_error)

    def put(self, path, body=None, timeout=15, allow_error=False):
        return self.request("PUT", path, body=body, timeout=timeout, allow_error=allow_error)

    def patch(self, path, body=None, timeout=15, allow_error=False):
        return self.request("PATCH", path, body=body, timeout=timeout, allow_error=allow_error)


def load_bench_devices(path=CREDS_FILE):
    if not os.path.exists(path):
        return []
    with open(path, "r", encoding="utf-8") as f:
        data = json.load(f)
    return data if isinstance(data, list) else []


def save_bench_devices(devices, path=CREDS_FILE):
    tmp_path = f"{path}.{os.getpid()}.tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(devices, f, indent=2, ensure_ascii=False)
    os.replace(tmp_path, path)


def ingest_telemetry(token, payload, base_url=BASE_URL, timeout=5):
    body = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(
        f"{base_url.rstrip('/')}/api/v1/ingest/telemetry",
        data=body,
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {token}",
        },
        method="POST",
    )
    t0 = time.perf_counter()
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8")
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        return resp.status, elapsed_ms, (json.loads(raw) if raw else {})


def parse_epoch_ms(val):
    if val is None:
        return None
    if isinstance(val, (int, float)):
        return int(val)
    if isinstance(val, str):
        s = val.strip()
        if s.isdigit():
            return int(s)
        dt = datetime.fromisoformat(s.replace("Z", "+00:00"))
        return int(dt.timestamp() * 1000)
    return None


def wait_for_kafka_drain(session, burst_completed_ms, timeout_sec=5.0, poll_interval=0.25):
    """Poll /api/v1/pipeline/status until fresh Kafka metadata shows OK & lag == 0 within <= 5.0s."""
    deadline = time.time() + timeout_sec
    last_status = None
    while time.time() <= deadline:
        st = session.get("/api/v1/pipeline/status")
        last_status = st
        kafka = st.get("kafka", {})
        col_ok = kafka.get("collectionStatus") == "OK"
        lag = kafka.get("lag")
        last_ok_ms = parse_epoch_ms(kafka.get("lastSuccessfulAt"))
        if col_ok and lag == 0 and last_ok_ms is not None and last_ok_ms > burst_completed_ms:
            drain_sec = (time.time() * 1000.0 - burst_completed_ms) / 1000.0
            assert drain_sec <= 5.0, (
                f"Kafka drain exceeded 5.0s SLA: drain_sec={drain_sec:.3f}s"
            )
            return st, drain_sec
        time.sleep(poll_interval)
    raise AssertionError(
        f"Kafka did not drain within {timeout_sec}s after burst_completed_ms={burst_completed_ms}. "
        f"Last kafka snapshot: {json.dumps((last_status or {}).get('kafka', {}), ensure_ascii=False)}"
    )


def _quote_pg_literal(val):
    if val is None:
        return "NULL"
    if isinstance(val, bool):
        return "TRUE" if val else "FALSE"
    if isinstance(val, int):
        return str(val)
    if isinstance(val, float):
        if not math.isfinite(val):
            raise ValueError(f"Non-finite float parameter: {val}")
        return repr(val)
    if isinstance(val, uuid.UUID):
        return f"'{str(val)}'"
    if isinstance(val, str):
        if "\x00" in val:
            raise ValueError("NUL byte not allowed in SQL string parameter")
        return "'" + val.replace("'", "''") + "'"
    raise TypeError(f"Unsupported SQL parameter type: {type(val).__name__}")


def _bind_psql_params(sql, params):
    if not params:
        if "%s" in sql:
            raise ValueError("SQL contains %s placeholders but no params were provided")
        return sql
    parts = re.split(r"(%s)", sql)
    placeholder_count = sum(1 for p in parts if p == "%s")
    if placeholder_count != len(params):
        raise ValueError(f"Expected {placeholder_count} SQL params, got {len(params)}")
    idx = 0
    out = []
    for part in parts:
        if part == "%s":
            out.append(_quote_pg_literal(params[idx]))
            idx += 1
        else:
            out.append(part)
    return "".join(out)


def pg_query(sql, params=None):
    """Execute a read-only parameterized SQL query returning list of tuple rows."""
    param_tuple = tuple(params) if params is not None else None
    try:
        import psycopg  # type: ignore

        with psycopg.connect(
            host=PG_HOST, port=PG_PORT, dbname=PG_DB, user=PG_USER, password=PG_PASSWORD
        ) as conn:
            with conn.cursor() as cur:
                cur.execute("SET TRANSACTION READ ONLY")
                cur.execute(sql, param_tuple)
                return cur.fetchall() if cur.description else []
    except ImportError:
        pass

    try:
        import psycopg2  # type: ignore

        conn = psycopg2.connect(
            host=PG_HOST, port=PG_PORT, dbname=PG_DB, user=PG_USER, password=PG_PASSWORD
        )
        try:
            with conn.cursor() as cur:
                cur.execute("SET TRANSACTION READ ONLY")
                cur.execute(sql, param_tuple)
                return cur.fetchall() if cur.description else []
        finally:
            conn.close()
    except ImportError:
        pass

    bound_sql = _bind_psql_params(sql, param_tuple).strip().rstrip(";")
    script = f"BEGIN READ ONLY;\n{bound_sql};\nCOMMIT;\n"
    cmd = [
        "docker",
        "exec",
        "-i",
        PG_CONTAINER,
        "psql",
        "-U",
        PG_USER,
        "-d",
        PG_DB,
        "-X",
        "-q",
        "-t",
        "-A",
        "-F",
        "\t",
        "-v",
        "ON_ERROR_STOP=1",
    ]
    res = subprocess.run(cmd, input=script, capture_output=True, text=True, encoding="utf-8", check=True)
    rows = []
    for line in res.stdout.splitlines():
        if line.strip():
            rows.append(tuple(line.split("\t")))
    return rows


def pg_scalar(sql, cast=str, params=None):
    rows = pg_query(sql, params=params)
    if not rows or not rows[0]:
        return None
    val = rows[0][0]
    if val is None or val == "":
        return None
    return cast(val)
