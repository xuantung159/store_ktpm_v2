"""Run a reproducible Single Store Team load test inside a fresh Kaggle CPU notebook.

This deliberately refuses to run outside Kaggle or against an existing schema.
It starts MySQL and the Spring Boot JAR directly; Docker is not required there.
"""

import argparse
import base64
import json
import os
import platform
import re
import secrets
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

from report import build_report


REPO = Path(__file__).resolve().parent.parent
WORKING = Path("/kaggle/working")
HOST = "http://127.0.0.1:18080"
PHASES = (
    ("smoke", 5, 60),
    ("baseline", 10, 120),
    ("main", 30, 300),
    ("high", 60, 300),
)
MIGRATION_BASELINE = {"1", "2", "3"}
SCENARIOS = ("mixed", "saturation", "orders_heavy", "search", "login_attack")
APP_OPTIONS = {
    "product_search_mode": "PRODUCT_SEARCH_MODE",
    "order_search_mode": "ORDER_SEARCH_MODE",
    "rate_limit_backend": "RATE_LIMIT_BACKEND",
    "rate_limit_enabled": "RATE_LIMIT_ENABLED",
    "product_cache_enabled": "PRODUCT_CACHE_ENABLED",
    "product_cache_invalidation_mode": "PRODUCT_CACHE_INVALIDATION_MODE",
    "auth_user_cache_enabled": "AUTH_USER_CACHE_ENABLED",
}


def run(command, **kwargs):
    print("Running:", " ".join(str(part) for part in command), flush=True)
    return subprocess.run(command, check=True, cwd=REPO, **kwargs)


def output(command):
    return subprocess.check_output(command, cwd=REPO, text=True, stderr=subprocess.STDOUT).strip()


def mysql(sql):
    return output(["mysql", "-uroot", "-N", "-e", sql])


def mysql_global_status():
    raw = mysql("SHOW GLOBAL STATUS WHERE Variable_name IN ('Com_select', 'Questions')")
    result = {}
    for line in raw.splitlines():
        fields = line.split()
        if len(fields) == 2:
            result[fields[0]] = int(fields[1])
    return result


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=SCENARIOS,
                        help="run one Task 3.6 workload; omit to run the existing four-phase baseline")
    parser.add_argument("--experiment-id", choices=("E4", "E4b", "E5", "E6", "E7", "E8"),
                        help="label this Kaggle run for the Task 3.6 comparison table")
    parser.add_argument("--users", type=int, default=30, help="virtual users for a non-saturation experiment")
    parser.add_argument("--duration-seconds", type=int, default=300,
                        help="measured duration for a non-saturation experiment")
    parser.add_argument("--spawn-rate", type=int, default=5)
    parser.add_argument("--orders-per-user", type=int, default=100,
                        help="orders seeded for each orders_heavy user (50-200)")
    parser.add_argument("--product-count", type=int, default=100_000,
                        help="products seeded for search (50,000-100,000)")
    parser.add_argument("--search-term", default="Laptop")
    parser.add_argument("--deep-page", type=int, default=100)
    parser.add_argument("--order-write-percent", type=float, default=5,
                        help="share of order-create tasks in mixed/saturation E4 workloads")
    parser.add_argument("--saturation-step-users", type=int, default=10)
    parser.add_argument("--saturation-step-seconds", type=int, default=60)
    parser.add_argument("--saturation-max-users", type=int, default=200)
    parser.add_argument("--product-search-mode", choices=("like", "fulltext"))
    parser.add_argument("--order-search-mode", choices=("n_plus_one", "batch"))
    parser.add_argument("--rate-limit-backend", choices=("memory", "redis"))
    parser.add_argument("--rate-limit-enabled", choices=("true", "false"))
    parser.add_argument("--product-cache-enabled", choices=("true", "false"))
    parser.add_argument("--product-cache-invalidation-mode", choices=("full", "selective"))
    parser.add_argument("--auth-user-cache-enabled", choices=("true", "false"))
    args = parser.parse_args(argv)
    if args.users < 1 or args.duration_seconds < 1 or args.spawn_rate < 1:
        parser.error("users, duration-seconds and spawn-rate must be positive")
    if not 50 <= args.orders_per_user <= 200:
        parser.error("orders-per-user must be between 50 and 200")
    if not 50_000 <= args.product_count <= 100_000:
        parser.error("product-count must be between 50,000 and 100,000")
    if not args.search_term.strip() or args.deep_page < 1:
        parser.error("search-term must not be empty and deep-page must be >= 1")
    if not 0 <= args.order_write_percent <= 100:
        parser.error("order-write-percent must be between 0 and 100")
    if min(args.saturation_step_users, args.saturation_step_seconds, args.saturation_max_users) < 1:
        parser.error("saturation settings must be positive")
    if args.saturation_max_users % args.saturation_step_users:
        parser.error("saturation-max-users must be divisible by saturation-step-users")
    if args.scenario == "search" and args.users > 200:
        parser.error("search supports at most 200 fixture users")
    if args.scenario == "orders_heavy" and args.users > 200:
        parser.error("orders_heavy supports at most 200 fixture users")
    return args


def prepare_system():
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")
    run(["apt-get", "update", "-qq"])
    run(["apt-get", "install", "-y", "mysql-server", "redis-server", "openjdk-21-jdk-headless"],
        env={**os.environ, "DEBIAN_FRONTEND": "noninteractive"})
    java_home = Path("/usr/lib/jvm/java-21-openjdk-amd64")
    if not (java_home / "bin/java").exists():
        raise RuntimeError("JDK 21 not installed at expected Ubuntu path; inspect java -version")
    os.environ["JAVA_HOME"] = str(java_home)
    os.environ["PATH"] = f"{java_home / 'bin'}:{os.environ['PATH']}"
    run([sys.executable, "-m", "pip", "install", "locust==2.32.1"])
    run(["service", "mysql", "start"])
    run(["service", "redis-server", "start"])
    if output(["redis-cli", "ping"]) != "PONG":
        raise RuntimeError("Redis did not start; product cache and rate-limit experiments require Redis")


def prepare_mysql():
    version = mysql("SELECT VERSION()")
    if not version.startswith("8."):
        raise RuntimeError(f"Expected MySQL 8.x, found {version}")
    database_password = secrets.token_urlsafe(24)
    mysql("CREATE DATABASE IF NOT EXISTS single_store_team CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")
    existing = int(mysql("SELECT COUNT(*) FROM information_schema.tables "
                         "WHERE table_schema='single_store_team'"))
    if existing:
        raise RuntimeError("single_store_team is not empty; use a fresh Kaggle session")
    for host in ("localhost", "127.0.0.1"):
        mysql(f"CREATE USER IF NOT EXISTS 'load_user'@'{host}' IDENTIFIED BY '{database_password}'; "
              f"GRANT ALL PRIVILEGES ON single_store_team.* TO 'load_user'@'{host}'")
    return database_password, version


def start_api(run_dir, database_password, args):
    run(["bash", "./mvnw", "-B", "-Dmaven.test.skip=true", "package"])
    jars = [item for item in (REPO / "target").glob("single-store-service-*.jar")
            if not item.name.endswith(".original")]
    if len(jars) != 1:
        raise RuntimeError(f"Expected one Spring Boot JAR, found {jars}")
    admin_email = f"load-admin-{secrets.token_hex(5)}@example.com"
    admin_password = "Aa1!" + secrets.token_urlsafe(16)
    jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    env = {**os.environ,
           "SPRING_PROFILES_ACTIVE": "mysql", "SERVER_PORT": "18080",
           "DB_URL": "jdbc:mysql://127.0.0.1:3306/single_store_team?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC&useSSL=false&allowPublicKeyRetrieval=true",
           "DB_USERNAME": "load_user", "DB_PASSWORD": database_password,
           "SPRING_JPA_HIBERNATE_DDL_AUTO": "validate",
           "REDIS_HOST": "127.0.0.1", "REDIS_PORT": "6379",
           "BOOTSTRAP_ADMIN_EMAIL": admin_email,
           "BOOTSTRAP_ADMIN_PASSWORD": admin_password,
           "JWT_SECRET": jwt_secret}
    for argument, variable in APP_OPTIONS.items():
        value = getattr(args, argument, None)
        if value is not None:
            env[variable] = value
    api_log = (run_dir / "api.log").open("w", encoding="utf-8")
    process = subprocess.Popen([str(Path(os.environ["JAVA_HOME"]) / "bin/java"), "-jar", str(jars[0])],
                               cwd=REPO, env=env, stdout=api_log, stderr=subprocess.STDOUT)
    try:
        for _ in range(90):
            if process.poll() is not None:
                raise RuntimeError(f"API exited early; inspect {run_dir / 'api.log'}")
            try:
                with urllib.request.urlopen(HOST + "/api/products", timeout=2) as response:
                    if response.status == 200:
                        break
            except (urllib.error.URLError, TimeoutError):
                pass
            time.sleep(2)
        else:
            raise RuntimeError(f"API not ready after 180 seconds; inspect {run_dir / 'api.log'}")
        versions = mysql("SELECT GROUP_CONCAT(version ORDER BY installed_rank) "
                         "FROM single_store_team.flyway_schema_history WHERE success=1")
        installed = set(versions.split(",")) if versions else set()
        if not MIGRATION_BASELINE.issubset(installed):
            raise RuntimeError(f"Expected Flyway baseline migrations {sorted(MIGRATION_BASELINE)}, found {versions}")
        requested_search_mode = getattr(args, "product_search_mode", None) or os.environ.get(
            "PRODUCT_SEARCH_MODE", "like")
        if requested_search_mode == "fulltext" and "6" not in installed:
            raise RuntimeError("PRODUCT_SEARCH_MODE=fulltext requires Flyway migration V6 in this commit")
        tables = int(mysql("SELECT COUNT(*) FROM information_schema.tables "
                           "WHERE table_schema='single_store_team' AND table_name IN "
                           "('users','products','orders','order_items','cart_items','inventory_movements')"))
        if tables != 6:
            raise RuntimeError(f"Expected six business tables, got {tables}")
        return process, api_log, admin_email, admin_password
    except Exception:
        process.terminate()
        process.wait(timeout=15)
        api_log.close()
        raise


def memory_gb():
    for line in Path("/proc/meminfo").read_text().splitlines():
        if line.startswith("MemTotal:"):
            return round(int(line.split()[1]) / 1024 / 1024, 2)
    return "unknown"


def api_post(path, body, expected=200, token=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    request = urllib.request.Request(HOST + path, data=json.dumps(body).encode("utf-8"),
                                     headers=headers, method="POST")
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            if response.status != expected:
                raise RuntimeError(f"Setup {path}: expected {expected}, got {response.status}")
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise RuntimeError(f"Setup {path} returned {error.code}: "
                           f"{error.read(300).decode('utf-8', errors='replace')}") from error


def prepare_fixtures(users, admin_token, public_product_ids, create_own_product=True):
    fixtures = []
    for _ in range(users):
        suffix = uuid.uuid4().hex[:16]
        email = f"load-{suffix}@example.com"
        password = "LoadCustomer@123"
        api_post("/api/auth/register", {
            "fullName": "Load test customer", "email": email, "password": password,
        }, expected=201)
        token = api_post("/api/auth/login", {
            "email": email, "password": password,
        })["accessToken"]
        user_id = int(mysql(f"SELECT id FROM single_store_team.users WHERE email='{email}'"))
        product_id = public_product_ids[0]
        if create_own_product:
            product = api_post("/api/products", {
                "sku": f"LOAD-{suffix}", "name": "Sản phẩm tải riêng",
                "description": "Chỉ dùng trong DB kiểm thử tải",
                "price": 1000, "stockQuantity": 100000,
            }, expected=201, token=admin_token)
            product_id = product["id"]
        fixtures.append({"email": email, "password": password, "token": token,
                         "user_id": user_id, "product_id": product_id,
                         "public_product_ids": public_product_ids})
    return fixtures


def seed_orders(fixtures, orders_per_user, product_id):
    if not fixtures:
        raise ValueError("Cannot seed orders without customer fixtures")
    fixture_rows = " UNION ALL ".join(
        f"SELECT {int(item['user_id'])} AS user_id, {int(orders_per_user)} AS order_count"
        for item in fixtures)
    user_ids = ",".join(str(int(item["user_id"])) for item in fixtures)
    sql = f"""
INSERT INTO orders (order_code, user_id, recipient_name, recipient_phone, shipping_address,
                    status, total_amount, created_at, updated_at)
WITH RECURSIVE seq (n) AS (
    SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < {int(orders_per_user)}
), fixtures (user_id, order_count) AS (
    {fixture_rows}
)
SELECT CONCAT('LOAD-', fixtures.user_id, '-', LPAD(seq.n, 4, '0')),
       fixtures.user_id, 'Load Test Customer', '0901234567', 'Kaggle test data',
       'CONFIRMED', product.price,
       DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL seq.n MINUTE),
       DATE_SUB(CURRENT_TIMESTAMP(6), INTERVAL seq.n MINUTE)
FROM fixtures JOIN seq ON seq.n <= fixtures.order_count
CROSS JOIN (SELECT price FROM products WHERE id = {int(product_id)}) product;

INSERT INTO order_items (order_id, product_id, product_name, unit_price, quantity)
SELECT orders.id, product.id, product.name, product.price, 1
FROM orders
CROSS JOIN (SELECT id, name, price FROM products WHERE id = {int(product_id)}) product
WHERE orders.order_code LIKE 'LOAD-%' AND orders.user_id IN ({user_ids});
"""
    mysql(sql)
    expected = len(fixtures) * orders_per_user
    actual = int(mysql(f"SELECT COUNT(*) FROM orders WHERE order_code LIKE 'LOAD-%' "
                       f"AND user_id IN ({user_ids})"))
    if actual != expected:
        raise RuntimeError(f"Expected {expected} seeded orders, found {actual}")


def api_get_json(path):
    with urllib.request.urlopen(HOST + path, timeout=30) as response:
        return json.load(response)


def seed_search_products(product_count):
    run([sys.executable, str(REPO / "performance/seed_products.py"), "--count", str(product_count),
         "--database", "single_store_team"])


def prepare_search_cursors(fixtures, search_term, deep_page):
    path = "/api/products/search?" + urllib.parse.urlencode(
        {"q": search_term, "page": deep_page, "size": 20})
    payload = api_get_json(path)
    items = payload.get("items", [])
    if not items:
        raise RuntimeError("The configured search term has no result at the requested deep page")
    after_id = items[-1]["id"]
    for fixture in fixtures:
        fixture.update({"search_term": search_term, "search_deep_page": deep_page,
                        "search_after_id": after_id})


def run_phases(run_dir, metadata, admin_email, admin_password, args):
    admin_token = api_post("/api/auth/login", {
        "email": admin_email, "password": admin_password,
    })["accessToken"]
    with urllib.request.urlopen(HOST + "/api/products?page=0&size=20", timeout=30) as response:
        public_product_ids = [item["id"] for item in json.load(response)["items"]]
    if not public_product_ids:
        raise RuntimeError("No products available for detail GET task")
    only_smoke = os.environ.get("LOAD_SMOKE_ONLY") == "1"
    for phase, users, seconds in PHASES:
        if only_smoke and phase != "smoke":
            break
        fixtures = prepare_fixtures(users, admin_token, public_product_ids)
        prefix = run_dir / phase
        command = [sys.executable, "-m", "locust", "-f", str(REPO / "performance/locustfile.py"),
                   "--headless", "--host", HOST, "-u", str(users), "-r", "5",
                   "-t", f"{seconds}s", "--tags", "mixed", "--csv", str(prefix), "--csv-full-history",
                   "--html", str(run_dir / f"{phase}_report.html")]
        print(f"Starting {phase}: {users} users for {seconds}s", flush=True)
        fixture_path = None
        try:
            with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", suffix=".json",
                                             prefix="single-store-load-fixtures-", delete=False) as fixture_file:
                json.dump(fixtures, fixture_file)
                fixture_path = Path(fixture_file.name)
            env = {**os.environ, "LOAD_FIXTURES_PATH": str(fixture_path),
                   "LOAD_SCENARIO": "mixed",
                   "LOAD_ORDER_WRITE_PERCENT": str(args.order_write_percent)}
            with (run_dir / f"{phase}_locust.log").open("w", encoding="utf-8") as log:
                finished = subprocess.run(command, cwd=REPO, env=env, stdout=log,
                                          stderr=subprocess.STDOUT, check=False, timeout=seconds + 120)
        finally:
            if fixture_path is not None:
                fixture_path.unlink(missing_ok=True)
        metadata["phases"][phase] = {
            "users": users, "duration_seconds": seconds, "exit_code": finished.returncode}
        (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
        build_report(run_dir)
        if finished.returncode:
            raise RuntimeError(f"Locust {phase} failed; inspect {phase}_locust.log and REPORT.md")
        if phase == "main":
            main_result = next(item for item in build_report(run_dir) if item["phase"] == "main")
            if main_result["failures"]:
                metadata["high_skipped_reason"] = "Main phase had failed requests"
                (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
                break


def application_config(args):
    defaults = {
        "PRODUCT_SEARCH_MODE": "like",
        "ORDER_SEARCH_MODE": "n_plus_one",
        "RATE_LIMIT_BACKEND": "memory",
        "RATE_LIMIT_ENABLED": "auto",
        "PRODUCT_CACHE_ENABLED": "false",
        "PRODUCT_CACHE_INVALIDATION_MODE": "full",
        "AUTH_USER_CACHE_ENABLED": "false",
    }
    return {variable: getattr(args, argument, None) or os.environ.get(variable, defaults[variable])
            for argument, variable in APP_OPTIONS.items()}


def run_scenario(run_dir, metadata, admin_email, admin_password, args):
    scenario = args.scenario
    tag_name = "mixed" if scenario == "saturation" else scenario
    admin_token = api_post("/api/auth/login", {
        "email": admin_email, "password": admin_password,
    })["accessToken"]
    if scenario == "search":
        seed_search_products(args.product_count)
    public_payload = api_get_json("/api/products?page=0&size=20")
    public_product_ids = [item["id"] for item in public_payload.get("items", [])]
    if not public_product_ids:
        raise RuntimeError("No products available for the selected workload")
    create_own_product = scenario in ("mixed", "saturation")
    user_count = args.saturation_max_users if scenario == "saturation" else args.users
    fixtures = prepare_fixtures(user_count, admin_token, public_product_ids, create_own_product)
    if scenario == "orders_heavy":
        seed_orders(fixtures, args.orders_per_user, public_product_ids[0])
    if scenario == "search":
        prepare_search_cursors(fixtures, args.search_term, args.deep_page)

    if scenario == "saturation":
        steps = args.saturation_max_users // args.saturation_step_users
        duration_seconds = steps * args.saturation_step_seconds
    else:
        duration_seconds = args.duration_seconds
    prefix = run_dir / "main"
    command = [sys.executable, "-m", "locust", "-f", str(REPO / "performance/locustfile.py"),
               "--headless", "--host", HOST, "-u", str(user_count), "-r", str(args.spawn_rate),
               "--tags", tag_name, "--csv", str(prefix), "--csv-full-history",
               "--html", str(run_dir / "main_report.html")]
    if scenario != "saturation":
        command += ["-t", f"{duration_seconds}s"]

    metadata["experiment"] = {
        "experiment_id": args.experiment_id,
        "scenario": scenario,
        "configuration": {
            **vars(args),
            "application": application_config(args),
            "duration_seconds": duration_seconds,
            "users": args.saturation_max_users if scenario == "saturation" else args.users,
        },
    }
    phase_path = run_dir / "metadata.json"
    phase_path.write_text(json.dumps(metadata, indent=2), encoding="utf-8")
    print(f"Starting {scenario}: up to {metadata['experiment']['configuration']['users']} users "
          f"for {duration_seconds}s", flush=True)
    fixture_path = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", suffix=".json",
                                         prefix="single-store-load-fixtures-", delete=False) as fixture_file:
            json.dump(fixtures, fixture_file)
            fixture_path = Path(fixture_file.name)
        env = {**os.environ, "LOAD_FIXTURES_PATH": str(fixture_path),
               "LOAD_SCENARIO": scenario,
               "LOAD_ORDER_WRITE_PERCENT": str(args.order_write_percent),
               "LOAD_SEARCH_TERM": args.search_term,
               "LOAD_SATURATION_STEP_USERS": str(args.saturation_step_users),
               "LOAD_SATURATION_STEP_SECONDS": str(args.saturation_step_seconds),
               "LOAD_SATURATION_MAX_USERS": str(args.saturation_max_users)}
        timeout = duration_seconds + 180
        sql_before = mysql_global_status()
        with (run_dir / "main_locust.log").open("w", encoding="utf-8") as log:
            finished = subprocess.run(command, cwd=REPO, env=env, stdout=log,
                                      stderr=subprocess.STDOUT, check=False, timeout=timeout)
    finally:
        if fixture_path is not None:
            fixture_path.unlink(missing_ok=True)
    metadata["phases"]["main"] = {
        "users": metadata["experiment"]["configuration"]["users"],
        "duration_seconds": duration_seconds, "exit_code": finished.returncode}
    if scenario == "login_attack":
        log_text = (run_dir / "main_locust.log").read_text(encoding="utf-8", errors="replace")
        match = re.search(r"LOGIN_ATTACK_STATUS_COUNTS=(\{[^\r\n]*\})", log_text)
        metadata["experiment"]["login_status_counts"] = json.loads(match.group(1)) if match else {}
    phase_path.write_text(json.dumps(metadata, indent=2), encoding="utf-8")
    results = build_report(run_dir)
    sql_after = mysql_global_status()
    request_count = results[0]["requests"]
    select_queries = sql_after.get("Com_select", 0) - sql_before.get("Com_select", 0)
    questions = sql_after.get("Questions", 0) - sql_before.get("Questions", 0)
    metadata["experiment"]["database_queries"] = {
        "select_queries": select_queries,
        "questions": questions,
        "select_queries_per_locust_request": round(select_queries / request_count, 4),
        "questions_per_locust_request": round(questions / request_count, 4),
    }
    phase_path.write_text(json.dumps(metadata, indent=2), encoding="utf-8")
    build_report(run_dir)
    if finished.returncode:
        raise RuntimeError("Locust experiment failed; inspect main_locust.log and REPORT.md")


def main():
    args = parse_args()
    if not WORKING.is_dir() or getattr(os, "geteuid", lambda: -1)() != 0 or platform.system() != "Linux":
        raise RuntimeError("Only run this script as root inside a Kaggle Linux CPU notebook")
    if output(["git", "status", "--porcelain"]):
        raise RuntimeError("Commit source changes before benchmarking; use a clean Git checkout")
    run_dir = WORKING / "single_store_load" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    run_dir.mkdir(parents=True, exist_ok=False)
    print(f"Evidence directory: {run_dir}", flush=True)
    process = None
    api_log = None
    try:
        prepare_system()
        database_password, mysql_version = prepare_mysql()
        process, api_log, admin_email, admin_password = start_api(run_dir, database_password, args)
        metadata = {
            "started_at_utc": datetime.now(timezone.utc).isoformat(),
            "environment": "Kaggle CPU Notebook", "git_commit": output(["git", "rev-parse", "HEAD"]),
            "cpu_count": os.cpu_count(), "memory_gb": memory_gb(),
            "java_version": output(["java", "-version"]).splitlines()[0],
            "mysql_version": mysql_version,
            "locust_version": output([sys.executable, "-m", "locust", "--version"]),
            "redis_version": output(["redis-server", "--version"]),
            "phases": {},
        }
        (run_dir / "metadata.json").write_text(json.dumps(metadata, indent=2), encoding="utf-8")
        if args.scenario:
            run_scenario(run_dir, metadata, admin_email, admin_password, args)
        else:
            run_phases(run_dir, metadata, admin_email, admin_password, args)
        print(f"Finished. Download {run_dir} (CSV, HTML, logs, REPORT.md).", flush=True)
    finally:
        if process is not None:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        if api_log is not None:
            api_log.close()


if __name__ == "__main__":
    main()
