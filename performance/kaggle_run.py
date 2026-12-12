"""Run a reproducible Phase 2 Single Store Team load test inside a fresh Kaggle CPU notebook.

Upgrades over Phase 1:
- Dynamic Flyway migration verification (supports V1, V2, V3 and future migrations).
- Installs & configures MySQL 8 (tuned InnoDB buffer pool & max_connections) and
  Redis server (LRU memory cap, persistence disabled) for Phase 2 cache testing.
- Bulk-seeds a realistic large dataset (default `large`: 20,000 products, 2,000 users,
  30,000 historical orders, ~192,000+ rows) via batched SQL before measured phases.
- Eliminates cold-start bias with a dedicated warm-up phase and parallel JWT login setup.
- Uses FastHttpUser + realistic Phase 2 workload (multi-page catalog, Pareto 80/20 detail,
  Vietnamese keyword search, orders, auth login, cart checkout, hotspot SKU orders).
- Supports higher concurrency profiles (`phase2` up to 200 users, `quick`, `phase1`, `soak`)
  plus optional A/B Redis cache comparison (`LOAD_COMPARE_CACHE=1`).
- Scrapes `/actuator/prometheus` before/after every phase, samples Java/MySQL/Redis
  process CPU & RSS memory, and runs a post-load MySQL stock/ledger integrity audit.
"""

from __future__ import annotations

import base64
import concurrent.futures
import json
import os
import platform
import re
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

try:
    from performance.kaggle_dataset import generate_seed_sql, resolve_preset
    from performance.report import build_report, summarize_prometheus_delta
except ImportError:
    from kaggle_dataset import generate_seed_sql, resolve_preset
    from report import build_report, summarize_prometheus_delta


REPO = Path(__file__).resolve().parent.parent
WORKING = Path("/kaggle/working")
HOST = "http://127.0.0.1:18080"
CUSTOMER_PASSWORD = "LoadCustomer@123"

# Profile format: (phase_name, users, duration_seconds, spawn_rate)
LOAD_PROFILES: dict[str, tuple[tuple[str, int, int, int], ...]] = {
    "phase2": (
        ("smoke", 10, 60, 5),
        ("baseline", 30, 120, 10),
        ("main", 60, 240, 15),
        ("high", 120, 240, 20),
        ("stress", 200, 180, 25),
    ),
    "quick": (
        ("smoke", 10, 30, 5),
        ("baseline", 30, 60, 10),
        ("main", 60, 120, 15),
        ("high", 120, 120, 20),
    ),
    "phase1": (
        ("smoke", 5, 60, 5),
        ("baseline", 10, 120, 5),
        ("main", 30, 300, 5),
        ("high", 60, 300, 5),
    ),
    "soak": (
        ("smoke", 10, 60, 5),
        ("soak", 60, 900, 10),
    ),
}


def expected_flyway_versions(repo_root: Path = REPO) -> str:
    """Derive expected Flyway version list dynamically from db/migration/V*__*.sql."""
    migration_dir = repo_root / "src/main/resources/db/migration"
    versions: list[tuple[int, str]] = []
    for path in migration_dir.glob("V*__*.sql"):
        match = re.match(r"^V(\d+(?:\.\d+)?)__", path.name)
        if match:
            raw = match.group(1)
            versions.append((int(raw.split(".")[0]), raw))
    if not versions:
        raise RuntimeError(f"No Flyway migrations found in {migration_dir}")
    versions.sort(key=lambda item: item[0])
    return ",".join(raw for _, raw in versions)


def resolve_profile(profile_name: str) -> tuple[tuple[str, int, int, int], ...]:
    key = (profile_name or "phase2").strip().lower()
    if key not in LOAD_PROFILES:
        raise ValueError(f"Unknown LOAD_PROFILE '{profile_name}'; expected one of {sorted(LOAD_PROFILES)}")
    return LOAD_PROFILES[key]


def env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


def run(command, **kwargs):
    print("Running:", " ".join(str(part) for part in command), flush=True)
    return subprocess.run(command, check=True, cwd=REPO, **kwargs)


def output(command):
    return subprocess.check_output(command, cwd=REPO, text=True, stderr=subprocess.STDOUT).strip()


def mysql(sql: str) -> str:
    return output(["mysql", "-uroot", "-N", "-e", sql])


def mysql_exec_file(sql_file: Path, database: str = "single_store_team") -> None:
    print(f"Loading SQL file {sql_file.name} ({sql_file.stat().st_size / (1024 * 1024):.2f} MiB)...", flush=True)
    with sql_file.open("rb") as stream:
        subprocess.run(
            ["mysql", "-uroot", "--default-character-set=utf8mb4", database],
            stdin=stream,
            cwd=REPO,
            check=True,
        )


def memory_gb():
    for line in Path("/proc/meminfo").read_text(encoding="utf-8").splitlines():
        if line.startswith("MemTotal:"):
            return round(int(line.split()[1]) / 1024 / 1024, 2)
    return "unknown"


def _find_pid_by_comm(comm_name: str) -> int | None:
    proc = Path("/proc")
    if not proc.is_dir():
        return None
    for entry in proc.iterdir():
        if not entry.name.isdigit():
            continue
        try:
            comm = (entry / "comm").read_text(encoding="utf-8").strip()
            if comm == comm_name:
                return int(entry.name)
        except OSError:
            continue
    return None


def _read_proc_rss_mb_and_cpu_ticks(pid: int) -> tuple[float, int] | None:
    try:
        stat_text = Path(f"/proc/{pid}/stat").read_text(encoding="utf-8")
        rparen = stat_text.rfind(")")
        parts = stat_text[rparen + 2:].split()
        utime = int(parts[11])
        stime = int(parts[12])
        rss_mb = 0.0
        for line in Path(f"/proc/{pid}/status").read_text(encoding="utf-8").splitlines():
            if line.startswith("VmRSS:"):
                rss_mb = int(line.split()[1]) / 1024.0
                break
        return rss_mb, utime + stime
    except (OSError, ValueError, IndexError):
        return None


class ProcessResourceSampler:
    """Lightweight /proc RSS & CPU sampler for Java API, MySQL, and Redis during a phase."""

    def __init__(self, pids: dict[str, int | None], interval_s: float = 2.0):
        self.pids = {k: v for k, v in pids.items() if v is not None}
        self.interval_s = interval_s
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._peak_rss: dict[str, float] = {k: 0.0 for k in self.pids}
        self._start_cpu: dict[str, int] = {}
        self._end_cpu: dict[str, int] = {}
        self._start_time = 0.0
        self._end_time = 0.0

    def start(self) -> None:
        self._start_time = time.monotonic()
        for name, pid in self.pids.items():
            sample = _read_proc_rss_mb_and_cpu_ticks(pid)
            if sample is not None:
                self._peak_rss[name] = max(self._peak_rss[name], sample[0])
                self._start_cpu[name] = sample[1]
                self._end_cpu[name] = sample[1]
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def _loop(self) -> None:
        while not self._stop.wait(self.interval_s):
            for name, pid in self.pids.items():
                sample = _read_proc_rss_mb_and_cpu_ticks(pid)
                if sample is not None:
                    self._peak_rss[name] = max(self._peak_rss[name], sample[0])
                    self._end_cpu[name] = sample[1]

    def stop(self) -> dict[str, dict[str, float]]:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=5.0)
        self._end_time = time.monotonic()
        elapsed = max(0.1, self._end_time - self._start_time)
        clk_tck = os.sysconf("SC_CLK_TCK") if hasattr(os, "sysconf") else 100
        summary: dict[str, dict[str, float]] = {}
        for name in self.pids:
            delta_ticks = max(0, self._end_cpu.get(name, 0) - self._start_cpu.get(name, 0))
            cpu_pct = round(100.0 * (delta_ticks / clk_tck) / elapsed, 1)
            summary[name] = {
                "peak_rss_mb": round(self._peak_rss.get(name, 0.0), 1),
                "avg_cpu_percent": cpu_pct,
            }
        return summary


def prepare_system(tuning: dict) -> str:
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")

    run(["apt-get", "update", "-qq"])
    run(
        ["apt-get", "install", "-y", "mysql-server", "redis-server", "openjdk-21-jdk-headless"],
        env={**os.environ, "DEBIAN_FRONTEND": "noninteractive"},
    )
    java_home = Path("/usr/lib/jvm/java-21-openjdk-amd64")
    if not (java_home / "bin/java").exists():
        raise RuntimeError("JDK 21 not installed at expected Ubuntu path; inspect java -version")
    os.environ["JAVA_HOME"] = str(java_home)
    os.environ["PATH"] = f"{java_home / 'bin'}:{os.environ['PATH']}"

    # Tune MySQL for larger datasets and higher concurrency on Kaggle CPU (30 GiB RAM).
    mysql_conf_dir = Path("/etc/mysql/mysql.conf.d")
    if mysql_conf_dir.is_dir():
        (mysql_conf_dir / "99-kaggle-load.cnf").write_text(
            "[mysqld]\n"
            f"innodb_buffer_pool_size = {tuning['mysql_buffer_pool']}\n"
            "innodb_log_buffer_size = 64M\n"
            f"max_connections = {tuning['mysql_max_connections']}\n"
            "tmp_table_size = 128M\n"
            "max_heap_table_size = 128M\n"
            "performance_schema = OFF\n",
            encoding="utf-8",
        )

    run([sys.executable, "-m", "pip", "install", "-q", "locust==2.32.1"])
    run(["service", "mysql", "restart"])

    # Start Redis with LRU eviction and persistence disabled (cache-only workload).
    run(["service", "redis-server", "start"])
    run(["redis-cli", "CONFIG", "SET", "maxmemory", tuning["redis_maxmemory"]])
    run(["redis-cli", "CONFIG", "SET", "maxmemory-policy", "allkeys-lru"])
    run(["redis-cli", "CONFIG", "SET", "save", ""])
    redis_version = output(["redis-server", "--version"])
    return redis_version


def prepare_mysql() -> tuple[str, str]:
    version = mysql("SELECT VERSION()")
    if not version.startswith("8."):
        raise RuntimeError(f"Expected MySQL 8.x, found {version}")
    database_password = secrets.token_urlsafe(24)
    mysql("CREATE DATABASE IF NOT EXISTS single_store_team CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")
    existing = int(
        mysql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='single_store_team'")
    )
    if existing:
        raise RuntimeError("single_store_team is not empty; use a fresh Kaggle session")
    for host in ("localhost", "127.0.0.1"):
        mysql(
            f"CREATE USER IF NOT EXISTS 'load_user'@'{host}' IDENTIFIED BY '{database_password}'; "
            f"GRANT ALL PRIVILEGES ON single_store_team.* TO 'load_user'@'{host}'"
        )
    mysql("FLUSH PRIVILEGES")
    return database_password, version


def build_jar() -> Path:
    run(["bash", "./mvnw", "-B", "-Dmaven.test.skip=true", "package"])
    jars = [
        item for item in (REPO / "target").glob("single-store-service-*.jar")
        if not item.name.endswith(".original")
    ]
    if len(jars) != 1:
        raise RuntimeError(f"Expected one Spring Boot JAR, found {jars}")
    return jars[0]


def start_api(
    jar_path: Path,
    log_path: Path,
    database_password: str,
    admin_email: str,
    admin_password: str,
    jwt_secret: str,
    *,
    cache_enabled: bool,
    tuning: dict,
    verify_migrations: bool = True,
):
    env = {
        **os.environ,
        "SPRING_PROFILES_ACTIVE": "mysql",
        "SERVER_PORT": "18080",
        "DB_URL": (
            "jdbc:mysql://127.0.0.1:3306/single_store_team"
            "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC"
            "&useSSL=false&allowPublicKeyRetrieval=true&rewriteBatchedStatements=true"
        ),
        "DB_USERNAME": "load_user",
        "DB_PASSWORD": database_password,
        "SPRING_JPA_HIBERNATE_DDL_AUTO": "validate",
        "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE": str(tuning["hikari_max_pool"]),
        "SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE": str(tuning["hikari_min_idle"]),
        "SERVER_TOMCAT_THREADS_MAX": str(tuning["tomcat_max_threads"]),
        "BOOTSTRAP_ADMIN_EMAIL": admin_email,
        "BOOTSTRAP_ADMIN_PASSWORD": admin_password,
        "JWT_SECRET": jwt_secret,
        "PRODUCT_CACHE_ENABLED": "true" if cache_enabled else "false",
        "REDIS_HOST": "127.0.0.1",
        "REDIS_PORT": "6379",
        "PRODUCT_CACHE_CB_ENABLED": "true",
        "DB_CB_ENABLED": "true",
        "PROMETHEUS_PUBLIC_ENABLED": "true",
        "PROMETHEUS_SCRAPE_TOKEN": "",
        "MONITORING_ENVIRONMENT": "kaggle-cpu",
    }
    jvm_args = tuning["jvm_opts"].split()
    api_log = log_path.open("a", encoding="utf-8")
    process = subprocess.Popen(
        [str(Path(os.environ["JAVA_HOME"]) / "bin/java"), *jvm_args, "-jar", str(jar_path)],
        cwd=REPO,
        env=env,
        stdout=api_log,
        stderr=subprocess.STDOUT,
    )
    try:
        for _ in range(90):
            if process.poll() is not None:
                raise RuntimeError(f"API exited early; inspect {log_path}")
            try:
                with urllib.request.urlopen(HOST + "/api/health", timeout=2) as response:
                    if response.status == 200:
                        break
            except (urllib.error.URLError, TimeoutError):
                pass
            time.sleep(2)
        else:
            raise RuntimeError(f"API not ready after 180 seconds; inspect {log_path}")

        if verify_migrations:
            expected_vers = expected_flyway_versions()
            versions = mysql(
                "SELECT GROUP_CONCAT(version ORDER BY installed_rank) "
                "FROM single_store_team.flyway_schema_history WHERE success=1"
            )
            if versions != expected_vers:
                raise RuntimeError(f"Unexpected Flyway versions: got '{versions}', expected '{expected_vers}'")
            tables = int(
                mysql(
                    "SELECT COUNT(*) FROM information_schema.tables "
                    "WHERE table_schema='single_store_team' AND table_name IN "
                    "('users','products','orders','order_items','cart_items','inventory_movements')"
                )
            )
            if tables != 6:
                raise RuntimeError(f"Expected six business tables, got {tables}")
        return process, api_log
    except Exception:
        stop_process(process, api_log)
        raise


def stop_process(process, log_handle) -> None:
    if process is not None:
        process.terminate()
        try:
            process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
    if log_handle is not None:
        log_handle.close()


def api_post(path: str, body: dict, expected: int = 200, token: str | None = None) -> dict:
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(
        HOST + path,
        data=json.dumps(body).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            if response.status != expected:
                raise RuntimeError(f"Setup {path}: expected {expected}, got {response.status}")
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise RuntimeError(
            f"Setup {path} returned {error.code}: "
            f"{error.read(300).decode('utf-8', errors='replace')}"
        ) from error


def scrape_prometheus() -> str:
    try:
        with urllib.request.urlopen(HOST + "/actuator/prometheus", timeout=10) as response:
            return response.read().decode("utf-8", errors="replace")
    except Exception as exc:
        print(f"Warning: failed to scrape /actuator/prometheus: {exc}", flush=True)
        return ""


def seed_large_dataset(scale: str, max_users: int) -> dict:
    """Register one template user for real BCrypt hash, then bulk-seed large dataset into MySQL."""
    preset = resolve_preset(scale)
    t0 = time.monotonic()

    template_email = f"load-template-{secrets.token_hex(4)}@example.com"
    api_post(
        "/api/auth/register",
        {"fullName": "Template BCrypt User", "email": template_email, "password": CUSTOMER_PASSWORD},
        expected=201,
    )
    bcrypt_hash = mysql(
        f"SELECT password_hash FROM single_store_team.users WHERE email='{template_email}'"
    ).strip()
    if not bcrypt_hash.startswith("$2"):
        raise RuntimeError("Failed to read valid BCrypt hash for template user")

    max_user_id = int(mysql("SELECT COALESCE(MAX(id), 0) FROM single_store_team.users"))
    max_product_id = int(mysql("SELECT COALESCE(MAX(id), 0) FROM single_store_team.products"))
    max_order_id = int(mysql("SELECT COALESCE(MAX(id), 0) FROM single_store_team.orders"))

    with tempfile.TemporaryDirectory(prefix="single-store-seed-") as tmp:
        sql_path = Path(tmp) / f"seed_{preset.name}.sql"
        manifest = generate_seed_sql(
            sql_path,
            preset=preset,
            bcrypt_hash=bcrypt_hash,
            load_users=max_users,
            start_user_id=max_user_id + 10,
            start_product_id=max_product_id + 10,
            start_order_id=max_order_id + 10,
            dialect="mysql",
        )
        mysql_exec_file(sql_path)

    # Flush Redis so no stale pre-seed pages remain cached.
    subprocess.run(["redis-cli", "FLUSHDB"], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    manifest["seed_duration_seconds"] = round(time.monotonic() - t0, 2)
    print(
        f"Seeded dataset preset='{preset.name}': {manifest['inserted_rows']['total']:,} rows "
        f"({manifest['inserted_rows']['products']:,} products, {manifest['inserted_rows']['orders']:,} orders) "
        f"in {manifest['seed_duration_seconds']}s.",
        flush=True,
    )
    return manifest


def prepare_fixture_bundle(seed_manifest: dict, needed_users: int) -> dict:
    """Authenticate needed_users in parallel and build compact fixture bundle for Locust."""
    load_users = seed_manifest["load_users"][:needed_users]
    t0 = time.monotonic()

    def login_one(spec: dict) -> dict:
        token = api_post(
            "/api/auth/login",
            {"email": spec["email"], "password": CUSTOMER_PASSWORD},
        )["accessToken"]
        return {
            "email": spec["email"],
            "password": CUSTOMER_PASSWORD,
            "token": token,
            "product_id": spec["product_id"],
        }

    workers = min(8, max(2, os.cpu_count() or 4))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        users = list(pool.map(login_one, load_users))

    print(
        f"Authenticated {len(users)} virtual users in parallel ({time.monotonic() - t0:.2f}s).",
        flush=True,
    )
    return {
        "users": users,
        "hot_product_ids": seed_manifest["hot_product_ids"],
        "long_tail_product_ids": seed_manifest["long_tail_product_ids"],
        "hotspot_product_ids": seed_manifest["hotspot_product_ids"],
        "search_keywords": seed_manifest["search_keywords"],
        "max_catalog_page": seed_manifest["max_catalog_page"],
    }


def audit_database_integrity() -> dict:
    """Verify stock invariants and inventory ledger consistency in MySQL after load."""
    negative_stock = int(mysql("SELECT COUNT(*) FROM single_store_team.products WHERE stock_quantity < 0"))
    invalid_movements = int(
        mysql(
            "SELECT COUNT(*) FROM single_store_team.inventory_movements "
            "WHERE stock_after <> stock_before + quantity_change OR stock_before < 0 OR stock_after < 0"
        )
    )
    ledger_mismatches = int(
        mysql(
            "SELECT COUNT(*) FROM single_store_team.products p "
            "LEFT JOIN (SELECT product_id, COALESCE(SUM(quantity_change), 0) AS net_qty "
            "           FROM single_store_team.inventory_movements GROUP BY product_id) m "
            "ON p.id = m.product_id "
            "WHERE p.stock_quantity <> COALESCE(m.net_qty, 0)"
        )
    )
    orders_without_items = int(
        mysql(
            "SELECT COUNT(*) FROM single_store_team.orders o "
            "LEFT JOIN single_store_team.order_items oi ON oi.order_id = o.id "
            "WHERE oi.id IS NULL"
        )
    )
    table_counts = {}
    for table in ("users", "products", "orders", "order_items", "cart_items", "inventory_movements"):
        table_counts[table] = int(mysql(f"SELECT COUNT(*) FROM single_store_team.{table}"))

    passed = (
        negative_stock == 0
        and invalid_movements == 0
        and ledger_mismatches == 0
        and orders_without_items == 0
    )
    return {
        "passed": passed,
        "negative_stock_products": negative_stock,
        "invalid_movement_equations": invalid_movements,
        "stock_ledger_mismatches": ledger_mismatches,
        "orders_without_items": orders_without_items,
        "final_table_counts": table_counts,
    }


def run_single_phase(
    run_dir: Path,
    phase: str,
    users: int,
    seconds: int,
    spawn_rate: int,
    fixture_bundle: dict,
    api_pid: int,
    *,
    workload: str,
    http_client: str,
    record_artifacts: bool = True,
) -> tuple[int, dict, dict]:
    """Execute one Locust phase with Prometheus delta scraping & process resource sampling."""
    sub_bundle = {**fixture_bundle, "users": fixture_bundle["users"][:users]}
    prom_before = scrape_prometheus() if record_artifacts else ""

    sampler = ProcessResourceSampler({
        "api": api_pid,
        "mysql": _find_pid_by_comm("mysqld"),
        "redis": _find_pid_by_comm("redis-server"),
    })
    sampler.start()

    fixture_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w",
            encoding="utf-8",
            suffix=".json",
            prefix=f"single-store-fixtures-{phase}-",
            delete=False,
        ) as fixture_file:
            json.dump(sub_bundle, fixture_file)
            fixture_path = Path(fixture_file.name)

        command = [
            sys.executable, "-m", "locust",
            "-f", str(REPO / "performance/locustfile.py"),
            "--headless",
            "--host", HOST,
            "-u", str(users),
            "-r", str(spawn_rate),
            "-t", f"{seconds}s",
        ]
        if record_artifacts:
            prefix = run_dir / phase
            command += [
                "--csv", str(prefix),
                "--csv-full-history",
                "--html", str(run_dir / f"{phase}_report.html"),
            ]
        env = {
            **os.environ,
            "LOAD_FIXTURES_PATH": str(fixture_path),
            "LOAD_WORKLOAD": workload,
            "LOAD_HTTP_CLIENT": http_client,
        }
        log_file = (run_dir / f"{phase}_locust.log") if record_artifacts else (run_dir / "warmup_locust.log")
        print(f"Starting {phase}: {users} users, spawn {spawn_rate}/s for {seconds}s", flush=True)
        with log_file.open("w", encoding="utf-8") as log:
            finished = subprocess.run(
                command,
                cwd=REPO,
                env=env,
                stdout=log,
                stderr=subprocess.STDOUT,
                check=False,
                timeout=seconds + 180,
            )
    finally:
        resources = sampler.stop()
        if fixture_path is not None:
            fixture_path.unlink(missing_ok=True)

    metrics = {}
    if record_artifacts:
        prom_after = scrape_prometheus()
        if prom_after:
            (run_dir / f"{phase}_prometheus.txt").write_text(prom_after, encoding="utf-8")
            metrics = summarize_prometheus_delta(prom_before, prom_after)
    return finished.returncode, metrics, resources


def main():
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")
    if output(["git", "status", "--porcelain"]) and not env_bool("LOAD_ALLOW_DIRTY", False):
        raise RuntimeError("Commit source changes before benchmarking; use a clean Git checkout")

    profile_name = os.environ.get("LOAD_PROFILE", "phase2").strip().lower()
    dataset_scale = os.environ.get("LOAD_DATASET_SCALE", "large").strip().lower()
    workload = os.environ.get("LOAD_WORKLOAD", "phase1" if profile_name == "phase1" else "phase2").strip().lower()
    http_client = os.environ.get("LOAD_HTTP_CLIENT", "fast").strip().lower()
    cache_enabled = env_bool("PRODUCT_CACHE_ENABLED", True)
    compare_cache = env_bool("LOAD_COMPARE_CACHE", False)
    only_smoke = env_bool("LOAD_SMOKE_ONLY", False)
    warmup_seconds = int(os.environ.get("LOAD_WARMUP_SECONDS", "15"))

    phases = resolve_profile(profile_name)
    if only_smoke:
        phases = (phases[0],)
    max_users = max(users for _, users, _, _ in phases)

    tuning = {
        "jvm_opts": os.environ.get("LOAD_JVM_OPTS", "-Xms1g -Xmx4g -XX:+UseG1GC"),
        "hikari_max_pool": int(os.environ.get("LOAD_HIKARI_MAX_POOL", "40")),
        "hikari_min_idle": int(os.environ.get("LOAD_HIKARI_MIN_IDLE", "10")),
        "tomcat_max_threads": int(os.environ.get("LOAD_TOMCAT_THREADS", "200")),
        "mysql_buffer_pool": os.environ.get("LOAD_MYSQL_BUFFER_POOL", "2G"),
        "mysql_max_connections": int(os.environ.get("LOAD_MYSQL_MAX_CONNECTIONS", "300")),
        "redis_maxmemory": os.environ.get("LOAD_REDIS_MAXMEMORY", "512mb"),
    }

    run_dir = WORKING / "single_store_load" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    run_dir.mkdir(parents=True, exist_ok=False)
    print(f"Evidence directory: {run_dir}", flush=True)

    process = None
    api_log = None
    try:
        redis_version = prepare_system(tuning)
        database_password, mysql_version = prepare_mysql()
        jar_path = build_jar()

        admin_email = f"load-admin-{secrets.token_hex(5)}@example.com"
        admin_password = "Aa1!" + secrets.token_urlsafe(16)
        jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")

        process, api_log = start_api(
            jar_path,
            run_dir / "api.log",
            database_password,
            admin_email,
            admin_password,
            jwt_secret,
            cache_enabled=cache_enabled,
            tuning=tuning,
            verify_migrations=True,
        )

        seed_manifest = seed_large_dataset(dataset_scale, max_users=max_users)
        fixture_bundle = prepare_fixture_bundle(seed_manifest, needed_users=max_users)

        metadata = {
            "started_at_utc": datetime.now(timezone.utc).isoformat(),
            "environment": "Kaggle CPU Notebook",
            "git_commit": output(["git", "rev-parse", "HEAD"]),
            "cpu_count": os.cpu_count(),
            "memory_gb": memory_gb(),
            "java_version": output(["java", "-version"]).splitlines()[0],
            "mysql_version": mysql_version,
            "redis_version": redis_version,
            "locust_version": output([sys.executable, "-m", "locust", "--version"]),
            "load_profile": profile_name,
            "workload": workload,
            "http_client": http_client,
            "product_cache_enabled": cache_enabled,
            "tuning": tuning,
            "dataset": {
                "preset": seed_manifest["preset"],
                "seed": seed_manifest["seed"],
                "seed_duration_seconds": seed_manifest["seed_duration_seconds"],
                "inserted_rows": seed_manifest["inserted_rows"],
            },
            "phases": {},
        }
        (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")

        if warmup_seconds > 0:
            warm_users = min(10, max_users)
            print(f"Warming up JVM/MySQL/Redis ({warm_users} users, {warmup_seconds}s)...", flush=True)
            run_single_phase(
                run_dir,
                "warmup",
                warm_users,
                warmup_seconds,
                5,
                fixture_bundle,
                process.pid,
                workload=workload,
                http_client=http_client,
                record_artifacts=False,
            )

        for phase, users, seconds, spawn_rate in phases:
            exit_code, metrics, resources = run_single_phase(
                run_dir,
                phase,
                users,
                seconds,
                spawn_rate,
                fixture_bundle,
                process.pid,
                workload=workload,
                http_client=http_client,
                record_artifacts=True,
            )
            metadata["phases"][phase] = {
                "users": users,
                "duration_seconds": seconds,
                "spawn_rate": spawn_rate,
                "exit_code": exit_code,
                "metrics": metrics,
                "resources": resources,
            }
            (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
            phase_results = build_report(run_dir)
            if exit_code:
                raise RuntimeError(f"Locust {phase} failed (exit {exit_code}); inspect {phase}_locust.log and REPORT.md")

            current = next(item for item in phase_results if item["phase"] == phase)
            if phase == "main" and current["failure_percent"] > 2.0:
                metadata["high_skipped_reason"] = f"Main phase failure rate {current['failure_percent']}% > 2.0%"
                (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
                break
            if phase == "high" and current["failure_percent"] > 2.0:
                metadata["stress_skipped_reason"] = f"High phase failure rate {current['failure_percent']}% > 2.0%"
                (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
                break

        # Optional A/B comparison: restart API with PRODUCT_CACHE_ENABLED=false on same large dataset.
        if compare_cache and cache_enabled and any(p[0] == "main" for p in phases):
            main_cfg = next(p for p in phases if p[0] == "main")
            print("Starting A/B comparison phase (PRODUCT_CACHE_ENABLED=false)...", flush=True)
            stop_process(process, api_log)
            process, api_log = start_api(
                jar_path,
                run_dir / "api.log",
                database_password,
                admin_email,
                admin_password,
                jwt_secret,
                cache_enabled=False,
                tuning=tuning,
                verify_migrations=False,
            )
            exit_code, metrics, resources = run_single_phase(
                run_dir,
                "cache_off_main",
                main_cfg[1],
                main_cfg[2],
                main_cfg[3],
                fixture_bundle,
                process.pid,
                workload=workload,
                http_client=http_client,
                record_artifacts=True,
            )
            metadata["phases"]["cache_off_main"] = {
                "users": main_cfg[1],
                "duration_seconds": main_cfg[2],
                "spawn_rate": main_cfg[3],
                "exit_code": exit_code,
                "metrics": metrics,
                "resources": resources,
            }

        metadata["integrity_audit"] = audit_database_integrity()
        metadata["finished_at_utc"] = datetime.now(timezone.utc).isoformat()
        (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
        build_report(run_dir)
        print(
            f"Finished. Integrity audit: {'PASS' if metadata['integrity_audit']['passed'] else 'FAIL'}. "
            f"Download {run_dir} (CSV, HTML, Prometheus, logs, REPORT.md).",
            flush=True,
        )
    finally:
        stop_process(process, api_log)


if __name__ == "__main__":
    main()
