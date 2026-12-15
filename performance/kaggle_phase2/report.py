"""Phase 2 load-test report builder for Kaggle CPU runs (Locust + Prometheus + Redis + Integrity).

Extends the original report with:
- Full Phase 2 feature-flag summary (order batching, auth-user cache, FULLTEXT, selective invalidation,
  inventory strategy, reservation, idempotency, distributed Redis backends).
- HTTP 429 (rate-limited) and 503 (circuit-breaker / unavailable) counters from Prometheus.
- Redis INFO stats delta (keyspace hits/misses, hit rate, memory, evictions) across all Redis features.
- Locust client CPU/RAM sampling with automatic client-bottleneck warning.
- Extended Phase 2 database integrity audit (inventory_reservations + idempotency_keys).
"""

from __future__ import annotations

import argparse
import csv
import json
import re
from pathlib import Path
from typing import Any

CANONICAL_PHASES = (
    "smoke",
    "baseline",
    "main",
    "high",
    "stress",
    "soak",
    "cache_off_main",
    "single_main",
    "lb_2inst_main",
)

_PROM_LINE_RE = re.compile(
    r"^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\{([^}]*)\})?\s+([-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?|NaN|\+Inf|-Inf)$"
)
_LABEL_RE = re.compile(r'([a-zA-Z_][a-zA-Z0-9_]*)="((?:\\.|[^"\\])*)"')


def parse_prometheus_text(text: str) -> list[tuple[str, dict[str, str], float]]:
    """Parse Prometheus text exposition format into (metric_name, labels, value) tuples."""
    samples: list[tuple[str, dict[str, str], float]] = []
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        match = _PROM_LINE_RE.match(line)
        if not match:
            continue
        name, label_str, val_str = match.groups()
        try:
            value = float(val_str)
        except ValueError:
            continue
        labels: dict[str, str] = {}
        if label_str:
            for k, v in _LABEL_RE.findall(label_str):
                labels[k] = v.replace('\\"', '"').replace("\\\\", "\\")
        samples.append((name, labels, value))
    return samples


def _sum_metric(samples: list[tuple[str, dict[str, str], float]], metric_name: str, /, **match_labels: str) -> float:
    total = 0.0
    for s_name, s_labels, s_val in samples:
        if s_name != metric_name:
            continue
        if all(s_labels.get(k) == v for k, v in match_labels.items()):
            total += s_val
    return total


def _cb_state(samples: list[tuple[str, dict[str, str], float]], cb_name: str) -> str:
    for s_name, s_labels, s_val in samples:
        if s_name == "resilience4j_circuitbreaker_state" and s_labels.get("name") == cb_name and s_val == 1.0:
            return s_labels.get("state", "unknown").upper()
    return "UNKNOWN"


def parse_redis_info(text: str) -> dict[str, str]:
    """Parse `redis-cli INFO` output into a key->value dict."""
    info: dict[str, str] = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or ":" not in line:
            continue
        key, val = line.split(":", 1)
        info[key.strip()] = val.strip()
    return info


def summarize_redis_delta(before_text: str, after_text: str) -> dict[str, Any]:
    """Compute Redis keyspace hit/miss, eviction, and memory summary across a phase."""
    before = parse_redis_info(before_text) if before_text else {}
    after = parse_redis_info(after_text) if after_text else {}
    if not after:
        return {}

    def int_val(src: dict[str, str], key: str) -> int:
        try:
            return int(src.get(key, "0"))
        except ValueError:
            return 0

    hits = max(0, int_val(after, "keyspace_hits") - int_val(before, "keyspace_hits"))
    misses = max(0, int_val(after, "keyspace_misses") - int_val(before, "keyspace_misses"))
    evicted = max(0, int_val(after, "evicted_keys") - int_val(before, "evicted_keys"))
    total_ops = max(0, int_val(after, "total_commands_processed") - int_val(before, "total_commands_processed"))
    lookups = hits + misses
    hit_rate = round(100.0 * hits / lookups, 2) if lookups > 0 else 0.0
    used_mem_mb = round(int_val(after, "used_memory") / (1024 * 1024), 2)
    return {
        "keyspace_hits": hits,
        "keyspace_misses": misses,
        "hit_rate_percent": hit_rate,
        "evicted_keys": evicted,
        "commands_processed": total_ops,
        "used_memory_mb": used_mem_mb,
    }


def summarize_prometheus_delta(before_text: str, after_text: str) -> dict[str, Any]:
    """Compute per-phase Prometheus deltas for cache, circuit breakers, HTTP 429/503, business & JVM."""
    before = parse_prometheus_text(before_text) if before_text else []
    after = parse_prometheus_text(after_text) if after_text else []

    def delta(metric_name: str, /, **labels: str) -> float:
        return round(max(0.0, _sum_metric(after, metric_name, **labels) - _sum_metric(before, metric_name, **labels)), 2)

    cache_summary: dict[str, dict[str, Any]] = {}
    for cache_name in ("product_list", "product_detail"):
        hits = delta("store_cache_requests_total", cache=cache_name, outcome="hit")
        misses = delta("store_cache_requests_total", cache=cache_name, outcome="miss")
        errors = delta("store_cache_requests_total", cache=cache_name, outcome="error")
        cb_open = delta("store_cache_requests_total", cache=cache_name, outcome="circuit_open")
        lookups = hits + misses
        hit_rate = round(100.0 * hits / lookups, 2) if lookups > 0 else 0.0
        cache_summary[cache_name] = {
            "hit": int(hits),
            "miss": int(misses),
            "error": int(errors),
            "circuit_open": int(cb_open),
            "hit_rate_percent": hit_rate,
        }

    evictions = {
        "success": int(delta("store_cache_evictions_total", outcome="success")),
        "error": int(delta("store_cache_evictions_total", outcome="error")),
        "circuit_open": int(delta("store_cache_evictions_total", outcome="circuit_open")),
    }

    circuit_breakers = {}
    for cb_name in ("productCache", "database"):
        circuit_breakers[cb_name] = {
            "state": _cb_state(after, cb_name),
            "not_permitted_calls": int(delta("resilience4j_circuitbreaker_not_permitted_calls_total", name=cb_name)),
            "failed_calls": int(delta("resilience4j_circuitbreaker_calls_seconds_count", name=cb_name, kind="failed")),
        }

    http_status = {
        "status_429": int(delta("http_server_requests_seconds_count", status="429")),
        "status_503": int(delta("http_server_requests_seconds_count", status="503")),
        "status_5xx": int(delta("http_server_requests_seconds_count", outcome="SERVER_ERROR")),
        "status_4xx": int(delta("http_server_requests_seconds_count", outcome="CLIENT_ERROR")),
    }

    heap_used_bytes = _sum_metric(after, "jvm_memory_used_bytes", area="heap")
    return {
        "cache": cache_summary,
        "cache_evictions": evictions,
        "circuit_breakers": circuit_breakers,
        "http_status": http_status,
        "business": {
            "orders_placed": int(delta("store_orders_placed_total")),
            "orders_revenue_vnd": round(delta("store_orders_revenue_vnd_total"), 2),
            "login_success": int(delta("store_auth_login_attempts_total", outcome="success")),
            "login_invalid": int(delta("store_auth_login_attempts_total", outcome="invalid_credentials")),
            "login_throttled": int(delta("store_auth_login_attempts_total", outcome="throttled")),
        },
        "hikari": {
            "active": round(_sum_metric(after, "hikaricp_connections_active"), 1),
            "pending": round(_sum_metric(after, "hikaricp_connections_pending"), 1),
            "max": round(_sum_metric(after, "hikaricp_connections_max"), 1),
        },
        "jvm_heap_used_mb": round(heap_used_bytes / (1024 * 1024), 2),
    }


def aggregate_cluster_prometheus(per_inst: list[dict[str, Any]]) -> dict[str, Any]:
    """Aggregate Prometheus delta dicts scraped from multiple API instances."""
    if not per_inst:
        return {}
    if len(per_inst) == 1:
        merged = dict(per_inst[0])
        merged["instances_scraped"] = 1
        return merged

    metrics = dict(per_inst[0])
    metrics["instances_scraped"] = len(per_inst)
    cache_out: dict[str, dict[str, Any]] = {}
    for bucket in ("product_list", "product_detail"):
        hit = sum(item.get("cache", {}).get(bucket, {}).get("hit", 0) for item in per_inst)
        miss = sum(item.get("cache", {}).get(bucket, {}).get("miss", 0) for item in per_inst)
        err = sum(item.get("cache", {}).get(bucket, {}).get("error", 0) for item in per_inst)
        cb_open = sum(item.get("cache", {}).get(bucket, {}).get("circuit_open", 0) for item in per_inst)
        total = hit + miss
        cache_out[bucket] = {
            "hit": hit,
            "miss": miss,
            "error": err,
            "circuit_open": cb_open,
            "hit_rate_percent": round(100.0 * hit / total, 2) if total > 0 else 0.0,
        }
    metrics["cache"] = cache_out
    metrics["cache_evictions"] = {
        key: sum(item.get("cache_evictions", {}).get(key, 0) for item in per_inst)
        for key in ("success", "error", "circuit_open")
    }
    metrics["circuit_breakers"] = {
        cb: {
            "state": (
                "OPEN"
                if any(item.get("circuit_breakers", {}).get(cb, {}).get("state") == "OPEN" for item in per_inst)
                else per_inst[0].get("circuit_breakers", {}).get(cb, {}).get("state", "UNKNOWN")
            ),
            "not_permitted_calls": sum(
                item.get("circuit_breakers", {}).get(cb, {}).get("not_permitted_calls", 0) for item in per_inst
            ),
            "failed_calls": sum(
                item.get("circuit_breakers", {}).get(cb, {}).get("failed_calls", 0) for item in per_inst
            ),
        }
        for cb in ("productCache", "database")
    }
    metrics["http_status"] = {
        key: sum(item.get("http_status", {}).get(key, 0) for item in per_inst)
        for key in ("status_429", "status_503", "status_5xx", "status_4xx")
    }
    metrics["business"] = {
        "orders_placed": sum(item.get("business", {}).get("orders_placed", 0) for item in per_inst),
        "orders_revenue_vnd": round(sum(item.get("business", {}).get("orders_revenue_vnd", 0.0) for item in per_inst), 2),
        "login_success": sum(item.get("business", {}).get("login_success", 0) for item in per_inst),
        "login_invalid": sum(item.get("business", {}).get("login_invalid", 0) for item in per_inst),
        "login_throttled": sum(item.get("business", {}).get("login_throttled", 0) for item in per_inst),
    }
    metrics["hikari"] = {
        key: round(sum(item.get("hikari", {}).get(key, 0.0) for item in per_inst), 1)
        for key in ("active", "pending", "max")
    }
    metrics["jvm_heap_used_mb"] = round(sum(item.get("jvm_heap_used_mb", 0.0) for item in per_inst), 2)
    return metrics


def _ordered_phases(phase_map: dict[str, Any]) -> list[str]:
    ordered = [p for p in CANONICAL_PHASES if p in phase_map]
    for p in phase_map:
        if p not in ordered:
            ordered.append(p)
    return ordered


def _parse_stat_row(row: dict[str, str], csv_path: Path) -> dict[str, Any]:
    def number(key: str) -> float:
        value = row.get(key)
        if value is None or value == "":
            raise ValueError(f"Missing {key} in {csv_path}")
        return float(value)

    requests = int(number("Request Count"))
    failures = int(number("Failure Count"))
    if requests < 0 or failures < 0 or failures > requests:
        raise ValueError(f"Invalid request counts in {csv_path}")
    return {
        "name": row.get("Name", ""),
        "requests": requests,
        "failures": failures,
        "failure_percent": round(100 * failures / requests, 2) if requests else 0.0,
        "rps": round(number("Requests/s"), 2),
        "p50_ms": round(number("50%"), 2),
        "p95_ms": round(number("95%"), 2),
        "p99_ms": round(number("99%"), 2),
    }


def read_phase(run_dir: Path, phase: str, config: dict[str, Any]) -> dict[str, Any] | None:
    csv_path = run_dir / f"{phase}_stats.csv"
    if not csv_path.is_file():
        return None
    with csv_path.open(encoding="utf-8-sig", newline="") as stream:
        rows = list(csv.DictReader(stream))
    aggregate = next((row for row in rows if row.get("Name", "").lower().startswith("aggregat")), None)
    if aggregate is None:
        raise ValueError(f"No aggregate row in {csv_path}")

    parsed = _parse_stat_row(aggregate, csv_path)
    if parsed["requests"] <= 0:
        raise ValueError(f"Invalid or empty request counts in {csv_path}")
    return {
        "phase": phase,
        "users": config["users"],
        "duration_seconds": config["duration_seconds"],
        "requests": parsed["requests"],
        "failures": parsed["failures"],
        "failure_percent": parsed["failure_percent"],
        "rps": parsed["rps"],
        "p50_ms": parsed["p50_ms"],
        "p95_ms": parsed["p95_ms"],
        "p99_ms": parsed["p99_ms"],
        "exit_code": config.get("exit_code", ""),
    }


def read_phase_endpoints(run_dir: Path, phase: str) -> list[dict[str, Any]]:
    csv_path = run_dir / f"{phase}_stats.csv"
    if not csv_path.is_file():
        return []
    with csv_path.open(encoding="utf-8-sig", newline="") as stream:
        rows = list(csv.DictReader(stream))
    endpoints: list[dict[str, Any]] = []
    for row in rows:
        name = (row.get("Name") or "").strip()
        if not name or name.lower().startswith("aggregat"):
            continue
        parsed = _parse_stat_row(row, csv_path)
        parsed["phase"] = phase
        endpoints.append(parsed)
    return endpoints


def build_report(run_dir: Path) -> list[dict[str, Any]]:
    run_dir = Path(run_dir)
    metadata = json.loads((run_dir / "metadata.json").read_text(encoding="utf-8"))
    phase_map = metadata.get("phases", {})
    phase_names = _ordered_phases(phase_map)
    results = [read_phase(run_dir, phase, phase_map[phase]) for phase in phase_names]
    if any(row is None for row in results):
        raise ValueError("Metadata contains a phase without its Locust CSV")
    if not results:
        raise ValueError("No Locust phase CSV files found")

    fields = list(results[0])
    with (run_dir / "summary.csv").open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=fields)
        writer.writeheader()
        writer.writerows(results)

    endpoint_rows: list[dict[str, Any]] = []
    for phase in phase_names:
        endpoint_rows.extend(read_phase_endpoints(run_dir, phase))
    if endpoint_rows:
        ep_fields = ["phase", "name", "requests", "failures", "failure_percent", "rps", "p50_ms", "p95_ms", "p99_ms"]
        with (run_dir / "endpoints_summary.csv").open("w", encoding="utf-8", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=ep_fields)
            writer.writeheader()
            writer.writerows(endpoint_rows)

    workload_label = metadata.get("workload", "phase2")
    flags = metadata.get("feature_flags", {})
    lines = [
        "# Báo cáo kiểm thử tải Single Store Team (Kaggle Phase 2 Optimized)",
        "",
        f"- Thời điểm UTC: {metadata['started_at_utc']}",
        f"- Git commit: `{metadata['git_commit']}`",
        f"- Nơi chạy: {metadata['environment']}",
        f"- CPU: {metadata['cpu_count']} luồng; RAM: {metadata['memory_gb']} GiB",
        f"- Java: {metadata['java_version']}",
        f"- MySQL: {metadata['mysql_version']}",
        f"- Locust: {metadata['locust_version']}",
    ]
    if metadata.get("redis_version"):
        lines.append(
            f"- Redis: {metadata['redis_version']} "
            f"(product cache: `{flags.get('product_cache_enabled', metadata.get('product_cache_enabled'))}`, "
            f"auth user cache: `{flags.get('auth_user_cache_enabled', 'n/a')}`)"
        )
    if metadata.get("api_instances") is not None:
        ports_str = ", ".join(str(p) for p in metadata.get("api_ports", [])) or "18080"
        lines.append(
            f"- Topology API: `{metadata['api_instances']}` instance(s) "
            f"(ports: `{ports_str}`, load balancer: `{metadata.get('load_balancer', 'none-direct')}`, "
            f"scheduler leader: `api-1`)"
        )
        if metadata.get("nginx_version") and metadata["nginx_version"] != "not-used":
            lines.append(f"- Nginx: {metadata['nginx_version']}")
    if metadata.get("round_robin_probe"):
        rr = metadata["round_robin_probe"]
        lines.append(
            f"- Kiểm tra Round-Robin Nginx: `{rr.get('distinct_upstreams', 0)}` upstream nhận traffic "
            f"({rr.get('upstream_counts', {})}), giữ nguyên `X-Request-Id`: "
            f"`{rr.get('preserved_request_ids', 0)}/{rr.get('requests', 0)}`"
        )
    if metadata.get("load_profile"):
        lines.append(
            f"- Profile tải: `{metadata['load_profile']}` | Workload: `{workload_label}` | "
            f"HTTP client: `{metadata.get('http_client', 'fast')}` | "
            f"Locust processes: `{metadata.get('locust_processes_setting', 'auto')}`"
        )
    if metadata.get("tuning"):
        tuning = metadata["tuning"]
        lines.append(
            f"- Tuning: JVM `{tuning.get('jvm_opts', 'default')}`, "
            f"HikariCP max `{tuning.get('hikari_max_pool', 'default')}`, "
            f"Tomcat threads `{tuning.get('tomcat_max_threads', 'default')}`, "
            f"MySQL buffer pool `{tuning.get('mysql_buffer_pool', 'default')}` "
            f"(flush={tuning.get('mysql_flush_trx_commit', 'default')}, binlog_off={tuning.get('mysql_disable_binlog', 'default')})"
        )

    # Phase 2 feature flags table
    if flags:
        lines += [
            "",
            "## Cấu hình tối ưu Phase 2 đang bật",
            "",
            "| Tham số | Giá trị |",
            "|---|---|",
            f"| `PRODUCT_CACHE_ENABLED` / `INVALIDATION_MODE` | `{flags.get('product_cache_enabled')}` / `{flags.get('product_cache_invalidation_mode')}` |",
            f"| `AUTH_USER_CACHE_ENABLED` / `TTL` | `{flags.get('auth_user_cache_enabled')}` / `{flags.get('auth_user_cache_ttl')}` |",
            f"| `ORDER_SEARCH_MODE` | `{flags.get('order_search_mode')}` |",
            f"| `PRODUCT_SEARCH_MODE` / `COUNT_CACHE_TTL` | `{flags.get('product_search_mode')}` / `{flags.get('product_search_count_cache_ttl')}` |",
            f"| `INVENTORY_STRATEGY` | `{flags.get('inventory_strategy')}` |",
            f"| `RESERVATION_ENABLED` / `IDEMPOTENCY_ENABLED` | `{flags.get('reservation_enabled')}` / `{flags.get('idempotency_enabled')}` |",
            f"| `RATE_LIMIT_BACKEND` / `ENABLED` / `TRUST_XFF` | `{flags.get('rate_limit_backend')}` / `{flags.get('rate_limit_enabled')}` / `{flags.get('rate_limit_trust_forwarded_for')}` |",
            f"| `LOGIN_ATTEMPT_BACKEND` / `TOKEN_BLACKLIST_BACKEND` | `{flags.get('login_attempt_backend')}` / `{flags.get('token_blacklist_backend')}` |",
        ]

    # Dataset scale section
    dataset = metadata.get("dataset")
    if dataset and dataset.get("inserted_rows"):
        rows_info = dataset["inserted_rows"]
        lines += [
            "",
            "## Quy mô dữ liệu lớn (Pre-seeded Dataset)",
            "",
            f"- Preset: `{dataset.get('preset', 'custom')}` (thời gian seed: `{dataset.get('seed_duration_seconds', 'n/a')}s`, "
            f"FULLTEXT index applied: `{dataset.get('fulltext_index_ready', False)}`)",
            "",
            "| Bảng / Thành phần | Số bản ghi ban đầu |",
            "|---|---:|",
            f"| `users` (lịch sử + tài khoản ảo) | {rows_info.get('users', 0):,} |",
            f"| `products` (`ACTIVE` / `INACTIVE`) | {rows_info.get('products', 0):,} ({rows_info.get('active_products', 0):,} / {rows_info.get('inactive_products', 0):,}) |",
            f"| `orders` (đơn hàng lịch sử) | {rows_info.get('orders', 0):,} |",
            f"| `order_items` | {rows_info.get('order_items', 0):,} |",
            f"| `inventory_movements` | {rows_info.get('inventory_movements', 0):,} |",
            f"| **Tổng bản ghi seed** | **{rows_info.get('total', 0):,}** |",
        ]

    lines += [
        "",
        "## Kết quả tổng hợp theo pha",
        "",
        "| Pha | Users | Giây | Requests | Lỗi | Lỗi % | RPS | p50 ms | p95 ms | p99 ms |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for row in results:
        lines.append(
            "| {phase} | {users} | {duration_seconds} | {requests} | {failures} | "
            "{failure_percent} | {rps} | {p50_ms} | {p95_ms} | {p99_ms} |".format(**row)
        )
    if metadata.get("high_skipped_reason"):
        lines += ["", f"Pha tải cao đã bỏ qua: {metadata['high_skipped_reason']}."]
    if metadata.get("stress_skipped_reason"):
        lines += ["", f"Pha stress đã bỏ qua: {metadata['stress_skipped_reason']}."]

    if endpoint_rows:
        focus_phase = next(
            (p for p in ("stress", "high", "main", "soak", "baseline", "smoke") if p in phase_map),
            phase_names[-1],
        )
        focus_endpoints = [r for r in endpoint_rows if r["phase"] == focus_phase]
        if focus_endpoints:
            lines += [
                "",
                f"## Chi tiết theo endpoint (pha `{focus_phase}`)",
                "",
                "| Endpoint | Requests | Lỗi | Lỗi % | RPS | p50 ms | p95 ms | p99 ms |",
                "|---|---:|---:|---:|---:|---:|---:|---:|",
            ]
            for ep in focus_endpoints:
                lines.append(
                    "| {name} | {requests} | {failures} | {failure_percent} | {rps} | {p50_ms} | {p95_ms} | {p99_ms} |".format(**ep)
                )

    by_phase = {r["phase"]: r for r in results}
    if "cache_off_main" in by_phase and "main" in by_phase:
        off_r = by_phase["cache_off_main"]
        on_r = by_phase["main"]
        rps_gain = round(on_r["rps"] / off_r["rps"], 2) if off_r["rps"] > 0 else 0.0
        p95_diff = round(100.0 * (off_r["p95_ms"] - on_r["p95_ms"]) / off_r["p95_ms"], 1) if off_r["p95_ms"] > 0 else 0.0
        lines += [
            "",
            "## Đối chiếu A/B Redis Cache trên dữ liệu lớn",
            "",
            "| Chỉ số | Tắt Cache (`cache_off_main`) | Bật Redis Cache (`main`) | Thay đổi |",
            "|---|---:|---:|---|",
            f"| Thông lượng (RPS) | {off_r['rps']} | {on_r['rps']} | {rps_gain}x |",
            f"| Độ trễ p50 (ms) | {off_r['p50_ms']} | {on_r['p50_ms']} | — |",
            f"| Độ trễ p95 (ms) | {off_r['p95_ms']} | {on_r['p95_ms']} | Giảm {p95_diff}% |",
            f"| Độ trễ p99 (ms) | {off_r['p99_ms']} | {on_r['p99_ms']} | — |",
            f"| Tỉ lệ lỗi (%) | {off_r['failure_percent']}% | {on_r['failure_percent']}% | — |",
        ]

    single_r = by_phase.get("single_main") or (by_phase.get("main") if metadata.get("api_instances", 1) == 1 else None)
    multi_r = by_phase.get("lb_2inst_main") or (by_phase.get("main") if metadata.get("api_instances", 1) >= 2 else None)
    if single_r and multi_r and single_r["phase"] != multi_r["phase"]:
        rps_ratio = round(multi_r["rps"] / single_r["rps"], 2) if single_r["rps"] > 0 else 0.0
        p95_delta = round(multi_r["p95_ms"] - single_r["p95_ms"], 1)
        p95_sign = "+" if p95_delta >= 0 else ""
        lines += [
            "",
            "## Đối chiếu E9: 1 Instance API vs 2 Instances sau Nginx Load Balancer",
            "",
            f"| Chỉ số | 1 Instance (`{single_r['phase']}`) | 2 Instances + Nginx (`{multi_r['phase']}`) | So sánh |",
            "|---|---:|---:|---|",
            f"| Thông lượng (RPS) | {single_r['rps']} | {multi_r['rps']} | {rps_ratio}x |",
            f"| Độ trễ p50 (ms) | {single_r['p50_ms']} | {multi_r['p50_ms']} | — |",
            f"| Độ trễ p95 (ms) | {single_r['p95_ms']} | {multi_r['p95_ms']} | {p95_sign}{p95_delta} ms |",
            f"| Độ trễ p99 (ms) | {single_r['p99_ms']} | {multi_r['p99_ms']} | — |",
            f"| Tỉ lệ lỗi (%) | {single_r['failure_percent']}% | {multi_r['failure_percent']}% | — |",
        ]

    rl_verify = metadata.get("rate_limit_verification")
    if rl_verify:
        mem = rl_verify.get("memory", {})
        red = rl_verify.get("redis", {})
        verdict = "PASS" if rl_verify.get("passed") else "FAIL"
        lines += [
            "",
            f"## Kiểm chứng Stateless Rate Limit trên {rl_verify.get('instances', 2)} Instances sau Nginx ({verdict})",
            "",
            f"- Ngưỡng cấu hình (`LOGIN_MAX_FAILURES`): `{rl_verify.get('configured_limit', 5)}` lần đăng nhập sai.",
            "",
            "| Backend (`RATE_LIMIT_BACKEND`) | Số lần sai lọt qua (`401`) | Lần đầu bị chặn | Mã chặn | Phân bổ upstream |",
            "|---|---:|---:|---|---|",
            f"| `memory` (state trong RAM từng JVM) | {mem.get('allowed_failed_attempts', 0)} | #{mem.get('first_block_attempt', '—')} | `{mem.get('first_block_status', '—')}` | `{mem.get('upstream_counts', {})}` |",
            f"| `redis` (state dùng chung Redis) | {red.get('allowed_failed_attempts', 0)} | #{red.get('first_block_attempt', '—')} | `{red.get('first_block_status', '—')}` | `{red.get('upstream_counts', {})}` |",
            "",
            f"- Tỉ lệ lọt qua `memory / redis`: **{rl_verify.get('memory_to_redis_ratio', 0)}x**.",
        ]

    # Prometheus + HTTP 429/503 + Redis global telemetry
    phases_with_metrics = [
        (p, phase_map[p].get("metrics") or {}, phase_map[p].get("redis_stats") or {})
        for p in phase_names
        if isinstance(phase_map[p], dict) and (phase_map[p].get("metrics") or phase_map[p].get("redis_stats"))
    ]
    if phases_with_metrics:
        lines += [
            "",
            "## Giám sát Prometheus, Redis & Circuit Breaker theo pha",
            "",
            "| Pha | List Hit% | Detail Hit% | Redis Global Hit% | Evict | HTTP 429 / 503 | CB `productCache` | CB `database` | Orders | Hikari (act/pend/max) | Heap MB |",
            "|---|---:|---:|---:|---:|---:|---|---|---:|---|---:|",
        ]
        for p, m, rstat in phases_with_metrics:
            pl = m.get("cache", {}).get("product_list", {})
            pd = m.get("cache", {}).get("product_detail", {})
            ev = m.get("cache_evictions", {})
            hs = m.get("http_status", {})
            cb_pc = m.get("circuit_breakers", {}).get("productCache", {})
            cb_db = m.get("circuit_breakers", {}).get("database", {})
            biz = m.get("business", {})
            hk = m.get("hikari", {})
            redis_hit_str = (
                f"{rstat.get('hit_rate_percent', 0)}% ({rstat.get('used_memory_mb', 0)}MB)"
                if rstat
                else "—"
            )
            lines.append(
                f"| {p} | {pl.get('hit_rate_percent', 0)}% ({pl.get('hit', 0)}/{pl.get('hit', 0) + pl.get('miss', 0)}) "
                f"| {pd.get('hit_rate_percent', 0)}% ({pd.get('hit', 0)}/{pd.get('hit', 0) + pd.get('miss', 0)}) "
                f"| {redis_hit_str} "
                f"| {ev.get('success', 0)} "
                f"| {hs.get('status_429', 0)} / {hs.get('status_503', 0)} "
                f"| {cb_pc.get('state', 'N/A')} (blk:{cb_pc.get('not_permitted_calls', 0)}) "
                f"| {cb_db.get('state', 'N/A')} (blk:{cb_db.get('not_permitted_calls', 0)}) "
                f"| {biz.get('orders_placed', 0)} "
                f"| {hk.get('active', 0)}/{hk.get('pending', 0)}/{hk.get('max', 0)} "
                f"| {m.get('jvm_heap_used_mb', 0)} |"
            )

    # Resource utilization including Locust client
    phases_with_res = [
        (p, phase_map[p]["resources"])
        for p in phase_names
        if isinstance(phase_map[p], dict) and phase_map[p].get("resources")
    ]
    if phases_with_res:
        proc_keys: list[str] = []
        for _, res in phases_with_res:
            for key in res:
                if key not in proc_keys:
                    proc_keys.append(key)
        preferred = [k for k in ("api", "api_1", "api_2", "api_3", "nginx", "mysql", "redis", "locust") if k in proc_keys]
        ordered_keys = preferred + [k for k in proc_keys if k not in preferred]
        labels = {
            "api": "Java API",
            "api_1": "Java API #1",
            "api_2": "Java API #2",
            "api_3": "Java API #3",
            "nginx": "Nginx LB",
            "mysql": "MySQL",
            "redis": "Redis",
            "locust": "Locust Client",
        }
        header_cols = " | ".join(labels.get(k, k) for k in ordered_keys)
        sep_cols = "|".join(["---"] * (len(ordered_keys) + 1))
        lines += [
            "",
            "## Tài nguyên tiến trình (Peak RSS MB / CPU %)",
            "",
            f"| Pha | {header_cols} |",
            f"|{sep_cols}|",
        ]
        client_warnings: list[str] = []
        for p, res in phases_with_res:
            def fmt_proc(key: str) -> str:
                info = res.get(key)
                if not info:
                    return "—"
                return f"{info.get('peak_rss_mb', 0)} MB / {info.get('avg_cpu_percent', 0)}%"
            lines.append(f"| {p} | " + " | ".join(fmt_proc(k) for k in ordered_keys) + " |")
            locust_info = res.get("locust")
            locust_procs = phase_map.get(p, {}).get("locust_processes", 1)
            if locust_info and locust_info.get("avg_cpu_percent", 0) >= 85.0 * max(1, locust_procs):
                client_warnings.append(
                    f"Pha `{p}`: Locust client dùng `{locust_info['avg_cpu_percent']}%` CPU "
                    f"(với {locust_procs} process) — có thể bị nghẽn phía client, cân nhắc tăng `LOAD_LOCUST_PROCESSES`."
                )
        if client_warnings:
            lines.append("")
            for warn in client_warnings:
                lines.append(f"- **Cảnh báo client bottleneck:** {warn}")

    # Extended Phase 2 DB integrity audit
    integrity = metadata.get("integrity_audit")
    if integrity:
        status_label = "PASS" if integrity.get("passed") else "FAIL"
        lines += [
            "",
            f"## Kiểm toán toàn vẹn dữ liệu sau tải ({status_label})",
            "",
            f"- Sản phẩm âm tồn kho (`stock_quantity < 0`): `{integrity.get('negative_stock_products', 'n/a')}`",
            f"- Bản ghi `inventory_movements` lệch công thức kho: `{integrity.get('invalid_movement_equations', 'n/a')}`",
            f"- Sản phẩm lệch giữa `products.stock_quantity` và tổng sổ cái kho: `{integrity.get('stock_ledger_mismatches', 'n/a')}`",
            f"- Đơn hàng thiếu `order_items`: `{integrity.get('orders_without_items', 'n/a')}`",
            f"- Giữ chỗ `inventory_reservations` còn `ACTIVE` nhưng đơn không phải `PENDING_PAYMENT`: `{integrity.get('orphaned_active_reservations', 'n/a')}`",
            f"- Khóa `idempotency_keys` bị kẹt ở trạng thái `PROCESSING`: `{integrity.get('stuck_processing_idempotency_keys', 'n/a')}`",
        ]
        if integrity.get("final_table_counts"):
            counts = integrity["final_table_counts"]
            summary_parts = [f"`{k}`={v:,}" for k, v in counts.items()]
            lines.append("- Tổng bản ghi sau bài đo: " + ", ".join(summary_parts) + ".")

    lines += [
        "",
        "## Đối chiếu tự động",
        "",
        f"- Tổng request trong các pha có CSV: {sum(row['requests'] for row in results)}; "
        f"tổng request thất bại: {sum(row['failures'] for row in results)}.",
        f"- RPS từ pha đầu đến pha cuối có số liệu: {results[0]['rps']} → {results[-1]['rps']}; "
        f"p95 trong khoảng {min(row['p95_ms'] for row in results)}–{max(row['p95_ms'] for row in results)} ms.",
        "- Các pha chạy tuần tự trên cùng database; API/MySQL/Redis/Locust chia sẻ CPU/RAM Kaggle và gọi qua localhost.",
        "",
    ]
    api_logs = [p for p in sorted(run_dir.glob("api*.log")) if p.is_file()]
    for log_file in api_logs:
        suspicious = [
            line for line in log_file.read_text(encoding="utf-8", errors="replace").splitlines()
            if re.search(r"\bERROR\b|\b[A-Za-z]*Exception\b", line)
        ]
        lines.append(f"- Quét `{log_file.name}`: {len(suspicious)} dòng có mẫu ERROR/Exception.")
    lines.append("")
    (run_dir / "REPORT.md").write_text("\n".join(lines), encoding="utf-8")
    return results


def compare_scaling_runs(
    single_run_dir: Path,
    multi_run_dir: Path,
    output_path: Path | None = None,
) -> str:
    """Compare two separate load-test run directories (1 instance vs multi-instance behind Nginx)."""
    single_dir = Path(single_run_dir)
    multi_dir = Path(multi_run_dir)
    single_meta = json.loads((single_dir / "metadata.json").read_text(encoding="utf-8"))
    multi_meta = json.loads((multi_dir / "metadata.json").read_text(encoding="utf-8"))
    single_rows = {r["phase"]: r for r in build_report(single_dir)}
    multi_rows = {r["phase"]: r for r in build_report(multi_dir)}

    common_phases = [p for p in CANONICAL_PHASES if p in single_rows and p in multi_rows]
    if not common_phases:
        common_phases = [p for p in single_rows if p in multi_rows]
    if not common_phases:
        raise ValueError("No overlapping phases found between the two run directories")

    lines = [
        "# Báo cáo so sánh E9: 1 Instance vs Multi-Instance sau Nginx Load Balancer (Phase 2)",
        "",
        f"- **1 Instance:** `{single_dir.name}` (commit `{single_meta.get('git_commit', 'n/a')}`)",
        f"- **Multi-Instance + Nginx:** `{multi_dir.name}` (commit `{multi_meta.get('git_commit', 'n/a')}`, instances `{multi_meta.get('api_instances', 2)}`)",
        "",
        "| Pha | Users | 1-Inst RPS | Multi-Inst RPS | Tỉ lệ RPS | 1-Inst p95 (ms) | Multi-Inst p95 (ms) | 1-Inst Lỗi % | Multi-Inst Lỗi % |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for phase in common_phases:
        s = single_rows[phase]
        m = multi_rows[phase]
        ratio = round(m["rps"] / s["rps"], 2) if s["rps"] > 0 else 0.0
        lines.append(
            f"| {phase} | {s['users']} | {s['rps']} | {m['rps']} | {ratio}x | "
            f"{s['p95_ms']} | {m['p95_ms']} | {s['failure_percent']}% | {m['failure_percent']}% |"
        )
    markdown = "\n".join(lines) + "\n"
    if output_path is not None:
        output_path = Path(output_path)
        output_path.parent.mkdir(parents=True, exist_ok=True)
        output_path.write_text(markdown, encoding="utf-8")
    return markdown


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_dir", type=Path, nargs="?")
    parser.add_argument("--compare-runs", nargs=2, type=Path, metavar=("SINGLE_DIR", "MULTI_DIR"))
    parser.add_argument("--output", type=Path, default=None)
    args = parser.parse_args()
    if args.compare_runs:
        print(compare_scaling_runs(args.compare_runs[0], args.compare_runs[1], args.output))
    elif args.run_dir:
        for result in build_report(args.run_dir):
            print(result)
    else:
        parser.error("Provide run_dir or --compare-runs SINGLE_DIR MULTI_DIR")
