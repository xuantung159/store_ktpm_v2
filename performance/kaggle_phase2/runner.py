"""Optimized Phase 2 Kaggle CPU load-test runner for Single Store Team.

Covers all 4 optimization pillars over the original performance/kaggle_run.py:
1. Full Phase 2 backend feature flags enabled & validated (ORDER_SEARCH_MODE=batch,
   AUTH_USER_CACHE_ENABLED=true, PRODUCT_CACHE_INVALIDATION_MODE=selective,
   PRODUCT_SEARCH_MODE=fulltext with automatic FULLTEXT index creation,
   INVENTORY_STRATEGY, RESERVATION_ENABLED, IDEMPOTENCY_ENABLED).
2. Multi-instance & distributed security parity with compose.scale.yaml:
   - APP_SCHEDULING_ENABLED=true on leader api-1 only, false on api-2..N.
   - LOGIN_ATTEMPT_BACKEND=redis, TOKEN_BLACKLIST_BACKEND=redis, RATE_LIMIT_BACKEND=redis when multi-instance.
   - RATE_LIMIT_ENABLED=false during throughput phases (prevents 127.0.0.1 429 trap) and
     explicitly ON with RATE_LIMIT_TRUST_FORWARDED_FOR=true during --verify-rate-limit.
   - Parallel boot of API instances 2..N after Flyway finishes on instance 1.
3. Kaggle CPU / I/O performance & accuracy:
   - Idempotent package/JAR checks; MySQL tuning (skip-log-bin, flush_log_at_trx_commit=2, ft_min_token_size=3).
   - Multi-process Locust (`--processes auto|N`) to prevent client GIL saturation at 120-200 users.
   - ProcessResourceSampler tracks API(s), Nginx, MySQL, Redis, AND Locust process tree.
   - Extended Phase 2 DB integrity audit (adds inventory_reservations & idempotency_keys checks).
4. Rich reporting & observability:
   - Scrapes Prometheus per instance + Redis INFO stats before/after each phase.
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
import shutil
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

REPO = Path(__file__).resolve().parent.parent.parent
if str(REPO) not in sys.path:
    sys.path.insert(0, str(REPO))

from performance.kaggle_dataset import generate_seed_sql, resolve_preset
from performance.kaggle_phase2.config import (
    Phase2FeatureFlags,
    RuntimeTuning,
    build_api_env,
    env_bool,
    render_mysql_config,
    render_nginx_config,
    resolve_instance_ports,
    resolve_locust_processes,
    resolve_profile,
)
from performance.kaggle_phase2.report import (
    aggregate_cluster_prometheus,
    build_report,
    summarize_prometheus_delta,
    summarize_redis_delta,
)
from performance.verify_stateless_lb import (
    evaluate_rate_limit_comparison,
    probe_login_rate_limit,
    probe_round_robin,
)

WORKING = Path("/kaggle/working")
HOST = "http://127.0.0.1:18080"
CUSTOMER_PASSWORD = "LoadCustomer@123"
LOCUSTFILE = Path(__file__).resolve().parent / "locustfile.py"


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


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Run optimized Phase 2 Single Store load test on Kaggle CPU")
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
        "--reuse-jar",
        action="store_true",
        default=env_bool("LOAD_REUSE_JAR", False),
        help="Skip Maven build if target/single-store-service-*.jar already exists",
    )
    parser.add_argument(
        "--force-install",
        action="store_true",
        default=env_bool("LOAD_FORCE_INSTALL", False),
        help="Force apt-get / pip install even if dependencies are already present",
    )
    return parser.parse_args(argv)


def run(command, **kwargs):
    print("Running:", " ".join(str(part) for part in command), flush=True)
    return subprocess.run(command, check=True, cwd=REPO, **kwargs)


def output(command) -> str:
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


def _child_pids(root_pid: int) -> list[int]:
    """Return root_pid plus any direct/indirect child PIDs found in /proc."""
    proc = Path("/proc")
    if not proc.is_dir():
        return [root_pid]
    parent_to_children: dict[int, list[int]] = {}
    for entry in proc.iterdir():
        if not entry.name.isdigit():
            continue
        pid = int(entry.name)
        try:
            stat_text = (entry / "stat").read_text(encoding="utf-8")
            rparen = stat_text.rfind(")")
            ppid = int(stat_text[rparen + 2:].split()[1])
            parent_to_children.setdefault(ppid, []).append(pid)
        except (OSError, ValueError, IndexError):
            continue
    result: list[int] = []
    stack = [root_pid]
    seen: set[int] = set()
    while stack:
        current = stack.pop()
        if current in seen:
            continue
        seen.add(current)
        result.append(current)
        stack.extend(parent_to_children.get(current, ()))
    return result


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
    """Samples /proc RSS & CPU ticks for fixed PIDs and dynamic process trees (e.g., Locust workers)."""

    def __init__(self, pids: dict[str, int | None], *, tree_keys: set[str] | None = None, interval_s: float = 2.0):
        self.pids = {k: v for k, v in pids.items() if v is not None}
        self.tree_keys = set(tree_keys or ())
        self.interval_s = interval_s
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._peak_rss: dict[str, float] = {k: 0.0 for k in self.pids}
        self._start_cpu: dict[str, dict[int, int]] = {k: {} for k in self.pids}
        self._last_cpu: dict[str, dict[int, int]] = {k: {} for k in self.pids}
        self._start_time = 0.0
        self._end_time = 0.0

    def _sample_once(self, *, initial: bool = False) -> None:
        for name, root_pid in list(self.pids.items()):
            target_pids = _child_pids(root_pid) if name in self.tree_keys else [root_pid]
            total_rss = 0.0
            for pid in target_pids:
                sample = _read_proc_rss_mb_and_cpu_ticks(pid)
                if sample is None:
                    continue
                rss_mb, ticks = sample
                total_rss += rss_mb
                if initial or pid not in self._start_cpu[name]:
                    # Newly spawned worker processes start from 0 ticks relative to phase start if seen later.
                    self._start_cpu[name][pid] = ticks if initial else 0
                self._last_cpu[name][pid] = ticks
            self._peak_rss[name] = max(self._peak_rss[name], total_rss)

    def start(self) -> None:
        self._start_time = time.monotonic()
        self._sample_once(initial=True)
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def _loop(self) -> None:
        while not self._stop.wait(self.interval_s):
            self._sample_once(initial=False)

    def stop(self) -> dict[str, dict[str, float]]:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=5.0)
        self._sample_once(initial=False)
        self._end_time = time.monotonic()
        elapsed = max(0.1, self._end_time - self._start_time)
        clk_tck = os.sysconf("SC_CLK_TCK") if hasattr(os, "sysconf") else 100
        summary: dict[str, dict[str, float]] = {}
        for name in self.pids:
            delta_ticks = 0
            for pid, end_t in self._last_cpu.get(name, {}).items():
                start_t = self._start_cpu.get(name, {}).get(pid, 0)
                delta_ticks += max(0, end_t - start_t)
            cpu_pct = round(100.0 * (delta_ticks / clk_tck) / elapsed, 1)
            summary[name] = {
                "peak_rss_mb": round(self._peak_rss.get(name, 0.0), 1),
                "avg_cpu_percent": cpu_pct,
            }
        return summary


def prepare_system(
    tuning: RuntimeTuning,
    *,
    install_nginx: bool = False,
    force_install: bool = False,
) -> tuple[str, str]:
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")

    java_home = Path("/usr/lib/jvm/java-21-openjdk-amd64")
    packages: list[str] = []
    if force_install or shutil.which("mysqld") is None:
        packages.append("mysql-server")
    if force_install or shutil.which("redis-server") is None:
        packages.append("redis-server")
    if force_install or not (java_home / "bin/java").exists():
        packages.append("openjdk-21-jdk-headless")
    if install_nginx and (force_install or shutil.which("nginx") is None):
        packages.append("nginx")

    if packages:
        run(["apt-get", "update", "-qq"])
        run(
            ["apt-get", "install", "-y", *packages],
            env={**os.environ, "DEBIAN_FRONTEND": "noninteractive"},
        )
    if not (java_home / "bin/java").exists():
        raise RuntimeError("JDK 21 not installed at expected Ubuntu path; inspect java -version")
    os.environ["JAVA_HOME"] = str(java_home)
    os.environ["PATH"] = f"{java_home / 'bin'}:{os.environ['PATH']}"

    mysql_conf_dir = Path("/etc/mysql/mysql.conf.d")
    if mysql_conf_dir.is_dir():
        (mysql_conf_dir / "99-kaggle-load.cnf").write_text(render_mysql_config(tuning), encoding="utf-8")

    locust_installed = False
    if not force_install:
        try:
            locust_installed = "2.32.1" in output([sys.executable, "-m", "locust", "--version"])
        except Exception:
            locust_installed = False
    if not locust_installed:
        run([sys.executable, "-m", "pip", "install", "-q", "locust==2.32.1"])

    run(["service", "mysql", "restart"])
    run(["service", "redis-server", "start"])
    run(["redis-cli", "CONFIG", "SET", "maxmemory", tuning.redis_maxmemory])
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


def ensure_product_search_indexes() -> bool:
    """Idempotently create FULLTEXT + keyset indexes required by PRODUCT_SEARCH_MODE=fulltext."""
    existing_raw = mysql(
        "SELECT DISTINCT index_name FROM information_schema.statistics "
        "WHERE table_schema='single_store_team' AND table_name='products'"
    )
    existing = {line.strip() for line in existing_raw.splitlines() if line.strip()}
    created = False
    if "ft_products_name_description" not in existing:
        print("Creating FULLTEXT index ft_products_name_description on products(name, description)...", flush=True)
        mysql("ALTER TABLE single_store_team.products ADD FULLTEXT INDEX ft_products_name_description (name, description)")
        created = True
    if "idx_products_status_id" not in existing:
        print("Creating index idx_products_status_id on products(status, id)...", flush=True)
        mysql("ALTER TABLE single_store_team.products ADD INDEX idx_products_status_id (status, id)")
        created = True
    if created:
        mysql("ANALYZE TABLE single_store_team.products")
    return True


def build_jar(*, reuse_jar: bool = False) -> Path:
    def find_jars() -> list[Path]:
        return [
            item for item in (REPO / "target").glob("single-store-service-*.jar")
            if not item.name.endswith(".original")
        ]

    if reuse_jar:
        existing = find_jars()
        if len(existing) == 1:
            print(f"Reusing existing JAR: {existing[0]}", flush=True)
            return existing[0]

    run(["bash", "./mvnw", "-B", "-Dmaven.test.skip=true", "package"])
    jars = find_jars()
    if len(jars) != 1:
        raise RuntimeError(f"Expected one Spring Boot JAR, found {jars}")
    return jars[0]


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


def start_api(
    jar_path: Path,
    log_path: Path,
    database_password: str,
    admin_email: str,
    admin_password: str,
    jwt_secret: str,
    *,
    flags: Phase2FeatureFlags,
    tuning: RuntimeTuning,
    port: int = 18080,
    is_leader: bool = True,
    flyway_enabled: bool = True,
    verify_migrations: bool = True,
    env_overrides: dict[str, str] | None = None,
):
    env = build_api_env(
        base_env=dict(os.environ),
        port=port,
        database_password=database_password,
        admin_email=admin_email,
        admin_password=admin_password,
        jwt_secret=jwt_secret,
        flags=flags,
        tuning=tuning,
        is_leader=is_leader,
        flyway_enabled=flyway_enabled,
        overrides=env_overrides,
    )
    jvm_args = tuning.jvm_opts.split()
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
                    "('users','products','orders','order_items','cart_items','inventory_movements',"
                    "'inventory_reservations','idempotency_keys')"
                )
            )
            if tables != 8:
                raise RuntimeError(f"Expected 8 Phase 2 tables, got {tables}")
        return process, api_log
    except Exception:
        stop_process(process, api_log)
        raise


def start_nginx(ports: list[int], run_dir: Path, *, listen_port: int = 18080) -> tuple[Path, int | None]:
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
    flags: Phase2FeatureFlags,
    tuning: RuntimeTuning,
    verify_migrations: bool = True,
    env_overrides: dict[str, str] | None = None,
) -> dict:
    """Start 1 direct API or N APIs behind Nginx: leader boots first (Flyway+scheduling), followers boot in parallel."""
    ports = resolve_instance_ports(instances, base_port=base_port, single_port=lb_port)
    per_inst_tuning = tuning.for_instance(instances)
    procs: list[tuple[subprocess.Popen, object, int]] = []
    nginx_pid_file: Path | None = None
    nginx_pid: int | None = None

    try:
        # 1. Leader instance runs Flyway & owns scheduled jobs (matches compose.scale.yaml api-1).
        leader_log = run_dir / ("api.log" if instances == 1 else "api-1.log")
        leader_proc, leader_handle = start_api(
            jar_path,
            leader_log,
            database_password,
            admin_email,
            admin_password,
            jwt_secret,
            flags=flags,
            tuning=per_inst_tuning,
            port=ports[0],
            is_leader=True,
            flyway_enabled=True,
            verify_migrations=verify_migrations,
            env_overrides=env_overrides,
        )
        procs.append((leader_proc, leader_handle, ports[0]))

        # 2. Boot follower instances in parallel (Flyway & scheduling disabled).
        if len(ports) > 1:
            def boot_follower(idx_port: tuple[int, int]):
                idx, port = idx_port
                p, h = start_api(
                    jar_path,
                    run_dir / f"api-{idx}.log",
                    database_password,
                    admin_email,
                    admin_password,
                    jwt_secret,
                    flags=flags,
                    tuning=per_inst_tuning,
                    port=port,
                    is_leader=False,
                    flyway_enabled=False,
                    verify_migrations=False,
                    env_overrides=env_overrides,
                )
                return p, h, port

            with concurrent.futures.ThreadPoolExecutor(max_workers=len(ports) - 1) as pool:
                follower_results = list(pool.map(boot_follower, list(enumerate(ports[1:], start=2))))
            procs.extend(follower_results)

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


def scrape_redis_info() -> str:
    try:
        stats = output(["redis-cli", "INFO", "stats"])
        mem = output(["redis-cli", "INFO", "memory"])
        return stats + "\n" + mem
    except Exception:
        return ""


def seed_large_dataset(scale: str, max_users: int, *, ensure_fulltext_index: bool = True) -> dict:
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

    fulltext_ready = ensure_product_search_indexes() if ensure_fulltext_index else False
    subprocess.run(["redis-cli", "FLUSHDB"], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    manifest["seed_duration_seconds"] = round(time.monotonic() - t0, 2)
    manifest["fulltext_index_ready"] = fulltext_ready
    print(
        f"Seeded dataset preset='{preset.name}': {manifest['inserted_rows']['total']:,} rows "
        f"({manifest['inserted_rows']['products']:,} products, {manifest['inserted_rows']['orders']:,} orders, "
        f"fulltext_index={fulltext_ready}) in {manifest['seed_duration_seconds']}s.",
        flush=True,
    )
    return manifest


def prepare_fixture_bundle(seed_manifest: dict, needed_users: int) -> dict:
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
    """Verify Phase 1 + Phase 2 invariants (stock, ledger, reservations, idempotency_keys)."""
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
    orphaned_active_reservations = int(
        mysql(
            "SELECT COUNT(*) FROM single_store_team.inventory_reservations r "
            "JOIN single_store_team.orders o ON o.id = r.order_id "
            "WHERE r.status = 'ACTIVE' AND o.status <> 'PENDING_PAYMENT'"
        )
    )
    stuck_processing_idempotency = int(
        mysql("SELECT COUNT(*) FROM single_store_team.idempotency_keys WHERE status = 'PROCESSING'")
    )
    table_counts = {}
    for table in (
        "users",
        "products",
        "orders",
        "order_items",
        "cart_items",
        "inventory_movements",
        "inventory_reservations",
        "idempotency_keys",
    ):
        table_counts[table] = int(mysql(f"SELECT COUNT(*) FROM single_store_team.{table}"))

    passed = (
        negative_stock == 0
        and invalid_movements == 0
        and ledger_mismatches == 0
        and orders_without_items == 0
        and orphaned_active_reservations == 0
        and stuck_processing_idempotency == 0
    )
    return {
        "passed": passed,
        "negative_stock_products": negative_stock,
        "invalid_movement_equations": invalid_movements,
        "stock_ledger_mismatches": ledger_mismatches,
        "orders_without_items": orders_without_items,
        "orphaned_active_reservations": orphaned_active_reservations,
        "stuck_processing_idempotency_keys": stuck_processing_idempotency,
        "final_table_counts": table_counts,
    }


def _cluster_pids(cluster: dict, *, locust_pid: int | None = None) -> dict[str, int | None]:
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
    if locust_pid is not None:
        pids["locust"] = locust_pid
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
    flags: Phase2FeatureFlags,
    workload: str,
    http_client: str,
    locust_processes_setting: str,
    record_artifacts: bool = True,
) -> tuple[int, dict, dict, dict, int]:
    """Execute one Locust phase with Prometheus + Redis delta scraping & full process-tree resource sampling."""
    sub_bundle = {**fixture_bundle, "users": fixture_bundle["users"][:users]}
    api_ports = cluster["ports"]
    target_host = f"http://127.0.0.1:{cluster['lb_port']}"
    locust_procs = resolve_locust_processes(locust_processes_setting, users=users)

    prom_before = scrape_cluster_prometheus(api_ports) if record_artifacts else []
    redis_before = scrape_redis_info() if record_artifacts else ""

    fixture_path: Path | None = None
    sampler: ProcessResourceSampler | None = None
    exit_code = 1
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
            "-f", str(LOCUSTFILE),
            "--headless",
            "--host", target_host,
            "-u", str(users),
            "-r", str(spawn_rate),
            "-t", f"{seconds}s",
        ]
        if locust_procs > 1:
            command += ["--processes", str(locust_procs)]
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
            "IDEMPOTENCY_ENABLED": "true" if flags.idempotency_enabled else "false",
            "RESERVATION_ENABLED": "true" if flags.reservation_enabled else "false",
            "LOAD_SYNTHETIC_CLIENT_IP": "1" if flags.rate_limit_enabled else "0",
        }
        log_file = (run_dir / f"{phase}_locust.log") if record_artifacts else (run_dir / "warmup_locust.log")
        print(
            f"Starting {phase} ({cluster['instances']} API inst -> {target_host}, locust_procs={locust_procs}): "
            f"{users} users, spawn {spawn_rate}/s for {seconds}s",
            flush=True,
        )
        with log_file.open("w", encoding="utf-8") as log:
            locust_proc = subprocess.Popen(
                command,
                cwd=REPO,
                env=env,
                stdout=log,
                stderr=subprocess.STDOUT,
            )
            sampler = ProcessResourceSampler(
                _cluster_pids(cluster, locust_pid=locust_proc.pid),
                tree_keys={"locust"},
            )
            sampler.start()
            try:
                exit_code = locust_proc.wait(timeout=seconds + 180)
            except subprocess.TimeoutExpired:
                locust_proc.kill()
                locust_proc.wait()
                raise
    finally:
        resources = sampler.stop() if sampler is not None else {}
        if fixture_path is not None:
            fixture_path.unlink(missing_ok=True)

    metrics: dict = {}
    redis_stats: dict = {}
    if record_artifacts:
        prom_after = scrape_cluster_prometheus(api_ports)
        redis_after = scrape_redis_info()
        redis_stats = summarize_redis_delta(redis_before, redis_after)
        per_inst: list[dict] = []
        for idx, (before_txt, after_txt) in enumerate(zip(prom_before, prom_after), start=1):
            if after_txt:
                suffix = "" if len(prom_after) == 1 else f"_inst{idx}"
                (run_dir / f"{phase}_prometheus{suffix}.txt").write_text(after_txt, encoding="utf-8")
                per_inst.append(summarize_prometheus_delta(before_txt, after_txt))
        metrics = aggregate_cluster_prometheus(per_inst)
    return exit_code, metrics, resources, redis_stats, locust_procs


def main(argv: list[str] | None = None):
    args = parse_args(argv)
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
    locust_processes_setting = os.environ.get("LOAD_LOCUST_PROCESSES", "auto").strip().lower()
    compare_cache = env_bool("LOAD_COMPARE_CACHE", False)
    only_smoke = env_bool("LOAD_SMOKE_ONLY", False)
    warmup_seconds = int(os.environ.get("LOAD_WARMUP_SECONDS", "15"))

    flags = Phase2FeatureFlags.from_env(instances=args.instances)
    tuning = RuntimeTuning.from_env(instances=args.instances)
    needs_nginx = args.instances > 1 or args.compare_instances or args.verify_rate_limit

    phases = resolve_profile(profile_name)
    if only_smoke:
        phases = (phases[0],)
    max_users = max(users for _, users, _, _ in phases)

    run_dir = WORKING / "single_store_load_phase2" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    run_dir.mkdir(parents=True, exist_ok=False)
    print(f"Evidence directory: {run_dir}", flush=True)

    cluster: dict | None = None
    try:
        redis_version, nginx_version = prepare_system(
            tuning,
            install_nginx=needs_nginx,
            force_install=args.force_install,
        )
        database_password, mysql_version = prepare_mysql()
        jar_path = build_jar(reuse_jar=args.reuse_jar)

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
            flags=flags,
            tuning=tuning,
            verify_migrations=True,
        )

        round_robin_probe = probe_round_robin(HOST, requests_count=10) if args.instances > 1 else None
        seed_manifest = seed_large_dataset(
            dataset_scale,
            max_users=max_users,
            ensure_fulltext_index=(flags.product_search_mode == "fulltext"),
        )
        fixture_bundle = prepare_fixture_bundle(seed_manifest, needed_users=max_users)

        metadata = {
            "started_at_utc": datetime.now(timezone.utc).isoformat(),
            "environment": "Kaggle CPU Notebook (Phase 2 Optimized)",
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
            "locust_processes_setting": locust_processes_setting,
            "product_cache_enabled": flags.product_cache_enabled,
            "feature_flags": flags.to_dict(),
            "api_instances": args.instances,
            "api_ports": cluster["ports"],
            "load_balancer": "nginx-round-robin" if args.instances > 1 else "none-direct",
            "rate_limit_backend": flags.rate_limit_backend,
            "round_robin_probe": round_robin_probe,
            "tuning": tuning.to_dict(),
            "dataset": {
                "preset": seed_manifest["preset"],
                "seed": seed_manifest["seed"],
                "seed_duration_seconds": seed_manifest["seed_duration_seconds"],
                "fulltext_index_ready": seed_manifest.get("fulltext_index_ready", False),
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
                flags=flags,
                workload=workload,
                http_client=http_client,
                locust_processes_setting="1",
                record_artifacts=False,
            )

        for phase, users, seconds, spawn_rate in phases:
            exit_code, metrics, resources, redis_stats, used_procs = run_single_phase(
                run_dir,
                phase,
                users,
                seconds,
                spawn_rate,
                fixture_bundle,
                cluster,
                flags=flags,
                workload=workload,
                http_client=http_client,
                locust_processes_setting=locust_processes_setting,
                record_artifacts=True,
            )
            metadata["phases"][phase] = {
                "users": users,
                "duration_seconds": seconds,
                "spawn_rate": spawn_rate,
                "locust_processes": used_procs,
                "exit_code": exit_code,
                "metrics": metrics,
                "redis_stats": redis_stats,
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

        # Optional A/B comparison: disable Product Cache & Auth User Cache on same large dataset.
        if compare_cache and flags.product_cache_enabled and any(p[0] == "main" for p in phases):
            main_cfg = next(p for p in phases if p[0] == "main")
            print("Starting A/B comparison phase (PRODUCT_CACHE_ENABLED=false, AUTH_USER_CACHE_ENABLED=false)...", flush=True)
            stop_api_cluster(cluster)
            subprocess.run(["redis-cli", "FLUSHDB"], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            cache_off_flags = Phase2FeatureFlags(
                **{**flags.to_dict(), "product_cache_enabled": False, "auth_user_cache_enabled": False}
            )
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
                flags=cache_off_flags,
                tuning=tuning,
                verify_migrations=False,
            )
            exit_code, metrics, resources, redis_stats, used_procs = run_single_phase(
                run_dir,
                "cache_off_main",
                main_cfg[1],
                main_cfg[2],
                main_cfg[3],
                fixture_bundle,
                cluster,
                flags=cache_off_flags,
                workload=workload,
                http_client=http_client,
                locust_processes_setting=locust_processes_setting,
                record_artifacts=True,
            )
            metadata["phases"]["cache_off_main"] = {
                "users": main_cfg[1],
                "duration_seconds": main_cfg[2],
                "spawn_rate": main_cfg[3],
                "locust_processes": used_procs,
                "exit_code": exit_code,
                "metrics": metrics,
                "redis_stats": redis_stats,
                "resources": resources,
            }

        # Optional E9 scaling comparison: alternate topology (1 vs 2 instances behind Nginx).
        if args.compare_instances and any(p[0] == "main" for p in phases):
            main_cfg = next(p for p in phases if p[0] == "main")
            alt_instances = 1 if args.instances >= 2 else 2
            alt_phase = "single_main" if alt_instances == 1 else "lb_2inst_main"
            print(f"Starting E9 scaling comparison phase ({alt_phase}, {alt_instances} instance(s))...", flush=True)
            stop_api_cluster(cluster)
            alt_flags = Phase2FeatureFlags.from_env(instances=alt_instances)
            alt_tuning = RuntimeTuning.from_env(instances=alt_instances)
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
                flags=alt_flags,
                tuning=alt_tuning,
                verify_migrations=False,
            )
            exit_code, metrics, resources, redis_stats, used_procs = run_single_phase(
                run_dir,
                alt_phase,
                main_cfg[1],
                main_cfg[2],
                main_cfg[3],
                fixture_bundle,
                cluster,
                flags=alt_flags,
                workload=workload,
                http_client=http_client,
                locust_processes_setting=locust_processes_setting,
                record_artifacts=True,
            )
            metadata["phases"][alt_phase] = {
                "users": main_cfg[1],
                "duration_seconds": main_cfg[2],
                "spawn_rate": main_cfg[3],
                "instances": alt_instances,
                "locust_processes": used_procs,
                "exit_code": exit_code,
                "metrics": metrics,
                "redis_stats": redis_stats,
                "resources": resources,
            }

        # Optional Task 1.3 stateless verification: explicitly enables rate-limit + trust-forwarded-for on 2 instances.
        if args.verify_rate_limit:
            print("Running Task 1.3 stateless rate-limit verification (memory vs redis on 2 instances)...", flush=True)
            configured_limit = int(os.environ.get("LOGIN_MAX_FAILURES", "5"))
            probe_results = {}
            for backend in ("memory", "redis"):
                stop_api_cluster(cluster)
                verify_flags = Phase2FeatureFlags(
                    **{
                        **flags.to_dict(),
                        "rate_limit_backend": backend,
                        "rate_limit_enabled": True,
                        "rate_limit_trust_forwarded_for": True,
                        "login_attempt_backend": backend,
                        "token_blacklist_backend": backend,
                    }
                )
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
                    flags=verify_flags,
                    tuning=RuntimeTuning.from_env(instances=2),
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
