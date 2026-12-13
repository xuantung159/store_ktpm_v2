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

import argparse
import base64
import concurrent.futures
import json
import os
import platform
import re
import secrets
import signal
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
    from performance import experiments as exp
    from performance.kaggle_dataset import generate_seed_sql, resolve_preset
    from performance.report import build_report, summarize_prometheus_delta
    from performance.verify_stateless_lb import (
        evaluate_rate_limit_comparison,
        probe_login_rate_limit,
        probe_round_robin,
    )
except ImportError:
    import experiments as exp
    from kaggle_dataset import generate_seed_sql, resolve_preset
    from report import build_report, summarize_prometheus_delta
    from verify_stateless_lb import (
        evaluate_rate_limit_comparison,
        probe_login_rate_limit,
        probe_round_robin,
    )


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


def resolve_instance_ports(instances: int, *, base_port: int = 8081, single_port: int = 18080) -> list[int]:
    """Return upstream API ports: [18080] for 1 instance, [8081, 8082, ...] for multi-instance behind Nginx."""
    if instances < 1:
        raise ValueError(f"--instances must be >= 1, got {instances}")
    if instances == 1:
        return [single_port]
    return [base_port + offset for offset in range(instances)]


def render_nginx_config(
    ports: list[int],
    *,
    listen_port: int = 18080,
    pid_file: Path = Path("/tmp/nginx-single-store.pid"),
    error_log: Path = Path("/tmp/nginx-single-store-error.log"),
) -> str:
    """Render an Nginx round-robin load balancer config preserving X-Forwarded-For and X-Request-Id."""
    if not ports:
        raise ValueError("At least one upstream port is required for Nginx configuration")
    upstream_lines = "\n".join(
        f"        server 127.0.0.1:{port} max_fails=3 fail_timeout=10s;"
        for port in ports
    )
    return (
        "worker_processes auto;\n"
        f"pid {pid_file.as_posix()};\n"
        f"error_log {error_log.as_posix()} warn;\n\n"
        "events {\n"
        "    worker_connections 2048;\n"
        "}\n\n"
        "http {\n"
        "    access_log off;\n"
        "    sendfile on;\n"
        "    tcp_nopush on;\n"
        "    tcp_nodelay on;\n"
        "    keepalive_timeout 65;\n\n"
        "    map $http_x_request_id $effective_request_id {\n"
        "        default $http_x_request_id;\n"
        '        ""      $request_id;\n'
        "    }\n\n"
        "    upstream single_store_api {\n"
        f"{upstream_lines}\n"
        "        keepalive 64;\n"
        "    }\n\n"
        "    server {\n"
        f"        listen {listen_port};\n"
        "        server_name _;\n\n"
        "        client_max_body_size 10m;\n\n"
        "        location / {\n"
        "            proxy_pass http://single_store_api;\n"
        "            proxy_http_version 1.1;\n"
        '            proxy_set_header Connection "";\n'
        "            proxy_set_header Host $http_host;\n"
        "            proxy_set_header X-Real-IP $remote_addr;\n"
        "            proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;\n"
        "            proxy_set_header X-Forwarded-Proto $scheme;\n"
        "            proxy_set_header X-Request-Id $effective_request_id;\n\n"
        "            proxy_connect_timeout 5s;\n"
        "            proxy_send_timeout 30s;\n"
        "            proxy_read_timeout 30s;\n\n"
        "            add_header X-Request-Id $effective_request_id always;\n"
        "            add_header X-Upstream-Addr $upstream_addr always;\n"
        "        }\n"
        "    }\n"
        "}\n"
    )


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Run Phase 2 Single Store load test on Kaggle CPU")
    parser.add_argument(
        "--instances",
        type=int,
        default=int(os.environ.get("LOAD_INSTANCES", "1")),
        help="Number of Spring Boot API instances (1 = direct, >=2 = behind Nginx round-robin LB)",
    )
    parser.add_argument(
        "--base-port",
        type=int,
        default=int(os.environ.get("LOAD_API_BASE_PORT", "8081")),
        help="First upstream port when --instances >= 2 (default: 8081 -> 8081, 8082, ...)",
    )
    parser.add_argument(
        "--lb-port",
        type=int,
        default=int(os.environ.get("LOAD_LB_PORT", "18080")),
        help="Entrypoint HTTP port exposed to Locust (default: 18080)",
    )
    parser.add_argument(
        "--compare-instances",
        action="store_true",
        default=env_bool("LOAD_COMPARE_INSTANCES", False),
        help="Run E9 comparison: measure both 1 instance and 2 instances behind Nginx on the main phase",
    )
    parser.add_argument(
        "--verify-rate-limit",
        action="store_true",
        default=env_bool("LOAD_VERIFY_RATE_LIMIT", False),
        help="Verify RATE_LIMIT_BACKEND=memory vs redis across 2 instances behind Nginx",
    )
    parser.add_argument(
        "--experiment",
        default=os.environ.get("LOAD_EXPERIMENT", ""),
        help="Task 2.5: run hotspot/duplicate experiments instead of the weighted load test. "
             "Comma list of e1,e2,e3 or 'all' (E1 strategies x N, E2 reservation + abandoned payment, E3 idempotency)",
    )
    return parser.parse_args(argv)


def run(command, **kwargs):
    print("Running:", " ".join(str(part) for part in command), flush=True)
    return subprocess.run(command, check=True, cwd=REPO, **kwargs)


def output(command):
    return subprocess.check_output(command, cwd=REPO, text=True, stderr=subprocess.STDOUT).strip()


def mysql(sql: str) -> str:
    return output(["mysql", "-uroot", "-N", "-e", sql])


def mysql_db(sql: str) -> str:
    """Run SQL against single_store_team (unqualified table names)."""
    return output(["mysql", "-uroot", "-N", "--default-character-set=utf8mb4", "single_store_team", "-e", sql])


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


def prepare_system(tuning: dict, *, install_nginx: bool = False) -> tuple[str, str]:
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")

    packages = ["mysql-server", "redis-server", "openjdk-21-jdk-headless"]
    if install_nginx:
        packages.append("nginx")
    run(["apt-get", "update", "-qq"])
    run(
        ["apt-get", "install", "-y", *packages],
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
    nginx_version = ""
    if install_nginx:
        run(["service", "nginx", "stop"])
        nginx_version = output(["nginx", "-v"])
    return redis_version, nginx_version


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
    port: int = 18080,
    rate_limit_backend: str | None = None,
    flyway_enabled: bool = True,
    verify_migrations: bool = True,
    extra_env: dict[str, str] | None = None,
):
    env = {
        **os.environ,
        "SPRING_PROFILES_ACTIVE": "mysql",
        "SERVER_PORT": str(port),
        "FORWARD_HEADERS_STRATEGY": "native",
        "SPRING_FLYWAY_ENABLED": "true" if flyway_enabled else "false",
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
    if rate_limit_backend:
        env["RATE_LIMIT_BACKEND"] = rate_limit_backend
    if extra_env:
        env.update(extra_env)
    jvm_args = tuning["jvm_opts"].split()
    api_log = log_path.open("a", encoding="utf-8")
    process = subprocess.Popen(
        [str(Path(os.environ["JAVA_HOME"]) / "bin/java"), *jvm_args, "-jar", str(jar_path)],
        cwd=REPO,
        env=env,
        stdout=api_log,
        stderr=subprocess.STDOUT,
    )
    health_url = f"http://127.0.0.1:{port}/api/health"
    try:
        for _ in range(90):
            if process.poll() is not None:
                raise RuntimeError(f"API on port {port} exited early; inspect {log_path}")
            try:
                with urllib.request.urlopen(health_url, timeout=2) as response:
                    if response.status == 200:
                        break
            except (urllib.error.URLError, TimeoutError):
                pass
            time.sleep(2)
        else:
            raise RuntimeError(f"API on port {port} not ready after 180 seconds; inspect {log_path}")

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


def start_nginx(ports: list[int], run_dir: Path, *, listen_port: int = 18080) -> tuple[Path, int | None]:
    """Write and launch an isolated Nginx round-robin load balancer pointing to API ports."""
    conf_path = run_dir / "nginx_lb.conf"
    pid_file = run_dir / "nginx_lb.pid"
    error_log = run_dir / "nginx_lb_error.log"
    conf_path.write_text(
        render_nginx_config(ports, listen_port=listen_port, pid_file=pid_file, error_log=error_log),
        encoding="utf-8",
    )
    run(["nginx", "-t", "-c", str(conf_path)])
    run(["nginx", "-c", str(conf_path)])
    lb_url = f"http://127.0.0.1:{listen_port}/api/health"
    for _ in range(30):
        try:
            with urllib.request.urlopen(lb_url, timeout=2) as response:
                if response.status == 200:
                    break
        except (urllib.error.URLError, TimeoutError):
            pass
        time.sleep(0.5)
    else:
        stop_nginx(pid_file)
        raise RuntimeError(f"Nginx LB on port {listen_port} not ready; inspect {error_log}")

    nginx_pid: int | None = None
    if pid_file.is_file():
        try:
            nginx_pid = int(pid_file.read_text(encoding="utf-8").strip())
        except ValueError:
            nginx_pid = None
    return pid_file, nginx_pid


def stop_nginx(pid_file: Path | None) -> None:
    if pid_file is None or not pid_file.is_file():
        return
    try:
        pid = int(pid_file.read_text(encoding="utf-8").strip())
        os.kill(pid, signal.SIGTERM)
        for _ in range(20):
            try:
                os.kill(pid, 0)
                time.sleep(0.25)
            except OSError:
                break
    except (OSError, ValueError):
        pass
    finally:
        pid_file.unlink(missing_ok=True)


def start_api_cluster(
    jar_path: Path,
    run_dir: Path,
    database_password: str,
    admin_email: str,
    admin_password: str,
    jwt_secret: str,
    *,
    instances: int,
    base_port: int,
    lb_port: int,
    cache_enabled: bool,
    tuning: dict,
    rate_limit_backend: str | None = None,
    verify_migrations: bool = True,
    extra_env: dict[str, str] | None = None,
) -> dict:
    """Start 1 direct API process or N API processes behind Nginx round-robin LB."""
    ports = resolve_instance_ports(instances, base_port=base_port, single_port=lb_port)
    # Split Hikari pool cleanly across instances so total DB connections stay bounded.
    per_instance_tuning = dict(tuning)
    if instances > 1:
        per_instance_tuning["hikari_max_pool"] = max(10, tuning["hikari_max_pool"] // instances)
        per_instance_tuning["hikari_min_idle"] = max(4, tuning["hikari_min_idle"] // instances)

    procs: list[tuple[subprocess.Popen, object, int]] = []
    nginx_pid_file: Path | None = None
    nginx_pid: int | None = None
    try:
        for idx, port in enumerate(ports, start=1):
            log_path = run_dir / ("api.log" if instances == 1 else f"api-{idx}.log")
            proc, log_handle = start_api(
                jar_path,
                log_path,
                database_password,
                admin_email,
                admin_password,
                jwt_secret,
                cache_enabled=cache_enabled,
                tuning=per_instance_tuning,
                port=port,
                rate_limit_backend=rate_limit_backend,
                flyway_enabled=(idx == 1),
                verify_migrations=(verify_migrations and idx == 1),
                extra_env=extra_env,
            )
            procs.append((proc, log_handle, port))

        if instances > 1:
            nginx_pid_file, nginx_pid = start_nginx(ports, run_dir, listen_port=lb_port)

        return {
            "instances": instances,
            "ports": ports,
            "lb_port": lb_port,
            "procs": procs,
            "nginx_pid_file": nginx_pid_file,
            "nginx_pid": nginx_pid,
        }
    except Exception:
        stop_nginx(nginx_pid_file)
        for proc, log_handle, _ in procs:
            stop_process(proc, log_handle)
        raise


def stop_api_cluster(cluster: dict | None) -> None:
    if not cluster:
        return
    stop_nginx(cluster.get("nginx_pid_file"))
    for proc, log_handle, _ in cluster.get("procs", []):
        stop_process(proc, log_handle)
    cluster["procs"] = []
    cluster["nginx_pid_file"] = None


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


def scrape_prometheus(base_url: str = HOST) -> str:
    try:
        with urllib.request.urlopen(base_url.rstrip("/") + "/actuator/prometheus", timeout=10) as response:
            return response.read().decode("utf-8", errors="replace")
    except Exception as exc:
        print(f"Warning: failed to scrape {base_url}/actuator/prometheus: {exc}", flush=True)
        return ""


def scrape_cluster_prometheus(ports: list[int]) -> list[str]:
    return [scrape_prometheus(f"http://127.0.0.1:{port}") for port in ports]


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


def _cluster_pids(cluster: dict) -> dict[str, int | None]:
    procs = cluster.get("procs", [])
    pids: dict[str, int | None] = {}
    if len(procs) == 1:
        pids["api"] = procs[0][0].pid
    else:
        for idx, (proc, _, _) in enumerate(procs, start=1):
            pids[f"api_{idx}"] = proc.pid
    if cluster.get("nginx_pid"):
        pids["nginx"] = cluster["nginx_pid"]
    pids["mysql"] = _find_pid_by_comm("mysqld")
    pids["redis"] = _find_pid_by_comm("redis-server")
    return pids


def run_single_phase(
    run_dir: Path,
    phase: str,
    users: int,
    seconds: int,
    spawn_rate: int,
    fixture_bundle: dict,
    cluster: dict,
    *,
    workload: str,
    http_client: str,
    record_artifacts: bool = True,
) -> tuple[int, dict, dict]:
    """Execute one Locust phase with Prometheus delta scraping & process resource sampling."""
    sub_bundle = {**fixture_bundle, "users": fixture_bundle["users"][:users]}
    api_ports = cluster["ports"]
    target_host = f"http://127.0.0.1:{cluster['lb_port']}"
    prom_before = scrape_cluster_prometheus(api_ports) if record_artifacts else []

    sampler = ProcessResourceSampler(_cluster_pids(cluster))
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
            "--host", target_host,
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
        print(
            f"Starting {phase} ({cluster['instances']} instance(s) -> {target_host}): "
            f"{users} users, spawn {spawn_rate}/s for {seconds}s",
            flush=True,
        )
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
        prom_after = scrape_cluster_prometheus(api_ports)
        if len(prom_after) == 1 and prom_after[0]:
            (run_dir / f"{phase}_prometheus.txt").write_text(prom_after[0], encoding="utf-8")
            metrics = summarize_prometheus_delta(prom_before[0] if prom_before else "", prom_after[0])
        elif len(prom_after) > 1:
            per_inst: list[dict] = []
            for idx, (before_txt, after_txt) in enumerate(zip(prom_before, prom_after), start=1):
                if after_txt:
                    (run_dir / f"{phase}_prometheus_inst{idx}.txt").write_text(after_txt, encoding="utf-8")
                    per_inst.append(summarize_prometheus_delta(before_txt, after_txt))
            if per_inst:
                # Aggregate primary counters across instances while preserving first instance snapshot structure.
                metrics = dict(per_inst[0])
                metrics["instances_scraped"] = len(per_inst)
                for bucket in ("product_list", "product_detail"):
                    hit = sum(item.get("cache", {}).get(bucket, {}).get("hit", 0) for item in per_inst)
                    miss = sum(item.get("cache", {}).get(bucket, {}).get("miss", 0) for item in per_inst)
                    total = hit + miss
                    metrics.setdefault("cache", {})[bucket] = {
                        "hit": hit,
                        "miss": miss,
                        "hit_rate_percent": round(100.0 * hit / total, 1) if total > 0 else 0.0,
                    }
                metrics["cache_evictions"] = {
                    "success": sum(item.get("cache_evictions", {}).get("success", 0) for item in per_inst),
                }
                metrics["business"] = {
                    "orders_placed": sum(item.get("business", {}).get("orders_placed", 0) for item in per_inst),
                }
                metrics["jvm_heap_used_mb"] = round(sum(item.get("jvm_heap_used_mb", 0.0) for item in per_inst), 1)
    return finished.returncode, metrics, resources


# --------------------------------------------------------------------------------------------
# Task 2.5 - experiments E1/E2/E3 (hotspot + duplicate scenarios in locustfile.py)
# --------------------------------------------------------------------------------------------
def seed_experiment_users(count: int) -> list[dict]:
    """Create `count` customers once (one real BCrypt hash, bulk INSERT) and log them in in parallel."""
    template_email = f"exp-template-{secrets.token_hex(4)}@example.com"
    api_post(
        "/api/auth/register",
        {"fullName": "Experiment Template", "email": template_email, "password": CUSTOMER_PASSWORD},
        expected=201,
    )
    bcrypt_hash = mysql_db(f"SELECT password_hash FROM users WHERE email='{template_email}'").strip()
    if not bcrypt_hash.startswith("$2"):
        raise RuntimeError("Failed to read BCrypt hash for the experiment template user")
    rows = ",".join(
        f"('exp-user-{idx:04d}@example.com','{bcrypt_hash}','Experiment User {idx:04d}')" for idx in range(1, count + 1)
    )
    mysql_db(f"INSERT INTO users (email, password_hash, full_name) VALUES {rows}")

    def login_one(idx: int) -> dict:
        email = f"exp-user-{idx:04d}@example.com"
        token = api_post("/api/auth/login", {"email": email, "password": CUSTOMER_PASSWORD})["accessToken"]
        return {"email": email, "password": CUSTOMER_PASSWORD, "token": token}

    workers = min(8, max(2, os.cpu_count() or 4))
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        users = list(pool.map(login_one, range(1, count + 1)))
    print(f"Prepared {len(users)} experiment users.", flush=True)
    return users


def create_experiment_product(spec) -> int:
    """New product with exactly `stock` units and a matching OPENING_BALANCE ledger row (ledger starts consistent)."""
    sku = f"EXP-{spec.run_id}".upper()
    mysql_db(
        "INSERT INTO products (sku, name, description, price, stock_quantity, status) "
        f"VALUES ('{sku}', 'Hotspot {spec.run_id}', 'Sản phẩm thí nghiệm Task 2.5', 199000.00, {spec.stock}, 'ACTIVE')"
    )
    product_id = int(mysql_db(f"SELECT id FROM products WHERE sku='{sku}'"))
    mysql_db(
        "INSERT INTO inventory_movements (product_id, order_id, movement_type, quantity_change, stock_before, "
        f"stock_after, reference_code, note) VALUES ({product_id}, NULL, 'OPENING_BALANCE', {spec.stock}, 0, "
        f"{spec.stock}, 'EXP-OPEN-{spec.run_id}', 'Tồn đầu thí nghiệm')"
    )
    subprocess.run(["redis-cli", "FLUSHDB"], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return product_id


def run_experiment_locust(spec, product_id: int, users: list[dict], out_dir: Path, lb_port: int) -> tuple[int, Path]:
    attempts = out_dir / f"{spec.run_id}_attempts.jsonl"
    attempts.unlink(missing_ok=True)
    bundle = {"users": [{**user, "product_id": product_id} for user in users[: spec.users]],
              "hot_product_ids": [product_id], "long_tail_product_ids": [product_id], "hotspot_product_ids": [product_id]}
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".json", prefix="exp-fixtures-", delete=False) as handle:
        json.dump(bundle, handle)
        fixture_path = Path(handle.name)
    command = [
        sys.executable, "-m", "locust", "-f", str(REPO / "performance/locustfile.py"), "--headless",
        "--host", f"http://127.0.0.1:{lb_port}", "-u", str(spec.users), "-r", str(spec.users), "-t", "120s",
        "--csv", str(out_dir / spec.run_id), "--html", str(out_dir / f"{spec.run_id}_report.html"),
    ]
    env = {**os.environ, "LOAD_FIXTURES_PATH": str(fixture_path), "LOAD_HTTP_CLIENT": "fast",
           "LOAD_SCENARIO_OUTPUT": str(attempts), **spec.locust_env()}
    try:
        with (out_dir / f"{spec.run_id}_locust.log").open("w", encoding="utf-8") as log:
            finished = subprocess.run(command, cwd=REPO, env=env, stdout=log, stderr=subprocess.STDOUT,
                                      check=False, timeout=240)
    finally:
        fixture_path.unlink(missing_ok=True)
    return finished.returncode, attempts


def drain_reservations(product_id: int, timeout_seconds: int) -> float:
    """Wait until the expiry job has released every overdue ACTIVE reservation of the product."""
    started = time.monotonic()
    while time.monotonic() - started < timeout_seconds:
        overdue = int(mysql_db(
            f"SELECT COUNT(*) FROM inventory_reservations WHERE product_id={product_id} "
            "AND status='ACTIVE' AND expires_at < NOW(6)"))
        active = int(mysql_db(
            f"SELECT COUNT(*) FROM inventory_reservations WHERE product_id={product_id} AND status='ACTIVE'"))
        if active == 0 and overdue == 0:
            break
        time.sleep(1.0)
    time.sleep(2.0)   # let the last expiry transaction commit before the audit
    return round(time.monotonic() - started, 1)


def collect_run_result(spec, product_id: int, locust_exit: int, attempts: Path, drain_seconds: float | None) -> dict:
    records = exp.load_records(attempts)
    if not records:
        raise RuntimeError(f"No attempts recorded in {attempts}; inspect {spec.run_id}_locust.log")
    summary = exp.summarize_attempts(spec, records)
    scalar = lambda sql: int(mysql_db(sql))  # noqa: E731
    invariants = exp.evaluate_invariants(scalar, spec, product_id)
    orders_on_product = int(mysql_db(
        f"SELECT COUNT(DISTINCT order_id) FROM order_items WHERE product_id={product_id}"))
    statuses: dict[str, int] = {}
    for line in mysql_db(
        "SELECT o.status, COUNT(*) FROM orders o JOIN order_items oi ON oi.order_id=o.id "
        f"WHERE oi.product_id={product_id} GROUP BY o.status"
    ).splitlines():
        if line.strip():
            name, count = line.split("\t")
            statuses[name] = int(count)
    checks = exp.client_checks(spec, summary, orders_on_product)
    return {
        "spec": exp.spec_dict(spec),
        "product_id": product_id,
        "locust_exit_code": locust_exit,
        "summary": summary,
        "invariants": invariants,
        "checks": checks,
        "sql_pass_rate": exp.sql_pass_rate(invariants),
        "passed": exp.run_passed(invariants, checks),
        "final_stock": int(mysql_db(f"SELECT stock_quantity FROM products WHERE id={product_id}")),
        "orders_on_product": orders_on_product,
        "order_status_counts": statuses,
        "drain_seconds": drain_seconds,
    }


def run_experiments(args) -> int:
    selection = ["e1", "e2", "e3"] if args.experiment.strip().lower() == "all" else args.experiment.split(",")
    runs = exp.plan_runs(selection)
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")
    if output(["git", "status", "--porcelain"]) and not env_bool("LOAD_ALLOW_DIRTY", False):
        raise RuntimeError("Commit source changes before benchmarking; use a clean Git checkout")
    global HOST
    HOST = f"http://127.0.0.1:{args.lb_port}"

    tuning = {
        "jvm_opts": os.environ.get("LOAD_JVM_OPTS", "-Xms1g -Xmx4g -XX:+UseG1GC"),
        "hikari_max_pool": int(os.environ.get("LOAD_HIKARI_MAX_POOL", "40")),
        "hikari_min_idle": int(os.environ.get("LOAD_HIKARI_MIN_IDLE", "10")),
        "tomcat_max_threads": int(os.environ.get("LOAD_TOMCAT_THREADS", "200")),
        "mysql_buffer_pool": os.environ.get("LOAD_MYSQL_BUFFER_POOL", "2G"),
        "mysql_max_connections": int(os.environ.get("LOAD_MYSQL_MAX_CONNECTIONS", "300")),
        "redis_maxmemory": os.environ.get("LOAD_REDIS_MAXMEMORY", "512mb"),
    }
    run_dir = WORKING / "single_store_load" / ("experiments-" + datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ"))
    run_dir.mkdir(parents=True, exist_ok=False)
    print(f"Evidence directory: {run_dir} ({len(runs)} runs planned)", flush=True)

    cluster: dict | None = None
    results: list[dict] = []
    try:
        redis_version, _ = prepare_system(tuning, install_nginx=False)
        database_password, mysql_version = prepare_mysql()
        jar_path = build_jar()
        admin_email = f"load-admin-{secrets.token_hex(5)}@example.com"
        admin_password = "Aa1!" + secrets.token_urlsafe(16)
        jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
        metadata = {
            "environment": "Kaggle CPU Notebook",
            "git_commit": output(["git", "rev-parse", "HEAD"]),
            "cpu_count": os.cpu_count(),
            "memory_gb": memory_gb(),
            "java_version": output(["java", "-version"]).splitlines()[0],
            "mysql_version": mysql_version,
            "redis_version": redis_version,
            "locust_version": output([sys.executable, "-m", "locust", "--version"]),
            "stock": exp.STOCK,
            "reservation_ttl_seconds": exp.RESERVATION_TTL_SECONDS,
            "runs": [exp.spec_dict(run) for run in runs],
        }
        users: list[dict] | None = None
        current_signature = None
        max_users = max(run.users for run in runs)
        for spec in runs:
            if spec.config_signature() != current_signature:
                stop_api_cluster(cluster)
                cluster = start_api_cluster(
                    jar_path, run_dir, database_password, admin_email, admin_password, jwt_secret,
                    instances=1, base_port=args.base_port, lb_port=args.lb_port, cache_enabled=True,
                    tuning=tuning, verify_migrations=(users is None), extra_env=spec.api_env(),
                )
                current_signature = spec.config_signature()
                if users is None:
                    users = seed_experiment_users(max_users)
                print(f"API config {spec.api_env()}", flush=True)
            print(f"=== {spec.run_id}: {spec.title}", flush=True)
            result: dict
            try:
                product_id = create_experiment_product(spec)
                exit_code, attempts = run_experiment_locust(spec, product_id, users, run_dir, args.lb_port)
                drain = None
                if spec.reservation:
                    drain = drain_reservations(product_id, exp.RESERVATION_TTL_SECONDS + 40)
                result = collect_run_result(spec, product_id, exit_code, attempts, drain)
            except Exception as error:  # noqa: BLE001 - keep going: report the infra failure of this run only
                print(f"Run {spec.run_id} failed: {error}", flush=True)
                result = {"spec": exp.spec_dict(spec), "error": str(error), "invariants": [], "checks": [],
                          "passed": False}
            results.append(result)
            print(f"    -> {'ERROR' if result.get('error') else ('PASS' if result['passed'] else 'FAIL')}", flush=True)
            (run_dir / "experiments_results.json").write_text(exp.results_to_json(results), encoding="utf-8")

        report = exp.build_experiment_report(results, metadata)
        (run_dir / "REPORT_TASK_2_5.md").write_text(report, encoding="utf-8")
        (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2, ensure_ascii=False), encoding="utf-8")
        all_passed = all(item["passed"] for item in results)
        print(report, flush=True)
        print(f"Finished. All invariants: {'PASS' if all_passed else 'FAIL'}. Evidence in {run_dir}", flush=True)
        return 0 if all_passed else 1
    finally:
        stop_api_cluster(cluster)


def main(argv: list[str] | None = None):
    args = parse_args(argv)
    if args.experiment.strip():
        raise SystemExit(run_experiments(args))
    if args.instances < 1:
        raise ValueError(f"--instances must be >= 1, got {args.instances}")
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")
    if output(["git", "status", "--porcelain"]) and not env_bool("LOAD_ALLOW_DIRTY", False):
        raise RuntimeError("Commit source changes before benchmarking; use a clean Git checkout")

    global HOST
    HOST = f"http://127.0.0.1:{args.lb_port}"

    profile_name = os.environ.get("LOAD_PROFILE", "phase2").strip().lower()
    dataset_scale = os.environ.get("LOAD_DATASET_SCALE", "large").strip().lower()
    workload = os.environ.get("LOAD_WORKLOAD", "phase1" if profile_name == "phase1" else "phase2").strip().lower()
    http_client = os.environ.get("LOAD_HTTP_CLIENT", "fast").strip().lower()
    cache_enabled = env_bool("PRODUCT_CACHE_ENABLED", True)
    compare_cache = env_bool("LOAD_COMPARE_CACHE", False)
    only_smoke = env_bool("LOAD_SMOKE_ONLY", False)
    warmup_seconds = int(os.environ.get("LOAD_WARMUP_SECONDS", "15"))
    rate_limit_backend = os.environ.get("RATE_LIMIT_BACKEND", "").strip().lower() or None
    needs_nginx = args.instances > 1 or args.compare_instances or args.verify_rate_limit

    phases = resolve_profile(profile_name)
    if only_smoke:
        phases = (phases[0],)
    max_users = max(users for _, users, _, _ in phases)

    default_jvm = "-Xms512m -Xmx2g -XX:+UseG1GC" if args.instances > 1 else "-Xms1g -Xmx4g -XX:+UseG1GC"
    tuning = {
        "jvm_opts": os.environ.get("LOAD_JVM_OPTS", default_jvm),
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

    cluster: dict | None = None
    try:
        redis_version, nginx_version = prepare_system(tuning, install_nginx=needs_nginx)
        database_password, mysql_version = prepare_mysql()
        jar_path = build_jar()

        admin_email = f"load-admin-{secrets.token_hex(5)}@example.com"
        admin_password = "Aa1!" + secrets.token_urlsafe(16)
        jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")

        cluster = start_api_cluster(
            jar_path,
            run_dir,
            database_password,
            admin_email,
            admin_password,
            jwt_secret,
            instances=args.instances,
            base_port=args.base_port,
            lb_port=args.lb_port,
            cache_enabled=cache_enabled,
            tuning=tuning,
            rate_limit_backend=rate_limit_backend,
            verify_migrations=True,
        )

        round_robin_probe = probe_round_robin(HOST, requests_count=10) if args.instances > 1 else None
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
            "nginx_version": nginx_version or "not-used",
            "locust_version": output([sys.executable, "-m", "locust", "--version"]),
            "load_profile": profile_name,
            "workload": workload,
            "http_client": http_client,
            "product_cache_enabled": cache_enabled,
            "api_instances": args.instances,
            "api_ports": cluster["ports"],
            "load_balancer": "nginx-round-robin" if args.instances > 1 else "none-direct",
            "rate_limit_backend": rate_limit_backend or "default",
            "round_robin_probe": round_robin_probe,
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
                cluster,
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
                cluster,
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
            stop_api_cluster(cluster)
            cluster = start_api_cluster(
                jar_path,
                run_dir,
                database_password,
                admin_email,
                admin_password,
                jwt_secret,
                instances=args.instances,
                base_port=args.base_port,
                lb_port=args.lb_port,
                cache_enabled=False,
                tuning=tuning,
                rate_limit_backend=rate_limit_backend,
                verify_migrations=False,
            )
            exit_code, metrics, resources = run_single_phase(
                run_dir,
                "cache_off_main",
                main_cfg[1],
                main_cfg[2],
                main_cfg[3],
                fixture_bundle,
                cluster,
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

        # Optional E9 horizontal scaling comparison: run alternate topology (1 vs 2 instances) on main phase.
        if args.compare_instances and any(p[0] == "main" for p in phases):
            main_cfg = next(p for p in phases if p[0] == "main")
            alt_instances = 1 if args.instances >= 2 else 2
            alt_phase = "single_main" if alt_instances == 1 else "lb_2inst_main"
            print(f"Starting E9 scaling comparison phase ({alt_phase}, {alt_instances} instance(s))...", flush=True)
            stop_api_cluster(cluster)
            cluster = start_api_cluster(
                jar_path,
                run_dir,
                database_password,
                admin_email,
                admin_password,
                jwt_secret,
                instances=alt_instances,
                base_port=args.base_port,
                lb_port=args.lb_port,
                cache_enabled=cache_enabled,
                tuning=tuning,
                rate_limit_backend=rate_limit_backend,
                verify_migrations=False,
            )
            exit_code, metrics, resources = run_single_phase(
                run_dir,
                alt_phase,
                main_cfg[1],
                main_cfg[2],
                main_cfg[3],
                fixture_bundle,
                cluster,
                workload=workload,
                http_client=http_client,
                record_artifacts=True,
            )
            metadata["phases"][alt_phase] = {
                "users": main_cfg[1],
                "duration_seconds": main_cfg[2],
                "spawn_rate": main_cfg[3],
                "instances": alt_instances,
                "exit_code": exit_code,
                "metrics": metrics,
                "resources": resources,
            }

        # Optional stateless verification: RATE_LIMIT_BACKEND=memory vs redis on 2 instances behind Nginx.
        if args.verify_rate_limit:
            print("Running Task 1.3 stateless rate-limit verification (memory vs redis on 2 instances)...", flush=True)
            configured_limit = int(os.environ.get("LOGIN_MAX_FAILURES", "5"))
            probe_results = {}
            for backend in ("memory", "redis"):
                stop_api_cluster(cluster)
                cluster = start_api_cluster(
                    jar_path,
                    run_dir,
                    database_password,
                    admin_email,
                    admin_password,
                    jwt_secret,
                    instances=2,
                    base_port=args.base_port,
                    lb_port=args.lb_port,
                    cache_enabled=cache_enabled,
                    tuning=tuning,
                    rate_limit_backend=backend,
                    verify_migrations=False,
                )
                probe_email = fixture_bundle["users"][0]["email"] if backend == "memory" else fixture_bundle["users"][1]["email"]
                probe_results[backend] = probe_login_rate_limit(
                    HOST,
                    probe_email,
                    max_attempts=configured_limit * 3,
                    client_ip=f"203.0.113.{10 if backend == 'memory' else 20}",
                )
            comparison = evaluate_rate_limit_comparison(
                probe_results["memory"],
                probe_results["redis"],
                configured_limit=configured_limit,
                instances=2,
            )
            metadata["rate_limit_verification"] = comparison
            (run_dir / "rate_limit_verification.json").write_text(
                json.dumps(comparison, indent=2), encoding="utf-8"
            )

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
        stop_api_cluster(cluster)


if __name__ == "__main__":
    main()
