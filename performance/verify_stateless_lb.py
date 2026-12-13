"""Verify stateless multi-instance behavior behind Nginx Load Balancer (Task 1.3).

Checks:
1. Round-robin upstream distribution across API instances (via X-Upstream-Addr) and
   preservation of X-Request-Id header.
2. Login rate-limit / throttle behavior under 2 instances behind Nginx:
   - RATE_LIMIT_BACKEND=memory: each instance tracks counters in its own heap, so ~2x
     the configured limit of failed logins slip through before both instances block.
   - RATE_LIMIT_BACKEND=redis: shared Redis state enforces the exact configured limit
     across all instances.
"""

from __future__ import annotations

import argparse
import json
import secrets
import urllib.error
import urllib.request
from collections import Counter
from pathlib import Path


def probe_round_robin(base_url: str, *, requests_count: int = 10, timeout: float = 5.0) -> dict:
    """Send GET /api/health through Nginx and verify round-robin and X-Request-Id echo."""
    base = base_url.rstrip("/")
    upstreams: Counter[str] = Counter()
    preserved_request_ids = 0

    for idx in range(requests_count):
        req_id = f"lb-probe-{idx}-{secrets.token_hex(4)}"
        req = urllib.request.Request(
            f"{base}/api/health",
            headers={
                "X-Request-Id": req_id,
                "X-Forwarded-For": "203.0.113.10",
            },
            method="GET",
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status != 200:
                raise RuntimeError(f"Health probe returned HTTP {resp.status}")
            upstream = resp.headers.get("X-Upstream-Addr", "unknown").strip()
            upstreams[upstream] += 1
            if resp.headers.get("X-Request-Id", "").strip() == req_id:
                preserved_request_ids += 1

    return {
        "requests": requests_count,
        "upstream_counts": dict(upstreams),
        "distinct_upstreams": len([k for k in upstreams if k and k != "unknown"]),
        "preserved_request_ids": preserved_request_ids,
        "all_request_ids_preserved": preserved_request_ids == requests_count,
    }


def probe_login_rate_limit(
    base_url: str,
    email: str,
    *,
    max_attempts: int = 15,
    client_ip: str = "203.0.113.55",
    wrong_password: str = "WrongPass!999",
    timeout: float = 10.0,
) -> dict:
    """Send consecutive failed logins through Nginx and count attempts before throttle/lock.

    Treats HTTP 429 (Too Many Requests) and HTTP 423 (Locked) as blocked responses,
    and HTTP 401 (Unauthorized) as unblocked failed attempts.
    """
    base = base_url.rstrip("/")
    attempts: list[dict] = []
    allowed_before_block = 0
    blocked_count = 0
    first_block_status: int | None = None
    first_block_attempt: int | None = None
    upstream_counts: Counter[str] = Counter()

    payload = json.dumps({"email": email, "password": wrong_password}).encode("utf-8")

    for attempt_no in range(1, max_attempts + 1):
        req_id = f"rl-check-{attempt_no}-{secrets.token_hex(3)}"
        req = urllib.request.Request(
            f"{base}/api/auth/login",
            data=payload,
            headers={
                "Content-Type": "application/json",
                "X-Forwarded-For": client_ip,
                "X-Request-Id": req_id,
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                status = resp.status
                upstream = resp.headers.get("X-Upstream-Addr", "unknown").strip()
                echoed_id = resp.headers.get("X-Request-Id", "").strip()
        except urllib.error.HTTPError as err:
            status = err.code
            upstream = err.headers.get("X-Upstream-Addr", "unknown").strip() if err.headers else "unknown"
            echoed_id = err.headers.get("X-Request-Id", "").strip() if err.headers else ""

        upstream_counts[upstream] += 1
        attempts.append({
            "attempt": attempt_no,
            "status": status,
            "upstream": upstream,
            "request_id_preserved": echoed_id == req_id,
        })

        if status in (423, 429):
            blocked_count += 1
            if first_block_attempt is None:
                first_block_attempt = attempt_no
                first_block_status = status
        elif status == 401:
            allowed_before_block += 1

    return {
        "email": email,
        "client_ip": client_ip,
        "total_attempts": max_attempts,
        "allowed_failed_attempts": allowed_before_block,
        "blocked_attempts": blocked_count,
        "first_block_attempt": first_block_attempt,
        "first_block_status": first_block_status,
        "upstream_counts": dict(upstream_counts),
        "attempts": attempts,
    }


def evaluate_rate_limit_comparison(
    memory_probe: dict,
    redis_probe: dict,
    *,
    configured_limit: int = 5,
    instances: int = 2,
) -> dict:
    """Evaluate memory vs redis rate-limit behavior across multiple instances."""
    mem_allowed = int(memory_probe.get("allowed_failed_attempts", 0))
    redis_allowed = int(redis_probe.get("allowed_failed_attempts", 0))

    memory_leaks_across_instances = mem_allowed > configured_limit
    redis_enforces_exact_limit = (
        redis_allowed <= configured_limit
        and int(redis_probe.get("blocked_attempts", 0)) > 0
    )
    ratio = round(mem_allowed / redis_allowed, 2) if redis_allowed > 0 else 0.0

    return {
        "instances": instances,
        "configured_limit": configured_limit,
        "memory": {
            "backend": "memory",
            "allowed_failed_attempts": mem_allowed,
            "blocked_attempts": int(memory_probe.get("blocked_attempts", 0)),
            "first_block_attempt": memory_probe.get("first_block_attempt"),
            "first_block_status": memory_probe.get("first_block_status"),
            "upstream_counts": memory_probe.get("upstream_counts", {}),
        },
        "redis": {
            "backend": "redis",
            "allowed_failed_attempts": redis_allowed,
            "blocked_attempts": int(redis_probe.get("blocked_attempts", 0)),
            "first_block_attempt": redis_probe.get("first_block_attempt"),
            "first_block_status": redis_probe.get("first_block_status"),
            "upstream_counts": redis_probe.get("upstream_counts", {}),
        },
        "memory_to_redis_ratio": ratio,
        "memory_leaks_across_instances": memory_leaks_across_instances,
        "redis_enforces_exact_limit": redis_enforces_exact_limit,
        "passed": memory_leaks_across_instances and redis_enforces_exact_limit,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:18080")
    parser.add_argument("--email", required=True, help="Existing customer email for login throttle probe")
    parser.add_argument("--max-attempts", type=int, default=15)
    parser.add_argument("--client-ip", default="203.0.113.55")
    parser.add_argument("--health-probes", type=int, default=10)
    parser.add_argument("--output-json", type=Path, default=None)
    args = parser.parse_args()

    rr = probe_round_robin(args.base_url, requests_count=args.health_probes)
    rl = probe_login_rate_limit(
        args.base_url,
        args.email,
        max_attempts=args.max_attempts,
        client_ip=args.client_ip,
    )
    payload = {"round_robin": rr, "rate_limit": rl}
    if args.output_json:
        args.output_json.parent.mkdir(parents=True, exist_ok=True)
        args.output_json.write_text(json.dumps(payload, indent=2), encoding="utf-8")
    print(json.dumps(payload, indent=2))


if __name__ == "__main__":
    main()
