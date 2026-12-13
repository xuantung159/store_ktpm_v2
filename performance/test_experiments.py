"""Offline tests for Task 2.5 (performance/experiments.py). Run: python3 -m unittest performance.test_experiments

The SQL invariants are exercised on SQLite (portable subset + dialect placeholder) with a correct data set
(all must pass) and with injected faults (the matching invariant must fail), so a green run proves the
queries can both accept good data and detect bad data.
"""

from __future__ import annotations

import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

try:
    from performance import experiments as exp
except ImportError:  # pragma: no cover
    import experiments as exp

SCHEMA = """
CREATE TABLE products (id INTEGER PRIMARY KEY, stock_quantity INT NOT NULL);
CREATE TABLE orders (id INTEGER PRIMARY KEY, user_id INT NOT NULL, status TEXT NOT NULL);
CREATE TABLE order_items (id INTEGER PRIMARY KEY AUTOINCREMENT, order_id INT NOT NULL, product_id INT NOT NULL, quantity INT NOT NULL);
CREATE TABLE inventory_movements (id INTEGER PRIMARY KEY AUTOINCREMENT, product_id INT NOT NULL, order_id INT,
  movement_type TEXT NOT NULL, quantity_change INT NOT NULL, stock_before INT NOT NULL, stock_after INT NOT NULL);
CREATE TABLE inventory_reservations (id INTEGER PRIMARY KEY AUTOINCREMENT, order_id INT NOT NULL, product_id INT NOT NULL,
  quantity INT NOT NULL, status TEXT NOT NULL, expires_at TEXT NOT NULL);
CREATE TABLE idempotency_keys (id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INT NOT NULL, idempotency_key TEXT NOT NULL,
  status TEXT NOT NULL, response_body TEXT);
"""
P, S = 7, 5


def make_db(*, reservation: bool, keys: bool) -> sqlite3.Connection:
    """Stock S=5: orders 1,2 live (qty 1), order 3 EXPIRED (reversed), order 4 CONFIRMED -> stock = 5-3 = 2."""
    db = sqlite3.connect(":memory:")
    db.executescript(SCHEMA)
    db.execute("INSERT INTO products VALUES (?, ?)", (P, 2))
    db.execute("INSERT INTO inventory_movements (product_id, order_id, movement_type, quantity_change, stock_before, stock_after) "
               "VALUES (?, NULL, 'OPENING_BALANCE', ?, 0, ?)", (P, S, S))
    stock = S
    for order_id, user_id, status in ((1, 11, "PENDING_PAYMENT"), (2, 12, "PENDING_PAYMENT"), (3, 13, "EXPIRED"), (4, 14, "CONFIRMED")):
        db.execute("INSERT INTO orders VALUES (?,?,?)", (order_id, user_id, status))
        db.execute("INSERT INTO order_items (order_id, product_id, quantity) VALUES (?,?,1)", (order_id, P))
        db.execute("INSERT INTO inventory_movements (product_id, order_id, movement_type, quantity_change, stock_before, stock_after) "
                   "VALUES (?,?, 'SALE', -1, ?, ?)", (P, order_id, stock, stock - 1))
        stock -= 1
        if status == "EXPIRED":
            db.execute("INSERT INTO inventory_movements (product_id, order_id, movement_type, quantity_change, stock_before, stock_after) "
                       "VALUES (?,?, 'SALE_REVERSAL', 1, ?, ?)", (P, order_id, stock, stock + 1))
            stock += 1
        if reservation:
            res_status = {"PENDING_PAYMENT": "ACTIVE", "EXPIRED": "RELEASED", "CONFIRMED": "CONSUMED"}[status]
            db.execute("INSERT INTO inventory_reservations (order_id, product_id, quantity, status, expires_at) VALUES (?,?,1,?, '2999-01-01 00:00:00')",
                       (order_id, P, res_status))
        if keys:
            db.execute("INSERT INTO idempotency_keys (user_id, idempotency_key, status, response_body) VALUES (?,?, 'COMPLETED', ?)",
                       (user_id, f"k{order_id}", json.dumps({"id": order_id})))
    assert stock == 2
    return db


def spec(**kw) -> exp.RunSpec:
    base = dict(run_id="t", experiment="e1", title="t", scenario="hotspot", users=10, stock=S)
    base.update(kw)
    return exp.RunSpec(**base)


def evaluate(db, run_spec):
    return {r["id"]: r for r in exp.evaluate_invariants(lambda sql: db.execute(sql).fetchone()[0], run_spec, P, dialect="sqlite")}


class PlanTests(unittest.TestCase):
    def test_plan_has_expected_runs_and_groups_by_config(self):
        runs = exp.plan_runs(["e1", "e2", "e3"])
        self.assertEqual(len(runs), 9 + 6 + 4)
        self.assertEqual(len({r.run_id for r in runs}), len(runs))
        signatures = [r.config_signature() for r in runs]
        # contiguous groups => the runner restarts the API once per configuration
        changes = sum(1 for a, b in zip(signatures, signatures[1:]) if a != b)
        self.assertEqual(changes + 1, len(set(signatures)))
        self.assertEqual(len(set(signatures)), 5)
        self.assertEqual(sorted({r.users for r in runs if r.experiment == "e1"}), [50, 100, 200])
        self.assertTrue(all(r.stock == 100 for r in runs))

    def test_e2_has_abandon_variant_and_env(self):
        e2 = exp.plan_runs(["e2"])
        self.assertEqual({r.pay_ratio for r in e2}, {1.0, 0.5})
        self.assertEqual(e2[0].api_env()["RESERVATION_ENABLED"], "true")
        self.assertEqual(e2[0].api_env()["RATE_LIMIT_ENABLED"], "false")
        self.assertEqual(e2[0].locust_env()["LOAD_SCENARIO"], "hotspot")

    def test_e3_has_control_without_key(self):
        e3 = exp.plan_runs(["e3"])
        control = [r for r in e3 if r.control]
        self.assertEqual(len(control), 1)
        self.assertEqual(control[0].locust_env()["LOAD_DUP_USE_KEY"], "0")
        self.assertEqual(control[0].api_env()["IDEMPOTENCY_ENABLED"], "false")

    def test_unknown_experiment_rejected(self):
        with self.assertRaises(ValueError):
            exp.plan_runs(["e9"])


class InvariantTests(unittest.TestCase):
    def test_sql_templates_render_without_leftover_placeholders(self):
        for dialect in exp.DIALECTS:
            for inv in exp.INVARIANTS:
                sql = exp.render_sql(inv, product_id=P, stock=S, dialect=dialect)
                self.assertNotIn("{", sql, inv.id)

    def test_clean_data_passes_everything(self):
        db = make_db(reservation=True, keys=True)
        results = evaluate(db, spec(reservation=True, scenario="duplicate", experiment="e3", idempotency=True))
        failed = [k for k, v in results.items() if not v["passed"]]
        # O2: users 11..14 have one order each; all invariants pass
        self.assertEqual(failed, [])
        self.assertEqual(set(results), {i.id for i in exp.INVARIANTS})

    def test_inapplicable_groups_are_skipped(self):
        db = make_db(reservation=False, keys=False)
        results = evaluate(db, spec())
        self.assertFalse(any(k.startswith(("R", "D")) for k in results))

    def test_oversell_detected(self):
        db = make_db(reservation=False, keys=False)
        db.execute("UPDATE products SET stock_quantity = -1")
        results = evaluate(db, spec())
        for key in ("S1", "S3", "L1"):
            self.assertFalse(results[key]["passed"], key)

    def test_lost_update_detected(self):
        db = make_db(reservation=False, keys=False)
        db.execute("UPDATE products SET stock_quantity = 3")   # stock not decremented by one order
        results = evaluate(db, spec())
        self.assertFalse(results["S3"]["passed"])
        self.assertFalse(results["L1"]["passed"])

    def test_double_reversal_detected(self):
        db = make_db(reservation=True, keys=False)
        db.execute("INSERT INTO inventory_movements (product_id, order_id, movement_type, quantity_change, stock_before, stock_after) "
                   "VALUES (?,3,'SALE_REVERSAL',1,2,3)", (P,))
        results = evaluate(db, spec(reservation=True))
        self.assertFalse(results["L4"]["passed"])

    def test_stale_active_reservation_detected(self):
        db = make_db(reservation=True, keys=False)
        db.execute("UPDATE inventory_reservations SET expires_at='2000-01-01 00:00:00' WHERE order_id=1")
        results = evaluate(db, spec(reservation=True))
        self.assertFalse(results["R2"]["passed"])

    def test_reservation_state_mismatch_detected(self):
        db = make_db(reservation=True, keys=False)
        db.execute("UPDATE inventory_reservations SET status='ACTIVE' WHERE order_id=3")   # EXPIRED order still ACTIVE
        results = evaluate(db, spec(reservation=True))
        self.assertFalse(results["R1"]["passed"])

    def test_duplicate_order_per_user_detected(self):
        db = make_db(reservation=False, keys=True)
        db.execute("UPDATE orders SET user_id = 11 WHERE id = 2")
        results = evaluate(db, spec(scenario="duplicate", experiment="e3", idempotency=True))
        self.assertFalse(results["O2"]["passed"])

    def test_idempotency_key_integrity_detected(self):
        db = make_db(reservation=False, keys=True)
        db.execute("UPDATE idempotency_keys SET response_body = '{\"id\": 1}' WHERE idempotency_key = 'k2'")  # two keys -> order 1
        db.execute("INSERT INTO idempotency_keys (user_id, idempotency_key, status) VALUES (11,'stuck','PROCESSING')")
        results = evaluate(db, spec(scenario="duplicate", experiment="e3", idempotency=True))
        for key in ("D1", "D3", "D4"):
            self.assertFalse(results[key]["passed"], key)

    def test_control_expects_duplicates_to_be_detected(self):
        db = make_db(reservation=False, keys=False)      # no idempotency rows at all, like feature off
        db.execute("UPDATE orders SET user_id = 11 WHERE id = 2")
        results = evaluate(db, spec(scenario="duplicate", experiment="e3", idempotency=False, use_key=False, control=True))
        self.assertTrue(results["O2"]["expected_violation"])
        self.assertTrue(results["O2"]["passed"])           # violation > 0 => the control did its job
        self.assertTrue(results["D4"]["passed"])
        self.assertTrue(results["S3"]["passed"])           # safety invariants still hold without keys


class AnalysisTests(unittest.TestCase):
    def hotspot_records(self):
        rows = []
        for i in range(10):
            rows.append({"kind": "order", "email": f"u{i}", "status": 201 if i < 5 else 409, "latency_ms": 10 + i,
                         "order_id": 100 + i if i < 5 else None, "code": None if i < 5 else "BUSINESS_CONFLICT",
                         "message": "" if i < 5 else "Không đủ tồn kho cho sản phẩm: x", "t": 1000 + i * 0.01})
        rows += [{"kind": "pay_decision", "email": "u0", "pays": True}, {"kind": "pay_decision", "email": "u1", "pays": False},
                 {"kind": "pay", "email": "u0", "status": 200}]
        return rows

    def test_hotspot_summary_and_checks(self):
        s = exp.summarize_attempts(spec(), self.hotspot_records())
        self.assertEqual(s["created_201"], 5)
        self.assertEqual(s["conflict_409"]["out_of_stock"], 5)
        self.assertEqual(s["payment"], {"decided_to_pay": 1, "abandoned": 1, "paid_200": 1, "pay_409": 0, "pay_other": 0})
        checks = exp.client_checks(spec(), s, db_orders_on_product=5)
        self.assertTrue(all(c["passed"] for c in checks))
        bad = exp.client_checks(spec(), s, db_orders_on_product=6)
        self.assertFalse(bad[1]["passed"])

    def test_5xx_fails_client_check(self):
        rows = self.hotspot_records() + [{"kind": "order", "email": "x", "status": 500, "latency_ms": 5}]
        s = exp.summarize_attempts(spec(), rows)
        self.assertEqual(s["other_status"], {"500": 1})
        self.assertFalse(exp.client_checks(spec(), s, 5)[0]["passed"])

    def test_duplicate_summary_detects_replay_and_multi_ids(self):
        dspec = spec(scenario="duplicate", experiment="e3", idempotency=True)
        rows = [{"kind": "plan", "email": "a", "sends": 3, "parallel": True},
                {"kind": "dup_parallel", "email": "a", "status": 201, "order_id": 1, "replayed": False, "latency_ms": 5},
                {"kind": "dup_parallel", "email": "a", "status": 201, "order_id": 1, "replayed": True, "latency_ms": 5},
                {"kind": "dup_parallel", "email": "a", "status": 409, "code": "IDEMPOTENCY_IN_PROGRESS", "latency_ms": 5}]
        s = exp.summarize_attempts(dspec, rows)
        self.assertEqual(s["duplicates"]["replayed_201"], 1)
        self.assertEqual(s["conflict_409"]["in_progress"], 1)
        self.assertTrue(all(c["passed"] for c in exp.client_checks(dspec, s, 1)))
        rows.append({"kind": "dup_sequential", "email": "a", "status": 201, "order_id": 2, "replayed": False, "latency_ms": 5})
        s = exp.summarize_attempts(dspec, rows)
        self.assertEqual(s["duplicates"]["users_with_multiple_order_ids"], 1)
        self.assertFalse(all(c["passed"] for c in exp.client_checks(dspec, s, 2)))

    def test_percentile(self):
        self.assertEqual(exp.percentile([1, 2, 3, 4, 5], 50), 3)
        self.assertEqual(exp.percentile([], 95), 0.0)

    def test_load_records_and_report_render(self):
        run_spec = spec(experiment="e1", run_id="e1-pessimistic-n10", strategy="pessimistic")
        summary = exp.summarize_attempts(run_spec, self.hotspot_records())
        invariants = exp.evaluate_invariants(lambda sql: 0, run_spec, P, dialect="sqlite")
        checks = exp.client_checks(run_spec, summary, 5)
        result = {"spec": exp.spec_dict(run_spec), "summary": summary, "invariants": invariants, "checks": checks,
                  "sql_pass_rate": exp.sql_pass_rate(invariants), "passed": exp.run_passed(invariants, checks),
                  "final_stock": 0, "orders_on_product": 5, "order_status_counts": {}, "drain_seconds": None}
        report = exp.build_experiment_report([result, {"spec": exp.spec_dict(spec(run_id="x")), "error": "boom",
                                                       "invariants": [], "checks": [], "passed": False}])
        self.assertIn("E1 - Hotspot", report)
        self.assertIn("100.0%", report)
        self.assertIn("LỖI HẠ TẦNG", report)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "a.jsonl"
            path.write_text("\n".join(json.dumps(r) for r in self.hotspot_records()) + "\n", encoding="utf-8")
            self.assertEqual(len(exp.load_records(path)), len(self.hotspot_records()))
            self.assertEqual(exp.load_records(Path(tmp) / "missing.jsonl"), [])


if __name__ == "__main__":
    unittest.main()
