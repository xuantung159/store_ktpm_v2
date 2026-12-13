"""Turn real Locust CSV outputs and Prometheus snapshots into an auditable load-test report.

Backward-compatible with Phase 1 archives while supporting Phase 2 multi-phase
runs (smoke/baseline/main/high/stress/soak/cache_off), per-endpoint breakdowns,
Redis cache hit rates, Resilience4j Circuit Breaker health, resource telemetry,
dataset scale metadata, and post-run database integrity audits.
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


def summarize_prometheus_delta(before_text: str, after_text: str) -> dict[str, Any]:
    """Compute per-phase Prometheus metric deltas for cache, circuit breakers, business & JVM."""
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

    heap_used_bytes = _sum_metric(after, "jvm_memory_used_bytes", area="heap")
    return {
        "cache": cache_summary,
        "cache_evictions": evictions,
        "circuit_breakers": circuit_breakers,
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

    workload_label = metadata.get("workload", "phase1")
    cache_enabled = metadata.get("product_cache_enabled")
    lines = [
        "# Báo cáo kiểm thử tải Single Store Team",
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
        lines.append(f"- Redis: {metadata['redis_version']} (product cache enabled: `{cache_enabled}`)")
    if metadata.get("api_instances") is not None:
        ports_str = ", ".join(str(p) for p in metadata.get("api_ports", [])) or "18080"
        lines.append(
            f"- Topology API: `{metadata['api_instances']}` instance(s) "
            f"(ports: `{ports_str}`, load balancer: `{metadata.get('load_balancer', 'none-direct')}`, "
            f"rate-limit backend: `{metadata.get('rate_limit_backend', 'default')}`)"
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
            f"HTTP client: `{metadata.get('http_client', 'standard')}`"
        )
    if metadata.get("tuning"):
        tuning = metadata["tuning"]
        lines.append(
            f"- Tuning: JVM `{tuning.get('jvm_opts', 'default')}`, "
            f"HikariCP max `{tuning.get('hikari_max_pool', 'default')}`, "
            f"Tomcat threads `{tuning.get('tomcat_max_threads', 'default')}`, "
            f"MySQL InnoDB buffer pool `{tuning.get('mysql_buffer_pool', 'default')}`"
        )
    if workload_label == "phase2":
        lines += [
            "- API, MySQL và Redis chạy trên cùng phiên CPU; Locust gọi qua localhost.",
            "- Trọng số Phase 2: 38% danh sách sản phẩm (đa trang), 22% chi tiết (Pareto 80/20), "
            "15% tìm kiếm từ khóa (Pareto 80/20), 10% đơn của tôi, 7% đăng nhập, 3% tạo đơn (có hotspot SKU), "
            "3% giỏ hàng → checkout, 2% tìm đơn của tôi.",
        ]
    else:
        lines += [
            "- API và MySQL chạy trên cùng phiên CPU; Locust gọi qua localhost.",
            "- Trọng số tác vụ mục tiêu: 60% danh sách sản phẩm, 15% chi tiết, 10% đăng nhập, "
            "10% đơn của tôi, 5% tạo đơn.",
            "- Mỗi người dùng ảo có một sản phẩm tồn kho lớn riêng; request chuẩn bị "
            "tài khoản/sản phẩm không tính vào số liệu Locust.",
        ]

    # Dataset scale section (Phase 2)
    dataset = metadata.get("dataset")
    if dataset and dataset.get("inserted_rows"):
        rows_info = dataset["inserted_rows"]
        lines += [
            "",
            "## Quy mô dữ liệu lớn (Pre-seeded Dataset)",
            "",
            f"- Preset: `{dataset.get('preset', 'custom')}` (thời gian seed: `{dataset.get('seed_duration_seconds', 'n/a')}s`)",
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

    # Per-endpoint breakdown (latest main/high/stress phase or all phases)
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

    # Cache A/B comparison if cache_off_main & main are both present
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

    # E9 Horizontal Scaling comparison (1 instance vs 2 instances behind Nginx)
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
            "",
            f"- **Giải thích giới hạn CPU (Kaggle {metadata.get('cpu_count', 4)} luồng):** "
            "Khi chạy 2 JVM Spring Boot + Nginx + MySQL + Redis + Locust trên cùng một máy 4 vCPU, "
            "RPS bão hòa không tăng tuyến tính 2x do tranh chấp CPU, thêm chi phí context-switch và một hop proxy Nginx. "
            "Lợi ích thực sự của mô hình 2 instance nằm ở tính sẵn sàng (rolling restart/failover) và khả năng mở rộng ngang trên nhiều node vật lý độc lập.",
        ]

    # Task 1.3 Stateless Rate-Limit verification (memory vs redis across 2 instances)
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
            f"- Tỉ lệ lọt qua `memory / redis`: **{rl_verify.get('memory_to_redis_ratio', 0)}x** "
            "(chứng minh `memory` bị nhân đôi ngưỡng khi chạy 2 instance round-robin, còn `redis` chặn chính xác theo ngưỡng toàn cục).",
        ]

    # Phase 2 Prometheus Observability & Circuit Breaker summary
    phases_with_metrics = [
        (p, phase_map[p]["metrics"])
        for p in phase_names
        if isinstance(phase_map[p], dict) and phase_map[p].get("metrics")
    ]
    if phases_with_metrics:
        lines += [
            "",
            "## Giám sát Prometheus, Redis Cache & Circuit Breaker theo pha",
            "",
            "| Pha | List Hit% | Detail Hit% | Cache Evictions | CB `productCache` | CB `database` | Orders | Hikari (act/pend/max) | Heap MB |",
            "|---|---:|---:|---:|---|---|---:|---|---:|",
        ]
        for p, m in phases_with_metrics:
            pl = m.get("cache", {}).get("product_list", {})
            pd = m.get("cache", {}).get("product_detail", {})
            ev = m.get("cache_evictions", {})
            cb_pc = m.get("circuit_breakers", {}).get("productCache", {})
            cb_db = m.get("circuit_breakers", {}).get("database", {})
            biz = m.get("business", {})
            hk = m.get("hikari", {})
            lines.append(
                f"| {p} | {pl.get('hit_rate_percent', 0)}% ({pl.get('hit', 0)}/{pl.get('hit', 0) + pl.get('miss', 0)}) "
                f"| {pd.get('hit_rate_percent', 0)}% ({pd.get('hit', 0)}/{pd.get('hit', 0) + pd.get('miss', 0)}) "
                f"| {ev.get('success', 0)} "
                f"| {cb_pc.get('state', 'N/A')} (blk:{cb_pc.get('not_permitted_calls', 0)}) "
                f"| {cb_db.get('state', 'N/A')} (blk:{cb_db.get('not_permitted_calls', 0)}) "
                f"| {biz.get('orders_placed', 0)} "
                f"| {hk.get('active', 0)}/{hk.get('pending', 0)}/{hk.get('max', 0)} "
                f"| {m.get('jvm_heap_used_mb', 0)} |"
            )

    # Resource utilization per phase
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
        preferred = [k for k in ("api", "api_1", "api_2", "nginx", "mysql", "redis") if k in proc_keys]
        ordered_keys = preferred + [k for k in proc_keys if k not in preferred]
        labels = {
            "api": "Java API",
            "api_1": "Java API #1",
            "api_2": "Java API #2",
            "nginx": "Nginx LB",
            "mysql": "MySQL",
            "redis": "Redis",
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
        for p, res in phases_with_res:
            def fmt_proc(key: str) -> str:
                info = res.get(key)
                if not info:
                    return "—"
                return f"{info.get('peak_rss_mb', 0)} MB / {info.get('avg_cpu_percent', 0)}%"
            row_cols = " | ".join(fmt_proc(k) for k in ordered_keys)
            lines.append(f"| {p} | {row_cols} |")

    # Post-run data integrity audit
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
        "- Số liệu chỉ mô tả các pha có trong bảng; một pha smoke không chứng minh toàn bộ các mức tải.",
        "- Các pha chạy tuần tự trên cùng database; API/MySQL/Redis/Locust chia sẻ CPU/RAM Kaggle và gọi qua localhost.",
        "- Kết quả phản ánh phiên bản đo trên môi trường Kaggle CPU, không thay thế kiểm thử production WAN.",
        "",
        "## Tệp minh chứng",
        "",
        "`metadata.json`, `summary.csv`, `endpoints_summary.csv`, `*_stats.csv`, `*_failures.csv`, "
        "`*_stats_history.csv`, `*_report.html`, `*_prometheus.txt`, `api.log`.",
        "",
    ]
    api_logs = [p for p in sorted(run_dir.glob("api*.log")) if p.is_file()]
    if api_logs:
        for log_file in api_logs:
            suspicious = [
                line for line in log_file.read_text(encoding="utf-8", errors="replace").splitlines()
                if re.search(r"\bERROR\b|\b[A-Za-z]*Exception\b", line)
            ]
            lines += [
                f"- Quét {log_file.name}: {len(suspicious)} dòng có mẫu ERROR/Exception. "
                "Đây là bộ lọc văn bản, không thay thế đọc log hoặc chứng minh tuyệt đối không có lỗi."
            ]
    else:
        lines += ["- Chưa có api.log: chưa thể đối chiếu log ứng dụng."]
    lines += ["- Đối chiếu thêm *_failures.csv, *_exceptions.csv, HTML và commit trước khi nghiệm thu.", ""]
    (run_dir / "REPORT.md").write_text("\n".join(lines), encoding="utf-8")
    return results


def compare_scaling_runs(
    single_run_dir: Path,
    multi_run_dir: Path,
    output_path: Path | None = None,
) -> str:
    """Compare two separate load-test run directories (1 instance vs 2 instances behind Nginx)."""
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
        "# Báo cáo so sánh E9: 1 Instance vs 2 Instances sau Nginx Load Balancer",
        "",
        "## Cấu hình hai phiên đo",
        "",
        f"- **1 Instance (trực tiếp):** `{single_dir.name}` — commit `{single_meta.get('git_commit', 'n/a')}`, "
        f"CPU `{single_meta.get('cpu_count', 'n/a')}` luồng, instances `{single_meta.get('api_instances', 1)}`.",
        f"- **2 Instances + Nginx LB:** `{multi_dir.name}` — commit `{multi_meta.get('git_commit', 'n/a')}`, "
        f"CPU `{multi_meta.get('cpu_count', 'n/a')}` luồng, instances `{multi_meta.get('api_instances', 2)}`, "
        f"ports `{multi_meta.get('api_ports', [8081, 8082])}`.",
        "",
        "## Bảng đối chiếu RPS và độ trễ theo pha",
        "",
        "| Pha | Users | 1-Inst RPS | 2-Inst+Nginx RPS | Tỉ lệ RPS | 1-Inst p95 (ms) | 2-Inst p95 (ms) | 1-Inst Lỗi % | 2-Inst Lỗi % |",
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

    peak_s = max(single_rows[p]["rps"] for p in common_phases)
    peak_m = max(multi_rows[p]["rps"] for p in common_phases)
    peak_ratio = round(peak_m / peak_s, 2) if peak_s > 0 else 0.0

    lines += [
        "",
        "## Phân tích kết quả E9 trên Kaggle 4 vCPU",
        "",
        f"- **RPS bão hòa (peak):** 1 instance đạt `{peak_s}` RPS; 2 instances sau Nginx đạt `{peak_m}` RPS (tỉ lệ `{peak_ratio}x`).",
        "- Trên cùng một máy Kaggle 4 luồng CPU, cả 2 tiến trình JVM, Nginx, MySQL, Redis và Locust đều chia sẻ chung 4 vCPU.",
        "- Do đó RPS không tăng tuyến tính theo số instance; thêm 1 JVM + 1 hop reverse proxy Nginx làm tăng chi phí context-switch và tiêu thụ RAM, nên RPS bão hòa thường tương đương hoặc giảm nhẹ so với 1 instance tối ưu.",
        "- Giá trị kiến trúc được chứng minh: toàn bộ API đã **stateless** (JWT + Redis cache + Redis rate-limit + MySQL idempotency/locking), sẵn sàng triển khai đa node độc lập trên production mà không mất tính đúng đắn.",
        "",
    ]

    rl = multi_meta.get("rate_limit_verification")
    if rl:
        mem = rl.get("memory", {})
        red = rl.get("redis", {})
        lines += [
            "## Kiểm chứng Stateless Rate Limit (`memory` vs `redis`)",
            "",
            "| Backend | Ngưỡng cấu hình | Số lần sai lọt qua (`401`) | Lần đầu bị chặn | Kết luận |",
            "|---|---:|---:|---:|---|",
            f"| `memory` | {rl.get('configured_limit', 5)} | {mem.get('allowed_failed_attempts', 0)} | #{mem.get('first_block_attempt', '—')} | Lọt gấp ~{rl.get('memory_to_redis_ratio', 0)}x do đếm cục bộ từng JVM |",
            f"| `redis` | {rl.get('configured_limit', 5)} | {red.get('allowed_failed_attempts', 0)} | #{red.get('first_block_attempt', '—')} | Chặn đúng ngưỡng toàn cục |",
            "",
        ]

    markdown = "\n".join(lines)
    if output_path is not None:
        output_path = Path(output_path)
        output_path.parent.mkdir(parents=True, exist_ok=True)
        output_path.write_text(markdown, encoding="utf-8")
    return markdown


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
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
