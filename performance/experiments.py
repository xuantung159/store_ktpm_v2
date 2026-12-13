"""Task 2.5 - experiments E1, E2, E3: run plan, SQL invariants, result analysis and report.

This module is pure logic (no Kaggle/MySQL/Locust dependency) so it can be unit-tested offline.
`kaggle_run.py --experiment ...` owns the orchestration (start API, seed, run Locust, drain, audit).

Experiments (S = 100 units of stock on ONE product, N virtual users all buying 1 unit at once):
  E1  Hotspot / overselling: N = 50/100/200 x inventory strategy pessimistic | optimistic | atomic.
  E2  Reservation + abandoned payment: RESERVATION_ENABLED=true, short TTL; a fraction of users
      calls mock-pay, the others abandon; the expiry job must give the stock back exactly once.
  E3  Idempotency: every user sends the same order 2-5 times with one Idempotency-Key (sequential or
      parallel). Control run (no key / feature off) shows what the invariants catch.

"Invariants" below are SQL queries that count VIOLATIONS; a check passes when the count is 0.
"""

from __future__ import annotations

import json
import math
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Callable, Iterable

STOCK = 100
HOTSPOT_USERS = (50, 100, 200)
DUPLICATE_USERS = (50, 100, 200)
STRATEGIES = ("pessimistic", "optimistic", "atomic")
E2_PAY_RATIOS = (1.0, 0.5)
RESERVATION_TTL_SECONDS = 20
RESERVATION_JOB_INTERVAL_MS = 1000
EXPERIMENT_NAMES = ("e1", "e2", "e3")

DIALECTS = {"mysql": {"NOW": "NOW(6)"}, "sqlite": {"NOW": "datetime('now')"}}


# --------------------------------------------------------------------------------------------
# Run plan
# --------------------------------------------------------------------------------------------
@dataclass(frozen=True)
class RunSpec:
    run_id: str
    experiment: str            # e1 | e2 | e3
    title: str
    scenario: str              # hotspot | duplicate
    users: int
    stock: int = STOCK
    strategy: str = "pessimistic"
    reservation: bool = False
    idempotency: bool = False
    pay_ratio: float | None = None
    use_key: bool = True
    control: bool = False      # control run: violations of the idempotency invariants are EXPECTED

    def config_signature(self) -> tuple:
        """Runs with the same signature share one API process (no restart)."""
        return (self.strategy, self.reservation, self.idempotency)

    def api_env(self) -> dict[str, str]:
        env = {
            "INVENTORY_STRATEGY": self.strategy,
            "RESERVATION_ENABLED": "true" if self.reservation else "false",
            "IDEMPOTENCY_ENABLED": "true" if self.idempotency else "false",
            "RATE_LIMIT_ENABLED": "false",   # 200 users share one IP; rate limiting is not under test here
            # The DB circuit breaker counts slow calls (>2s); 200 users queueing on one row lock could trip it and
            # turn a locking experiment into a 503 experiment, so it is off here (it is not the variable under test).
            "DB_CB_ENABLED": "false",
        }
        if self.reservation:
            env["RESERVATION_TTL"] = f"PT{RESERVATION_TTL_SECONDS}S"
            env["RESERVATION_JOB_INTERVAL_MS"] = str(RESERVATION_JOB_INTERVAL_MS)
        return env

    def locust_env(self) -> dict[str, str]:
        env = {"LOAD_SCENARIO": self.scenario, "LOAD_SCENARIO_USERS": str(self.users)}
        if self.scenario == "hotspot" and self.pay_ratio is not None:
            env["LOAD_HOTSPOT_PAY_RATIO"] = str(self.pay_ratio)
        if self.scenario == "duplicate":
            env["LOAD_DUP_USE_KEY"] = "1" if self.use_key else "0"
        return env

    @property
    def expected_fulfilled(self) -> int:
        """Number of logical orders that SHOULD succeed when nothing is lost to contention."""
        return min(self.users, self.stock)


def plan_runs(selection: Iterable[str] = EXPERIMENT_NAMES) -> list[RunSpec]:
    chosen = {item.strip().lower() for item in selection}
    unknown = chosen - set(EXPERIMENT_NAMES)
    if unknown:
        raise ValueError(f"Unknown experiment(s) {sorted(unknown)}; expected {EXPERIMENT_NAMES} or 'all'")
    runs: list[RunSpec] = []
    if "e1" in chosen:
        for strategy in STRATEGIES:
            for users in HOTSPOT_USERS:
                runs.append(RunSpec(f"e1-{strategy}-n{users}", "e1", f"E1 {strategy} N={users}", "hotspot",
                                    users, strategy=strategy))
    if "e2" in chosen:
        for pay in E2_PAY_RATIOS:
            for users in HOTSPOT_USERS:
                label = f"pay{int(pay * 100)}"
                runs.append(RunSpec(f"e2-{label}-n{users}", "e2", f"E2 pay={int(pay * 100)}% N={users}", "hotspot",
                                    users, reservation=True, pay_ratio=pay))
    if "e3" in chosen:
        for users in DUPLICATE_USERS:
            runs.append(RunSpec(f"e3-key-n{users}", "e3", f"E3 Idempotency-Key N={users}", "duplicate",
                                users, idempotency=True))
        runs.append(RunSpec("e3-control-n100", "e3", "E3 control (no key) N=100", "duplicate", 100,
                            idempotency=False, use_key=False, control=True))
    # Stable sort: group by API configuration so the runner restarts the API as rarely as possible.
    order = {sig: idx for idx, sig in enumerate(dict.fromkeys(run.config_signature() for run in runs))}
    return sorted(runs, key=lambda run: order[run.config_signature()])


# --------------------------------------------------------------------------------------------
# SQL invariants (each query returns the NUMBER OF VIOLATIONS; 0 = pass)
# {P} product id, {S} opening stock, {NOW} dialect specific "current timestamp"
# --------------------------------------------------------------------------------------------
LIVE = "('CANCELLED','EXPIRED')"   # orders in these states no longer hold stock


@dataclass(frozen=True)
class Invariant:
    id: str
    group: str                 # stock | ledger | order | reservation | idempotency
    title: str
    sql: str
    applies: Callable[[RunSpec], bool]


def _always(_: RunSpec) -> bool:
    return True


def _reservation(spec: RunSpec) -> bool:
    return spec.reservation


def _idempotent(spec: RunSpec) -> bool:
    return spec.scenario == "duplicate"


INVARIANTS: tuple[Invariant, ...] = (
    Invariant("S1", "stock", "Tồn kho không âm",
              "SELECT COUNT(*) FROM products WHERE id = {P} AND stock_quantity < 0", _always),
    Invariant("S2", "stock", "Không bán vượt tồn: tổng SL đơn còn hiệu lực <= S",
              "SELECT COUNT(*) FROM (SELECT SUM(oi.quantity) AS q FROM order_items oi "
              "JOIN orders o ON o.id = oi.order_id WHERE oi.product_id = {P} AND o.status NOT IN " + LIVE +
              ") t WHERE t.q > {S}", _always),
    Invariant("S3", "stock", "Bảo toàn: S - tồn hiện tại = tổng SL các đơn còn hiệu lực",
              "SELECT COUNT(*) FROM products p WHERE p.id = {P} AND ({S} - p.stock_quantity) <> COALESCE("
              "(SELECT SUM(oi.quantity) FROM order_items oi JOIN orders o ON o.id = oi.order_id "
              "WHERE oi.product_id = {P} AND o.status NOT IN " + LIVE + "), 0)", _always),
    Invariant("L1", "ledger", "Sổ cái: tồn hiện tại = tổng quantity_change",
              "SELECT COUNT(*) FROM products p WHERE p.id = {P} AND p.stock_quantity <> COALESCE("
              "(SELECT SUM(quantity_change) FROM inventory_movements WHERE product_id = {P}), 0)", _always),
    Invariant("L2", "ledger", "Mỗi dòng sổ cái: stock_after = stock_before + quantity_change và >= 0",
              "SELECT COUNT(*) FROM inventory_movements WHERE product_id = {P} AND (stock_after <> "
              "stock_before + quantity_change OR stock_before < 0 OR stock_after < 0)", _always),
    Invariant("L3", "ledger", "Mỗi đơn có đúng 1 dòng SALE cho sản phẩm",
              "SELECT COUNT(*) FROM orders o JOIN order_items oi ON oi.order_id = o.id AND oi.product_id = {P} "
              "LEFT JOIN (SELECT order_id, COUNT(*) AS c FROM inventory_movements WHERE product_id = {P} "
              "AND movement_type = 'SALE' GROUP BY order_id) m ON m.order_id = o.id "
              "WHERE COALESCE(m.c, 0) <> 1", _always),
    Invariant("L4", "ledger", "Hoàn kho đúng 1 lần: SALE_REVERSAL = 1 khi đơn CANCELLED/EXPIRED, = 0 nếu khác",
              "SELECT COUNT(*) FROM orders o JOIN order_items oi ON oi.order_id = o.id AND oi.product_id = {P} "
              "LEFT JOIN (SELECT order_id, COUNT(*) AS c FROM inventory_movements WHERE product_id = {P} "
              "AND movement_type = 'SALE_REVERSAL' GROUP BY order_id) m ON m.order_id = o.id "
              "WHERE COALESCE(m.c, 0) <> CASE WHEN o.status IN " + LIVE + " THEN 1 ELSE 0 END", _always),
    Invariant("O1", "order", "Mọi đơn đều có order_items",
              "SELECT COUNT(*) FROM orders o LEFT JOIN order_items oi ON oi.order_id = o.id "
              "WHERE oi.id IS NULL", _always),
    Invariant("O2", "order", "Mỗi user tối đa 1 đơn trên sản phẩm (mỗi user chỉ có 1 đơn logic)",
              "SELECT COUNT(*) FROM (SELECT o.user_id FROM orders o JOIN order_items oi ON oi.order_id = o.id "
              "WHERE oi.product_id = {P} GROUP BY o.user_id HAVING COUNT(*) > 1) t", _always),
    Invariant("R1", "reservation", "Trạng thái giữ chỗ khớp trạng thái đơn "
              "(PENDING_PAYMENT-ACTIVE, CONFIRMED-CONSUMED, EXPIRED-RELEASED)",
              "SELECT COUNT(*) FROM inventory_reservations r JOIN orders o ON o.id = r.order_id "
              "WHERE r.product_id = {P} AND NOT ((o.status = 'PENDING_PAYMENT' AND r.status = 'ACTIVE') "
              "OR (o.status = 'CONFIRMED' AND r.status = 'CONSUMED') "
              "OR (o.status = 'EXPIRED' AND r.status = 'RELEASED') OR o.status = 'CANCELLED')", _reservation),
    Invariant("R2", "reservation", "Không còn giữ chỗ ACTIVE đã quá hạn sau khi job chạy xong",
              "SELECT COUNT(*) FROM inventory_reservations WHERE product_id = {P} AND status = 'ACTIVE' "
              "AND expires_at < {NOW}", _reservation),
    Invariant("R3", "reservation", "Mỗi đơn có đúng 1 giữ chỗ và số lượng khớp order_items",
              "SELECT COUNT(*) FROM orders o JOIN order_items oi ON oi.order_id = o.id AND oi.product_id = {P} "
              "LEFT JOIN inventory_reservations r ON r.order_id = o.id AND r.product_id = {P} "
              "WHERE r.id IS NULL OR r.quantity <> oi.quantity", _reservation),
    Invariant("D1", "idempotency", "Không còn khóa PROCESSING treo",
              "SELECT COUNT(*) FROM idempotency_keys WHERE status = 'PROCESSING'", _idempotent),
    Invariant("D2", "idempotency", "Mỗi khóa COMPLETED trỏ tới đúng 1 đơn tồn tại của cùng user",
              "SELECT COUNT(*) FROM idempotency_keys k LEFT JOIN orders o ON o.id = "
              "CAST(JSON_EXTRACT(k.response_body, '$.id') AS UNSIGNED) AND o.user_id = k.user_id "
              "WHERE k.status = 'COMPLETED' AND o.id IS NULL", _idempotent),
    Invariant("D3", "idempotency", "Hai khóa khác nhau không bao giờ trỏ tới cùng một đơn",
              "SELECT COUNT(*) FROM (SELECT CAST(JSON_EXTRACT(response_body, '$.id') AS UNSIGNED) AS order_ref "
              "FROM idempotency_keys WHERE status = 'COMPLETED' GROUP BY order_ref HAVING COUNT(*) > 1) t", _idempotent),
    Invariant("D4", "idempotency", "Mỗi đơn của sản phẩm đều có khóa COMPLETED tương ứng",
              "SELECT COUNT(*) FROM orders o JOIN order_items oi ON oi.order_id = o.id AND oi.product_id = {P} "
              "LEFT JOIN idempotency_keys k ON k.user_id = o.user_id AND k.status = 'COMPLETED' "
              "AND CAST(JSON_EXTRACT(k.response_body, '$.id') AS UNSIGNED) = o.id WHERE k.id IS NULL",
              _idempotent),
)

# For the E3 control run (feature off, no key) these are expected to be violated: they prove the
# checks are able to detect duplicated orders, so they are reported but do not fail the run.
CONTROL_EXPECTED = {"O2", "D4"}


def render_sql(invariant: Invariant, *, product_id: int, stock: int, dialect: str = "mysql") -> str:
    return invariant.sql.format(P=int(product_id), S=int(stock), **DIALECTS[dialect])


def evaluate_invariants(scalar: Callable[[str], int], spec: RunSpec, product_id: int,
                        dialect: str = "mysql") -> list[dict[str, Any]]:
    """Run every applicable invariant. `scalar(sql)` must return the integer of a COUNT(*) query."""
    results = []
    for inv in INVARIANTS:
        if not inv.applies(spec):
            continue
        violations = int(scalar(render_sql(inv, product_id=product_id, stock=spec.stock, dialect=dialect)))
        expected = spec.control and inv.id in CONTROL_EXPECTED
        results.append({
            "id": inv.id, "group": inv.group, "title": inv.title, "violations": violations,
            "expected_violation": expected,
            # a control check "passes" when it DOES expose the duplicates (>0)
            "passed": violations > 0 if expected else violations == 0,
        })
    return results


# --------------------------------------------------------------------------------------------
# Attempt log (Locust JSONL) analysis
# --------------------------------------------------------------------------------------------
def load_records(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        return []
    rows = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line:
            rows.append(json.loads(line))
    return rows


def percentile(values: list[float], pct: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    rank = max(1, math.ceil(pct / 100.0 * len(ordered)))
    return round(ordered[min(rank, len(ordered)) - 1], 1)


def _classify_409(record: dict[str, Any]) -> str:
    code = (record.get("code") or "").upper()
    message = (record.get("message") or "").lower()
    if code == "IDEMPOTENCY_IN_PROGRESS":
        return "in_progress"
    if "tồn kho" in message:
        return "out_of_stock"
    if "cùng lúc" in message:
        return "contention"
    return "other_conflict"


def summarize_attempts(spec: RunSpec, records: list[dict[str, Any]]) -> dict[str, Any]:
    orders = [r for r in records if r.get("kind") in ("order", "dup_sequential", "dup_parallel")]
    latencies = [float(r["latency_ms"]) for r in orders if r.get("latency_ms") is not None]
    created = [r for r in orders if r.get("status") == 201]
    summary: dict[str, Any] = {
        "users": len({r["email"] for r in orders}),
        "requests": len(orders),
        "created_201": len(created),
        "conflict_409": {"out_of_stock": 0, "contention": 0, "in_progress": 0, "other_conflict": 0},
        "other_status": {},
        "latency_ms": {"p50": percentile(latencies, 50), "p95": percentile(latencies, 95),
                       "p99": percentile(latencies, 99), "max": round(max(latencies), 1) if latencies else 0.0},
    }
    for record in orders:
        status = record.get("status")
        if status == 409:
            summary["conflict_409"][_classify_409(record)] += 1
        elif status != 201:
            summary["other_status"][str(status)] = summary["other_status"].get(str(status), 0) + 1
    errors = [r for r in records if r.get("kind") == "error"]
    if errors:
        summary["other_status"]["exception"] = len(errors)
    stamps = [r["t"] for r in orders if "t" in r]
    summary["window_seconds"] = round(max(stamps) - min(stamps), 3) if len(stamps) > 1 else 0.0

    if spec.scenario == "hotspot":
        summary["distinct_orders"] = len({r["order_id"] for r in created})
        decisions = [r for r in records if r.get("kind") == "pay_decision"]
        pays = [r for r in records if r.get("kind") == "pay"]
        summary["payment"] = {
            "decided_to_pay": sum(1 for r in decisions if r.get("pays")),
            "abandoned": sum(1 for r in decisions if not r.get("pays")),
            "paid_200": sum(1 for r in pays if r.get("status") == 200),
            "pay_409": sum(1 for r in pays if r.get("status") == 409),
            "pay_other": sum(1 for r in pays if r.get("status") not in (200, 409)),
        }
    else:
        plans = [r for r in records if r.get("kind") == "plan"]
        per_user: dict[str, set] = {}
        for record in created:
            per_user.setdefault(record["email"], set()).add(record["order_id"])
        summary["duplicates"] = {
            "logical_orders": len(plans),
            "sends_total": sum(int(p.get("sends", 0)) for p in plans),
            "parallel_users": sum(1 for p in plans if p.get("parallel")),
            "replayed_201": sum(1 for r in created if r.get("replayed")),
            "users_with_201": len(per_user),
            "users_with_multiple_order_ids": sum(1 for ids in per_user.values() if len(ids) > 1),
            "distinct_orders": len({oid for ids in per_user.values() for oid in ids}),
        }
        summary["distinct_orders"] = summary["duplicates"]["distinct_orders"]
    return summary


def client_checks(spec: RunSpec, summary: dict[str, Any], db_orders_on_product: int,
                  db_live_orders: int | None = None) -> list[dict[str, Any]]:
    """Cross-check what the clients saw with what the database stored (python side of the audit)."""
    checks = [
        {"id": "C1", "title": "Không có 5xx/429/422/timeout (chỉ 201 hoặc 409 hợp lệ)",
         "passed": not summary["other_status"], "detail": summary["other_status"] or "ok"},
        {"id": "C2", "title": "Số order_id mà client nhận được = số đơn trong DB cho sản phẩm",
         "passed": summary["distinct_orders"] == db_orders_on_product,
         "detail": f"client={summary['distinct_orders']} db={db_orders_on_product}"},
    ]
    if spec.scenario == "hotspot":
        checks.append({"id": "C3", "title": "Số response 201 <= S (không bán vượt tồn qua API)",
                       "passed": summary["created_201"] <= spec.stock,
                       "detail": f"201={summary['created_201']} S={spec.stock}"})
    else:
        dup = summary["duplicates"]
        if spec.control:
            # Without a key, a repeated send is a brand-new order: some user must end up with several order ids.
            checks.append({"id": "C4", "title": "Control: gửi lặp không khóa tạo nhiều order_id cho cùng một user",
                           "passed": dup["users_with_multiple_order_ids"] > 0,
                           "detail": f"users_with_multiple_order_ids={dup['users_with_multiple_order_ids']}",
                           "expected_violation": True})
        else:
            checks.append({"id": "C4", "title": "Mọi response 201 của cùng một user cùng trỏ về 1 order_id",
                           "passed": dup["users_with_multiple_order_ids"] == 0,
                           "detail": f"users_with_multiple_order_ids={dup['users_with_multiple_order_ids']}"})
            checks.append({"id": "C5", "title": "Số đơn trong DB <= số đơn logic (mỗi đơn logic tạo tối đa 1 đơn)",
                           "passed": db_orders_on_product <= dup["logical_orders"],
                           "detail": f"db={db_orders_on_product} logical={dup['logical_orders']}"})
    return checks


def run_passed(invariants: list[dict[str, Any]], checks: list[dict[str, Any]]) -> bool:
    return all(item["passed"] for item in invariants) and all(item["passed"] for item in checks)


def sql_pass_rate(invariants: list[dict[str, Any]]) -> float:
    return round(100.0 * sum(1 for item in invariants if item["passed"]) / len(invariants), 1) if invariants else 0.0


# --------------------------------------------------------------------------------------------
# Report
# --------------------------------------------------------------------------------------------
def _fmt(value: Any) -> str:
    return "-" if value is None else str(value)


def _table(header: list[str], rows: list[list[Any]]) -> list[str]:
    lines = ["| " + " | ".join(header) + " |", "|" + "|".join("---" for _ in header) + "|"]
    lines += ["| " + " | ".join(_fmt(cell) for cell in row) + " |" for row in rows]
    return lines


def build_experiment_report(results: list[dict[str, Any]], metadata: dict[str, Any] | None = None) -> str:
    """Markdown report: one table per experiment + auto-derived analysis. Numbers come from `results` only."""
    metadata = metadata or {}
    done = [r for r in results if not r.get("error")]
    failed = [r for r in results if r.get("error")]
    total_checks = sum(len(r["invariants"]) for r in done)
    passed_checks = sum(1 for r in done for item in r["invariants"] if item["passed"])
    lines = ["# Task 2.5 - Kết quả thí nghiệm E1, E2, E3", ""]
    if metadata:
        lines += [f"- Môi trường: {metadata.get('environment', '-')}; commit `{metadata.get('git_commit', '-')}`",
                  f"- CPU/RAM: {metadata.get('cpu_count', '-')} vCPU / {metadata.get('memory_gb', '-')} GB; "
                  f"MySQL {metadata.get('mysql_version', '-')}; {metadata.get('java_version', '-')}", ""]
    rate = round(100.0 * passed_checks / total_checks, 1) if total_checks else 0.0
    lines += ["## Tổng quan", "",
              f"- Số lượt chạy: **{len(results)}** (lỗi hạ tầng: {len(failed)}).",
              f"- Kiểm tra bất biến SQL: **{passed_checks}/{total_checks} = {rate}%** pass "
              f"({'ĐẠT 100%' if total_checks and passed_checks == total_checks and not failed else 'CHƯA đạt 100%'}).",
              f"- Lượt chạy pass toàn bộ (SQL + đối chiếu client): "
              f"**{sum(1 for r in done if r['passed'])}/{len(results)}**.", ""]

    def section(name: str, title: str, builder: Callable[[list[dict[str, Any]]], list[str]]):
        subset = [r for r in done if r["spec"]["experiment"] == name]
        if subset:
            lines.extend([f"## {title}", ""] + builder(subset) + [""])

    section("e1", "E1 - Hotspot: N user cùng mua 1 sản phẩm (S=100)", _e1_lines)
    section("e2", "E2 - Giữ chỗ tồn kho và bỏ thanh toán", _e2_lines)
    section("e3", "E3 - Idempotency-Key và gửi lặp/song song", _e3_lines)

    lines += ["## Chi tiết bất biến theo từng lượt chạy", ""]
    for result in results:
        if result.get("error"):
            lines.append(f"- `{result['spec']['run_id']}`: LỖI HẠ TẦNG - {result['error']}")
            continue
        bad = [i for i in result["invariants"] if not i["passed"]] + [c for c in result["checks"] if not c["passed"]]
        lines.append(f"- `{result['spec']['run_id']}`: {len(result['invariants'])} SQL + {len(result['checks'])} client checks - "
                     + ("PASS" if not bad else "FAIL: " + ", ".join(item["id"] for item in bad)))
    lines += ["", "## Danh mục bất biến SQL", ""]
    lines += _table(["ID", "Nhóm", "Nội dung"], [[i.id, i.group, i.title] for i in INVARIANTS])
    lines += ["", "Mỗi truy vấn đếm số *vi phạm*; pass khi bằng 0. Với lượt control (E3 không khóa) O2/D4 được "
              "kỳ vọng **> 0** để chứng minh bất biến phát hiện được đơn trùng.", ""]
    return "\n".join(lines)


def _status(result: dict[str, Any]) -> str:
    if result.get("error"):
        return "LỖI"
    return "PASS" if result["passed"] else "FAIL"


def _e1_lines(subset: list[dict[str, Any]]) -> list[str]:
    rows = []
    for r in subset:
        s = r["summary"]
        c = s["conflict_409"]
        rows.append([r["spec"]["strategy"], r["spec"]["users"], s["created_201"], r["spec"]["expected_fulfilled"],
                     c["out_of_stock"], c["contention"], r["final_stock"], s["latency_ms"]["p50"],
                     s["latency_ms"]["p95"], s["latency_ms"]["max"], f"{r['sql_pass_rate']}%", _status(r)])
    lines = _table(["Chiến lược", "N", "Thành công", "Kỳ vọng", "409 hết hàng", "409 tranh chấp", "Tồn cuối",
                    "p50 ms", "p95 ms", "max ms", "SQL pass", "Kết quả"], rows)
    lines += ["", "**Phân tích**", ""]
    oversold = [r for r in subset if r["final_stock"] < 0 or r["summary"]["created_201"] > r["spec"]["stock"]]
    lines.append(f"- Overselling: **{len(oversold)}/{len(subset)}** lượt vi phạm (tồn âm hoặc >S đơn thành công).")
    short = [r for r in subset if r["summary"]["created_201"] < r["spec"]["expected_fulfilled"]]
    if short:
        lines.append("- Bán thiếu (an toàn nhưng mất đơn do tranh chấp): " + "; ".join(
            f"{r['spec']['strategy']} N={r['spec']['users']} chỉ {r['summary']['created_201']}/"
            f"{r['spec']['expected_fulfilled']}" for r in short) + ".")
    else:
        lines.append("- Mọi chiến lược bán đủ `min(N, S)` đơn ở mọi mức N.")
    for users in sorted({r["spec"]["users"] for r in subset}):
        group = {r["spec"]["strategy"]: r for r in subset if r["spec"]["users"] == users}
        if len(group) > 1:
            best = min(group.values(), key=lambda item: item["summary"]["latency_ms"]["p95"])
            lines.append(f"- N={users}: p95 thấp nhất là **{best['spec']['strategy']}** "
                         f"({best['summary']['latency_ms']['p95']} ms); "
                         + ", ".join(f"{k}={v['summary']['latency_ms']['p95']} ms" for k, v in group.items()) + ".")
    return lines


def _e2_lines(subset: list[dict[str, Any]]) -> list[str]:
    rows = []
    for r in subset:
        s = r["summary"]
        pay = s.get("payment", {})
        rows.append([f"{int(r['spec']['pay_ratio'] * 100)}%", r["spec"]["users"], s["created_201"],
                     pay.get("paid_200", 0), pay.get("abandoned", 0), r.get("order_status_counts", {}).get("EXPIRED", 0),
                     r["final_stock"], r.get("drain_seconds"), f"{r['sql_pass_rate']}%", _status(r)])
    lines = _table(["Tỉ lệ thanh toán", "N", "Giữ chỗ OK", "Đã thanh toán", "Bỏ thanh toán", "EXPIRED trong DB",
                    "Tồn cuối", "Thời gian giải phóng (s)", "SQL pass", "Kết quả"], rows)
    lines += ["", "**Phân tích**", ""]
    for r in subset:
        pay = r["summary"].get("payment", {})
        expected_final = r["spec"]["stock"] - pay.get("paid_200", 0)
        expired = r.get("order_status_counts", {}).get("EXPIRED", 0)
        ok = r["final_stock"] == expected_final and expired == pay.get("abandoned", 0) + pay.get("pay_409", 0)
        lines.append(f"- {r['spec']['run_id']}: tồn cuối = S - đã thanh toán = {r['spec']['stock']} - "
                     f"{pay.get('paid_200', 0)} = {expected_final}; thực tế {r['final_stock']}; "
                     f"{expired} đơn EXPIRED ↔ {pay.get('abandoned', 0)} đơn bỏ thanh toán "
                     f"→ {'khớp' if ok else 'KHÔNG khớp'}.")
    lines.append(f"- TTL giữ chỗ cấu hình {RESERVATION_TTL_SECONDS}s, job quét mỗi {RESERVATION_JOB_INTERVAL_MS} ms.")
    return lines


def _e3_lines(subset: list[dict[str, Any]]) -> list[str]:
    rows = []
    for r in subset:
        s = r["summary"]
        d = s["duplicates"]
        c = s["conflict_409"]
        rows.append(["control" if r["spec"]["control"] else "có khóa", r["spec"]["users"], d["logical_orders"],
                     d["sends_total"], d["parallel_users"], s["created_201"], d["replayed_201"], c["in_progress"],
                     c["out_of_stock"], s["distinct_orders"], r["orders_on_product"], r["final_stock"],
                     f"{r['sql_pass_rate']}%", _status(r)])
    lines = _table(["Chế độ", "N", "Đơn logic", "Tổng lần gửi", "User gửi song song", "201", "Replay", "409 đang xử lý",
                    "409 hết hàng", "order_id khác nhau", "Đơn trong DB", "Tồn cuối", "SQL pass", "Kết quả"], rows)
    lines += ["", "**Phân tích**", ""]
    for r in subset:
        d = r["summary"]["duplicates"]
        if r["spec"]["control"]:
            lines.append(f"- Control (không khóa): {d['sends_total']} lần gửi của {d['logical_orders']} đơn logic tạo "
                         f"**{r['orders_on_product']}** đơn trong DB, tồn cuối {r['final_stock']} → không có Idempotency-Key "
                         f"thì bản sao bị tính như đơn mới (O2/D4 phát hiện được).")
        else:
            lines.append(f"- {r['spec']['run_id']}: {d['sends_total']} lần gửi → {r['orders_on_product']} đơn trong DB "
                         f"(đơn logic {d['logical_orders']}, thành công kỳ vọng {r['spec']['expected_fulfilled']}); "
                         f"{d['replayed_201']} response replay, {r['summary']['conflict_409']['in_progress']} lần 409 đang xử lý.")
    return lines


def results_to_json(results: list[dict[str, Any]]) -> str:
    return json.dumps(results, indent=2, ensure_ascii=False, default=str)


def spec_dict(spec: RunSpec) -> dict[str, Any]:
    data = asdict(spec)
    data["expected_fulfilled"] = spec.expected_fulfilled
    return data
