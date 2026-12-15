"""Validated configuration, tuning, and Nginx/MySQL renderers for Kaggle Phase 2 load tests.

Centralizes all Phase 2 backend feature flags (matching application.yml and compose.scale.yaml)
so Kaggle runs never accidentally fall back to Phase 1 defaults or hit self-inflicted 429 limits.
"""

from __future__ import annotations

import os
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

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

VALID_ORDER_SEARCH_MODES = ("batch", "n_plus_one")
VALID_PRODUCT_SEARCH_MODES = ("fulltext", "like")
VALID_CACHE_INVALIDATION_MODES = ("selective", "full")
VALID_INVENTORY_STRATEGIES = ("pessimistic", "optimistic", "atomic")
VALID_BACKENDS = ("memory", "redis")
VALID_HTTP_CLIENTS = ("fast", "standard")
VALID_WORKLOADS = ("phase2", "phase1")


def env_bool(name: str, default: bool, env: dict[str, str] | None = None) -> bool:
    source = os.environ if env is None else env
    raw = source.get(name)
    if raw is None or raw.strip() == "":
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


def env_str(name: str, default: str, env: dict[str, str] | None = None) -> str:
    source = os.environ if env is None else env
    raw = source.get(name)
    if raw is None or raw.strip() == "":
        return default
    return raw.strip()


def env_int(name: str, default: int, env: dict[str, str] | None = None) -> int:
    source = os.environ if env is None else env
    raw = source.get(name)
    if raw is None or raw.strip() == "":
        return default
    return int(raw.strip())


def resolve_profile(profile_name: str) -> tuple[tuple[str, int, int, int], ...]:
    key = (profile_name or "phase2").strip().lower()
    if key not in LOAD_PROFILES:
        raise ValueError(f"Unknown LOAD_PROFILE '{profile_name}'; expected one of {sorted(LOAD_PROFILES)}")
    return LOAD_PROFILES[key]


def resolve_instance_ports(instances: int, *, base_port: int = 8081, single_port: int = 18080) -> list[int]:
    """Return upstream API ports: [18080] for 1 instance, [8081, 8082, ...] for multi-instance behind Nginx."""
    if instances < 1:
        raise ValueError(f"instances must be >= 1, got {instances}")
    if instances == 1:
        return [single_port]
    return [base_port + offset for offset in range(instances)]


def resolve_locust_processes(setting: str, *, users: int, cpu_count: int | None = None) -> int:
    """Choose Locust worker process count; avoids client-side Python GIL bottleneck at >=100 users."""
    raw = (setting or "auto").strip().lower()
    cores = max(1, cpu_count or os.cpu_count() or 4)
    if raw == "auto":
        if users >= 100 and cores >= 2:
            return min(2, cores)
        return 1
    count = int(raw)
    if count < 1:
        raise ValueError(f"LOAD_LOCUST_PROCESSES must be >= 1 or 'auto', got '{setting}'")
    return count


@dataclass(frozen=True)
class Phase2FeatureFlags:
    """All Phase 2 backend feature toggles with optimized Phase 2 defaults."""

    product_cache_enabled: bool = True
    product_cache_invalidation_mode: str = "selective"
    auth_user_cache_enabled: bool = True
    auth_user_cache_ttl: str = "PT30S"
    order_search_mode: str = "batch"
    product_search_mode: str = "fulltext"
    product_search_count_cache_ttl: str = "PT30S"
    product_search_ft_min_token_size: int = 3
    inventory_strategy: str = "pessimistic"
    reservation_enabled: bool = False
    reservation_ttl: str = "PT15M"
    idempotency_enabled: bool = True
    rate_limit_backend: str = "memory"
    rate_limit_enabled: bool = False
    rate_limit_trust_forwarded_for: bool = False
    login_attempt_backend: str = "memory"
    token_blacklist_backend: str = "memory"
    product_cache_cb_enabled: bool = True
    db_cb_enabled: bool = True

    def validate(self) -> None:
        if self.order_search_mode not in VALID_ORDER_SEARCH_MODES:
            raise ValueError(f"ORDER_SEARCH_MODE must be one of {VALID_ORDER_SEARCH_MODES}, got '{self.order_search_mode}'")
        if self.product_search_mode not in VALID_PRODUCT_SEARCH_MODES:
            raise ValueError(f"PRODUCT_SEARCH_MODE must be one of {VALID_PRODUCT_SEARCH_MODES}, got '{self.product_search_mode}'")
        if self.product_cache_invalidation_mode not in VALID_CACHE_INVALIDATION_MODES:
            raise ValueError(
                f"PRODUCT_CACHE_INVALIDATION_MODE must be one of {VALID_CACHE_INVALIDATION_MODES}, "
                f"got '{self.product_cache_invalidation_mode}'"
            )
        if self.inventory_strategy not in VALID_INVENTORY_STRATEGIES:
            raise ValueError(f"INVENTORY_STRATEGY must be one of {VALID_INVENTORY_STRATEGIES}, got '{self.inventory_strategy}'")
        for field_name, val in (
            ("RATE_LIMIT_BACKEND", self.rate_limit_backend),
            ("LOGIN_ATTEMPT_BACKEND", self.login_attempt_backend),
            ("TOKEN_BLACKLIST_BACKEND", self.token_blacklist_backend),
        ):
            if val not in VALID_BACKENDS:
                raise ValueError(f"{field_name} must be one of {VALID_BACKENDS}, got '{val}'")

    @classmethod
    def from_env(cls, *, instances: int = 1, env: dict[str, str] | None = None) -> "Phase2FeatureFlags":
        multi = instances > 1
        default_distributed_backend = "redis" if multi else "memory"
        flags = cls(
            product_cache_enabled=env_bool("PRODUCT_CACHE_ENABLED", True, env),
            product_cache_invalidation_mode=env_str("PRODUCT_CACHE_INVALIDATION_MODE", "selective", env).lower(),
            auth_user_cache_enabled=env_bool("AUTH_USER_CACHE_ENABLED", True, env),
            auth_user_cache_ttl=env_str("AUTH_USER_CACHE_TTL", "PT30S", env),
            order_search_mode=env_str("ORDER_SEARCH_MODE", "batch", env).lower(),
            product_search_mode=env_str("PRODUCT_SEARCH_MODE", "fulltext", env).lower(),
            product_search_count_cache_ttl=env_str("PRODUCT_SEARCH_COUNT_CACHE_TTL", "PT30S", env),
            product_search_ft_min_token_size=env_int("PRODUCT_SEARCH_FT_MIN_TOKEN_SIZE", 3, env),
            inventory_strategy=env_str("INVENTORY_STRATEGY", "pessimistic", env).lower(),
            reservation_enabled=env_bool("RESERVATION_ENABLED", False, env),
            reservation_ttl=env_str("RESERVATION_TTL", "PT15M", env),
            idempotency_enabled=env_bool("IDEMPOTENCY_ENABLED", True, env),
            rate_limit_backend=env_str("RATE_LIMIT_BACKEND", default_distributed_backend, env).lower(),
            # Keep rate-limit disabled during throughput benchmarks to prevent 127.0.0.1 429 false failures;
            # --verify-rate-limit explicitly turns it ON with trust-forwarded-for=true.
            rate_limit_enabled=env_bool("RATE_LIMIT_ENABLED", False, env),
            rate_limit_trust_forwarded_for=env_bool("RATE_LIMIT_TRUST_FORWARDED_FOR", multi, env),
            login_attempt_backend=env_str("LOGIN_ATTEMPT_BACKEND", default_distributed_backend, env).lower(),
            token_blacklist_backend=env_str("TOKEN_BLACKLIST_BACKEND", default_distributed_backend, env).lower(),
            product_cache_cb_enabled=env_bool("PRODUCT_CACHE_CB_ENABLED", True, env),
            db_cb_enabled=env_bool("DB_CB_ENABLED", True, env),
        )
        flags.validate()
        return flags

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


@dataclass(frozen=True)
class RuntimeTuning:
    jvm_opts: str
    hikari_max_pool: int = 40
    hikari_min_idle: int = 10
    tomcat_max_threads: int = 200
    mysql_buffer_pool: str = "2G"
    mysql_max_connections: int = 300
    mysql_flush_trx_commit: int = 2
    mysql_disable_binlog: bool = True
    mysql_ft_min_token_size: int = 3
    redis_maxmemory: str = "512mb"

    @classmethod
    def from_env(cls, *, instances: int = 1, env: dict[str, str] | None = None) -> "RuntimeTuning":
        default_jvm = "-Xms512m -Xmx2g -XX:+UseG1GC" if instances > 1 else "-Xms1g -Xmx4g -XX:+UseG1GC"
        return cls(
            jvm_opts=env_str("LOAD_JVM_OPTS", default_jvm, env),
            hikari_max_pool=env_int("LOAD_HIKARI_MAX_POOL", 40, env),
            hikari_min_idle=env_int("LOAD_HIKARI_MIN_IDLE", 10, env),
            tomcat_max_threads=env_int("LOAD_TOMCAT_THREADS", 200, env),
            mysql_buffer_pool=env_str("LOAD_MYSQL_BUFFER_POOL", "2G", env),
            mysql_max_connections=env_int("LOAD_MYSQL_MAX_CONNECTIONS", 300, env),
            mysql_flush_trx_commit=env_int("LOAD_MYSQL_FLUSH_TRX_COMMIT", 2, env),
            mysql_disable_binlog=env_bool("LOAD_MYSQL_DISABLE_BINLOG", True, env),
            mysql_ft_min_token_size=env_int("PRODUCT_SEARCH_FT_MIN_TOKEN_SIZE", 3, env),
            redis_maxmemory=env_str("LOAD_REDIS_MAXMEMORY", "512mb", env),
        )

    def for_instance(self, instances: int) -> "RuntimeTuning":
        """Split Hikari pool across instances so total DB connections remain bounded."""
        if instances <= 1:
            return self
        return RuntimeTuning(
            jvm_opts=self.jvm_opts,
            hikari_max_pool=max(10, self.hikari_max_pool // instances),
            hikari_min_idle=max(4, self.hikari_min_idle // instances),
            tomcat_max_threads=self.tomcat_max_threads,
            mysql_buffer_pool=self.mysql_buffer_pool,
            mysql_max_connections=self.mysql_max_connections,
            mysql_flush_trx_commit=self.mysql_flush_trx_commit,
            mysql_disable_binlog=self.mysql_disable_binlog,
            mysql_ft_min_token_size=self.mysql_ft_min_token_size,
            redis_maxmemory=self.redis_maxmemory,
        )

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def build_api_env(
    *,
    base_env: dict[str, str],
    port: int,
    database_password: str,
    admin_email: str,
    admin_password: str,
    jwt_secret: str,
    flags: Phase2FeatureFlags,
    tuning: RuntimeTuning,
    is_leader: bool = True,
    flyway_enabled: bool = True,
    overrides: dict[str, str] | None = None,
) -> dict[str, str]:
    """Construct complete Spring Boot environment variables matching compose.scale.yaml + application.yml."""
    flags.validate()
    env = {
        **base_env,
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
        "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE": str(tuning.hikari_max_pool),
        "SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE": str(tuning.hikari_min_idle),
        "SERVER_TOMCAT_THREADS_MAX": str(tuning.tomcat_max_threads),
        "BOOTSTRAP_ADMIN_EMAIL": admin_email,
        "BOOTSTRAP_ADMIN_PASSWORD": admin_password,
        "JWT_SECRET": jwt_secret,
        "REDIS_HOST": "127.0.0.1",
        "REDIS_PORT": "6379",
        # Phase 2 optimizations (Group 1)
        "PRODUCT_CACHE_ENABLED": "true" if flags.product_cache_enabled else "false",
        "PRODUCT_CACHE_INVALIDATION_MODE": flags.product_cache_invalidation_mode,
        "AUTH_USER_CACHE_ENABLED": "true" if flags.auth_user_cache_enabled else "false",
        "AUTH_USER_CACHE_TTL": flags.auth_user_cache_ttl,
        "ORDER_SEARCH_MODE": flags.order_search_mode,
        "PRODUCT_SEARCH_MODE": flags.product_search_mode,
        "PRODUCT_SEARCH_COUNT_CACHE_TTL": flags.product_search_count_cache_ttl,
        "PRODUCT_SEARCH_FT_MIN_TOKEN_SIZE": str(flags.product_search_ft_min_token_size),
        "INVENTORY_STRATEGY": flags.inventory_strategy,
        "RESERVATION_ENABLED": "true" if flags.reservation_enabled else "false",
        "RESERVATION_TTL": flags.reservation_ttl,
        "IDEMPOTENCY_ENABLED": "true" if flags.idempotency_enabled else "false",
        # Multi-instance & distributed security parity with compose.scale.yaml (Group 2)
        "APP_SCHEDULING_ENABLED": "true" if is_leader else "false",
        "RATE_LIMIT_BACKEND": flags.rate_limit_backend,
        "RATE_LIMIT_ENABLED": "true" if flags.rate_limit_enabled else "false",
        "RATE_LIMIT_TRUST_FORWARDED_FOR": "true" if flags.rate_limit_trust_forwarded_for else "false",
        "LOGIN_ATTEMPT_BACKEND": flags.login_attempt_backend,
        "TOKEN_BLACKLIST_BACKEND": flags.token_blacklist_backend,
        # Resilience & Observability
        "PRODUCT_CACHE_CB_ENABLED": "true" if flags.product_cache_cb_enabled else "false",
        "DB_CB_ENABLED": "true" if flags.db_cb_enabled else "false",
        "PROMETHEUS_PUBLIC_ENABLED": "true",
        "PROMETHEUS_SCRAPE_TOKEN": "",
        "MONITORING_ENVIRONMENT": "kaggle-cpu-phase2",
    }
    if overrides:
        env.update(overrides)
    return env


def render_mysql_config(tuning: RuntimeTuning) -> str:
    """Render MySQL 8 tuning config optimized for Kaggle CPU overlayfs disk & FULLTEXT search."""
    lines = [
        "[mysqld]",
        f"innodb_buffer_pool_size = {tuning.mysql_buffer_pool}",
        "innodb_log_buffer_size = 64M",
        f"innodb_flush_log_at_trx_commit = {tuning.mysql_flush_trx_commit}",
        f"innodb_ft_min_token_size = {tuning.mysql_ft_min_token_size}",
        f"max_connections = {tuning.mysql_max_connections}",
        "tmp_table_size = 128M",
        "max_heap_table_size = 128M",
        "performance_schema = OFF",
    ]
    if tuning.mysql_disable_binlog:
        lines.append("skip-log-bin")
    return "\n".join(lines) + "\n"


def render_nginx_config(
    ports: list[int],
    *,
    listen_port: int = 18080,
    pid_file: Path = Path("/tmp/nginx-single-store.pid"),
    error_log: Path = Path("/tmp/nginx-single-store-error.log"),
) -> str:
    """Render Nginx round-robin LB config preserving X-Forwarded-For & X-Request-Id and blocking external /actuator."""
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
        "    worker_connections 4096;\n"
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
        "        location = /nginx-health {\n"
        "            return 200 'ok\\n';\n"
        "            add_header Content-Type text/plain;\n"
        "        }\n\n"
        "        location /actuator {\n"
        "            return 403;\n"
        "        }\n\n"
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
