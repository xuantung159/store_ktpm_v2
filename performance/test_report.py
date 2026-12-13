"""Offline checks for Phase 1 & Phase 2 Kaggle load-test runner, dataset seeder, and report builder."""

import ast
import csv
import json
import tempfile
import unittest
from pathlib import Path

from performance.kaggle_dataset import generate_seed_sql, resolve_preset
from performance.kaggle_run import expected_flyway_versions, resolve_profile
from performance.report import (
    build_report,
    parse_prometheus_text,
    summarize_prometheus_delta,
)


REPO = Path(__file__).resolve().parent.parent


def _write_stats_csv(path: Path, rows: list[dict]):
    fieldnames = ["Name", "Request Count", "Failure Count", "Requests/s", "50%", "95%", "99%"]
    with path.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=fieldnames)
        writer.writeheader()
        writer.writerows(rows)


class ReportTest(unittest.TestCase):
    def test_reads_aggregate_and_writes_summary(self):
        with tempfile.TemporaryDirectory() as directory:
            run_dir = Path(directory)
            metadata = {
                "started_at_utc": "2026-09-24T00:00:00+00:00",
                "git_commit": "example-sha",
                "environment": "test fixture",
                "cpu_count": 4,
                "memory_gb": 30,
                "java_version": "21",
                "mysql_version": "8.4",
                "locust_version": "2.32.1",
                "phases": {"smoke": {"users": 5, "duration_seconds": 60, "exit_code": 0}},
            }
            (run_dir / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
            _write_stats_csv(
                run_dir / "smoke_stats.csv",
                [{
                    "Name": "Aggregated",
                    "Request Count": 100,
                    "Failure Count": 1,
                    "Requests/s": 10,
                    "50%": 20,
                    "95%": 50,
                    "99%": 90,
                }],
            )
            result = build_report(run_dir)
            self.assertEqual(result[0]["failure_percent"], 1)
            self.assertEqual(result[0]["p95_ms"], 50)
            self.assertTrue((run_dir / "summary.csv").is_file())
            report = (run_dir / "REPORT.md").read_text(encoding="utf-8")
            self.assertIn("example-sha", report)
            self.assertIn("Chưa có api.log", report)
            self.assertNotIn("Nhận xét cần hoàn thiện", report)
            (run_dir / "api.log").write_text(
                "INFO started\nERROR database failed\nTestException: fixture\n",
                encoding="utf-8",
            )
            build_report(run_dir)
            self.assertIn("2 dòng có mẫu ERROR/Exception", (run_dir / "REPORT.md").read_text(encoding="utf-8"))

    def test_declared_phase_without_csv_is_not_silently_omitted(self):
        with tempfile.TemporaryDirectory() as directory:
            run_dir = Path(directory)
            (run_dir / "metadata.json").write_text(
                json.dumps({"phases": {"smoke": {"users": 5, "duration_seconds": 60}}}),
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "without its Locust CSV"):
                build_report(run_dir)

    def test_phase2_full_report_with_cache_ab_prometheus_and_integrity(self):
        with tempfile.TemporaryDirectory() as directory:
            run_dir = Path(directory)
            prom_before = "\n".join([
                'store_cache_requests_total{cache="product_list",outcome="hit"} 10.0',
                'store_cache_requests_total{cache="product_list",outcome="miss"} 5.0',
                'store_cache_requests_total{cache="product_detail",outcome="hit"} 20.0',
                'store_cache_requests_total{cache="product_detail",outcome="miss"} 5.0',
                'store_cache_evictions_total{outcome="success"} 2.0',
                'store_orders_placed_total 1.0',
                'store_orders_revenue_vnd_total 500000.0',
                'resilience4j_circuitbreaker_state{name="productCache",state="closed"} 1.0',
                'resilience4j_circuitbreaker_state{name="database",state="closed"} 1.0',
                'resilience4j_circuitbreaker_not_permitted_calls_total{name="productCache"} 0.0',
                'resilience4j_circuitbreaker_not_permitted_calls_total{name="database"} 0.0',
            ])
            prom_after = "\n".join([
                'store_cache_requests_total{cache="product_list",outcome="hit"} 410.0',
                'store_cache_requests_total{cache="product_list",outcome="miss"} 105.0',
                'store_cache_requests_total{cache="product_detail",outcome="hit"} 220.0',
                'store_cache_requests_total{cache="product_detail",outcome="miss"} 55.0',
                'store_cache_evictions_total{outcome="success"} 52.0',
                'store_orders_placed_total 51.0',
                'store_orders_revenue_vnd_total 25500000.0',
                'resilience4j_circuitbreaker_state{name="productCache",state="closed"} 1.0',
                'resilience4j_circuitbreaker_state{name="database",state="closed"} 1.0',
                'resilience4j_circuitbreaker_not_permitted_calls_total{name="productCache"} 0.0',
                'resilience4j_circuitbreaker_not_permitted_calls_total{name="database"} 0.0',
                'hikaricp_connections_active{pool="HikariPool-1"} 4.0',
                'hikaricp_connections_pending{pool="HikariPool-1"} 0.0',
                'hikaricp_connections_max{pool="HikariPool-1"} 40.0',
                'jvm_memory_used_bytes{area="heap",id="G1 Eden Space"} 268435456.0',
            ])
            metrics_delta = summarize_prometheus_delta(prom_before, prom_after)
            self.assertEqual(metrics_delta["cache"]["product_list"]["hit"], 400)
            self.assertEqual(metrics_delta["cache"]["product_list"]["miss"], 100)
            self.assertEqual(metrics_delta["cache"]["product_list"]["hit_rate_percent"], 80.0)
            self.assertEqual(metrics_delta["business"]["orders_placed"], 50)
            self.assertEqual(metrics_delta["circuit_breakers"]["productCache"]["state"], "CLOSED")
            self.assertEqual(metrics_delta["jvm_heap_used_mb"], 256.0)

            metadata = {
                "started_at_utc": "2026-12-12T04:00:00+00:00",
                "git_commit": "abcdef1234567890",
                "environment": "Kaggle CPU Notebook",
                "cpu_count": 4,
                "memory_gb": 31.35,
                "java_version": "openjdk 21",
                "mysql_version": "8.0.46",
                "redis_version": "Redis server v=7.0.15",
                "locust_version": "locust 2.32.1",
                "load_profile": "phase2",
                "workload": "phase2",
                "http_client": "fast",
                "product_cache_enabled": True,
                "tuning": {
                    "jvm_opts": "-Xms1g -Xmx4g -XX:+UseG1GC",
                    "hikari_max_pool": 40,
                    "tomcat_max_threads": 200,
                    "mysql_buffer_pool": "2G",
                },
                "dataset": {
                    "preset": "large",
                    "seed_duration_seconds": 5.4,
                    "inserted_rows": {
                        "users": 2200,
                        "products": 20200,
                        "active_products": 19200,
                        "inactive_products": 1000,
                        "orders": 30000,
                        "order_items": 46500,
                        "inventory_movements": 68000,
                        "total": 166900,
                    },
                },
                "phases": {
                    "main": {
                        "users": 60,
                        "duration_seconds": 240,
                        "exit_code": 0,
                        "metrics": metrics_delta,
                        "resources": {
                            "api": {"peak_rss_mb": 612.5, "avg_cpu_percent": 145.0},
                            "mysql": {"peak_rss_mb": 980.0, "avg_cpu_percent": 68.0},
                            "redis": {"peak_rss_mb": 42.3, "avg_cpu_percent": 9.5},
                        },
                    },
                    "cache_off_main": {
                        "users": 60,
                        "duration_seconds": 240,
                        "exit_code": 0,
                    },
                },
                "integrity_audit": {
                    "passed": True,
                    "negative_stock_products": 0,
                    "invalid_movement_equations": 0,
                    "stock_ledger_mismatches": 0,
                    "orders_without_items": 0,
                    "final_table_counts": {"products": 20202, "orders": 30050},
                },
            }
            (run_dir / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
            _write_stats_csv(
                run_dir / "main_stats.csv",
                [
                    {"Name": "GET /api/products", "Request Count": 7000, "Failure Count": 0, "Requests/s": 29.1, "50%": 5, "95%": 15, "99%": 28},
                    {"Name": "GET /api/products/search", "Request Count": 3000, "Failure Count": 0, "Requests/s": 12.5, "50%": 6, "95%": 18, "99%": 35},
                    {"Name": "Aggregated", "Request Count": 10000, "Failure Count": 0, "Requests/s": 41.6, "50%": 6, "95%": 17, "99%": 32},
                ],
            )
            _write_stats_csv(
                run_dir / "cache_off_main_stats.csv",
                [
                    {"Name": "GET /api/products", "Request Count": 3500, "Failure Count": 0, "Requests/s": 14.5, "50%": 45, "95%": 120, "99%": 190},
                    {"Name": "Aggregated", "Request Count": 5000, "Failure Count": 0, "Requests/s": 20.8, "50%": 48, "95%": 135, "99%": 210},
                ],
            )

            results = build_report(run_dir)
            self.assertEqual([r["phase"] for r in results], ["main", "cache_off_main"])
            self.assertTrue((run_dir / "endpoints_summary.csv").is_file())
            report_text = (run_dir / "REPORT.md").read_text(encoding="utf-8")
            self.assertIn("Quy mô dữ liệu lớn", report_text)
            self.assertIn("Chi tiết theo endpoint", report_text)
            self.assertIn("Đối chiếu A/B Redis Cache", report_text)
            self.assertIn("Giám sát Prometheus, Redis Cache & Circuit Breaker", report_text)
            self.assertIn("Tài nguyên tiến trình", report_text)
            self.assertIn("Kiểm toán toàn vẹn dữ liệu sau tải (PASS)", report_text)


class DatasetAndRunnerTest(unittest.TestCase):
    def test_expected_flyway_versions_matches_migrations(self):
        self.assertEqual(expected_flyway_versions(REPO), "1,2,3,4,5,6")

    def test_profiles_include_phase2_and_phase1(self):
        p2 = resolve_profile("phase2")
        self.assertEqual([name for name, _, _, _ in p2], ["smoke", "baseline", "main", "high", "stress"])
        self.assertEqual(p2[-1][1], 200)
        p1 = resolve_profile("phase1")
        self.assertEqual([users for _, users, _, _ in p1], [5, 10, 30, 60])
        with self.assertRaises(ValueError):
            resolve_profile("invalid_profile")

    def test_generate_seed_sql_mysql_and_h2(self):
        preset = resolve_preset("tiny")
        fake_bcrypt = "$2a$10$abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ12"
        with tempfile.TemporaryDirectory() as tmp:
            mysql_sql = Path(tmp) / "seed_mysql.sql"
            manifest = generate_seed_sql(
                mysql_sql,
                preset=preset,
                bcrypt_hash=fake_bcrypt,
                load_users=12,
                dialect="mysql",
                batch_size=25,
            )
            self.assertEqual(manifest["inserted_rows"]["users"], 32)
            self.assertEqual(manifest["inserted_rows"]["products"], 112)
            self.assertEqual(manifest["inserted_rows"]["orders"], 100)
            self.assertEqual(len(manifest["load_users"]), 12)
            self.assertEqual(len(manifest["hotspot_product_ids"]), 5)
            content = mysql_sql.read_text(encoding="utf-8")
            self.assertIn("SET foreign_key_checks=0;", content)
            self.assertIn("ALTER TABLE products AUTO_INCREMENT =", content)
            self.assertIn("COMMIT;", content)

            h2_sql = Path(tmp) / "seed_h2.sql"
            h2_manifest = generate_seed_sql(
                h2_sql,
                preset=preset,
                bcrypt_hash=fake_bcrypt,
                load_users=5,
                dialect="h2",
            )
            h2_content = h2_sql.read_text(encoding="utf-8")
            self.assertIn("ALTER TABLE products ALTER COLUMN id RESTART WITH", h2_content)
            self.assertGreater(h2_manifest["inserted_rows"]["inventory_movements"], 100)

    def test_prometheus_parser_handles_escaped_labels_and_comments(self):
        raw = '# HELP metric desc\n# TYPE metric counter\nstore_test_total{a="1",b="two"} 42.5\n'
        parsed = parse_prometheus_text(raw)
        self.assertEqual(len(parsed), 1)
        self.assertEqual(parsed[0], ("store_test_total", {"a": "1", "b": "two"}, 42.5))

    def test_notebook_and_locustfile_valid(self):
        nb = json.loads((REPO / "performance/kaggle_load_test.ipynb").read_text(encoding="utf-8"))
        joined = "\n".join("".join(cell.get("source", [])) for cell in nb["cells"])
        self.assertIn("xuantung159/store_ktpm_v2.git", joined)
        self.assertIn("LOAD_DATASET_SCALE", joined)
        self.assertIn("LOAD_COMPARE_CACHE", joined)

        locust_src = (REPO / "performance/locustfile.py").read_text(encoding="utf-8")
        ast.parse(locust_src)
        self.assertIn("FastHttpUser", locust_src)
        self.assertIn("/api/products/search", locust_src)
        self.assertIn("/api/cart/checkout", locust_src)


if __name__ == "__main__":
    unittest.main()
