"""Unit tests for performance/kaggle_phase2 (config, runner helpers, report, notebook)."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent.parent
if str(REPO) not in sys.path:
    sys.path.insert(0, str(REPO))

from performance.kaggle_phase2.config import (
    Phase2FeatureFlags,
    RuntimeTuning,
    build_api_env,
    render_mysql_config,
    render_nginx_config,
    resolve_instance_ports,
    resolve_locust_processes,
    resolve_profile,
)
from performance.kaggle_phase2.report import (
    aggregate_cluster_prometheus,
    build_report,
    compare_scaling_runs,
    summarize_prometheus_delta,
    summarize_redis_delta,
)
from performance.kaggle_phase2.runner import expected_flyway_versions, parse_args

SAMPLE_PROM_BEFORE = """
# TYPE store_cache_requests_total counter
store_cache_requests_total{cache="product_list",outcome="hit"} 10.0
store_cache_requests_total{cache="product_list",outcome="miss"} 5.0
store_cache_requests_total{cache="product_detail",outcome="hit"} 20.0
store_cache_requests_total{cache="product_detail",outcome="miss"} 4.0
store_cache_evictions_total{outcome="success"} 1.0
resilience4j_circuitbreaker_state{name="productCache",state="closed"} 1.0
resilience4j_circuitbreaker_state{name="database",state="closed"} 1.0
resilience4j_circuitbreaker_not_permitted_calls_total{name="productCache"} 0.0
resilience4j_circuitbreaker_not_permitted_calls_total{name="database"} 0.0
http_server_requests_seconds_count{outcome="SUCCESS",status="200",uri="/api/products"} 100.0
http_server_requests_seconds_count{outcome="CLIENT_ERROR",status="429",uri="/api/auth/login"} 0.0
http_server_requests_seconds_count{outcome="SERVER_ERROR",status="503",uri="/api/orders"} 0.0
store_orders_placed_total 5.0
store_orders_revenue_vnd_total 1000000.0
store_auth_login_attempts_total{outcome="success"} 10.0
hikaricp_connections_active 2.0
hikaricp_connections_pending 0.0
hikaricp_connections_max 20.0
jvm_memory_used_bytes{area="heap",id="G1 Eden Space"} 104857600.0
"""

SAMPLE_PROM_AFTER = """
store_cache_requests_total{cache="product_list",outcome="hit"} 90.0
store_cache_requests_total{cache="product_list",outcome="miss"} 25.0
store_cache_requests_total{cache="product_detail",outcome="hit"} 100.0
store_cache_requests_total{cache="product_detail",outcome="miss"} 24.0
store_cache_evictions_total{outcome="success"} 6.0
resilience4j_circuitbreaker_state{name="productCache",state="closed"} 1.0
resilience4j_circuitbreaker_state{name="database",state="closed"} 1.0
resilience4j_circuitbreaker_not_permitted_calls_total{name="productCache"} 0.0
resilience4j_circuitbreaker_not_permitted_calls_total{name="database"} 2.0
http_server_requests_seconds_count{outcome="SUCCESS",status="200",uri="/api/products"} 600.0
http_server_requests_seconds_count{outcome="CLIENT_ERROR",status="429",uri="/api/auth/login"} 3.0
http_server_requests_seconds_count{outcome="SERVER_ERROR",status="503",uri="/api/orders"} 2.0
store_orders_placed_total 45.0
store_orders_revenue_vnd_total 9500000.0
store_auth_login_attempts_total{outcome="success"} 50.0
hikaricp_connections_active 8.0
hikaricp_connections_pending 1.0
hikaricp_connections_max 20.0
jvm_memory_used_bytes{area="heap",id="G1 Eden Space"} 268435456.0
"""

SAMPLE_STATS_CSV = (
    "Type,Name,Request Count,Failure Count,Median Response Time,Average Response Time,"
    "Min Response Time,Max Response Time,Average Content Size,Requests/s,Failures/s,"
    "50%,66%,75%,80%,90%,95%,98%,99%,99.9%,99.99%,100%\n"
    "GET,GET /api/products,500,0,12,15,2,90,4096,25.0,0.0,12,14,16,18,22,28,35,42,60,80,90\n"
    "POST,POST /api/orders,50,1,30,35,10,120,512,2.5,0.05,30,34,38,42,50,65,80,95,110,115,120\n"
    ",Aggregated,550,1,14,17,2,120,3770,27.5,0.05,14,16,18,20,25,35,50,70,100,115,120\n"
)


class ConfigTests(unittest.TestCase):
    def test_single_instance_defaults_enable_phase2_optimizations(self):
        flags = Phase2FeatureFlags.from_env(instances=1, env={})
        self.assertTrue(flags.product_cache_enabled)
        self.assertEqual(flags.product_cache_invalidation_mode, "selective")
        self.assertTrue(flags.auth_user_cache_enabled)
        self.assertEqual(flags.order_search_mode, "batch")
        self.assertEqual(flags.product_search_mode, "fulltext")
        self.assertTrue(flags.idempotency_enabled)
        self.assertFalse(flags.reservation_enabled)
        self.assertFalse(flags.rate_limit_enabled)
        self.assertEqual(flags.rate_limit_backend, "memory")
        self.assertEqual(flags.login_attempt_backend, "memory")
        self.assertEqual(flags.token_blacklist_backend, "memory")

    def test_multi_instance_defaults_switch_security_backends_to_redis(self):
        flags = Phase2FeatureFlags.from_env(instances=2, env={})
        self.assertEqual(flags.rate_limit_backend, "redis")
        self.assertEqual(flags.login_attempt_backend, "redis")
        self.assertEqual(flags.token_blacklist_backend, "redis")
        self.assertTrue(flags.rate_limit_trust_forwarded_for)
        self.assertFalse(flags.rate_limit_enabled)

    def test_invalid_flag_raises(self):
        with self.assertRaises(ValueError):
            Phase2FeatureFlags.from_env(instances=1, env={"ORDER_SEARCH_MODE": "bogus"})
        with self.assertRaises(ValueError):
            Phase2FeatureFlags.from_env(instances=1, env={"PRODUCT_SEARCH_MODE": "regex"})
        with self.assertRaises(ValueError):
            Phase2FeatureFlags.from_env(instances=1, env={"INVENTORY_STRATEGY": "magic"})

    def test_build_api_env_leader_vs_follower(self):
        flags = Phase2FeatureFlags.from_env(instances=2, env={})
        tuning = RuntimeTuning.from_env(instances=2, env={}).for_instance(2)
        leader = build_api_env(
            base_env={},
            port=8081,
            database_password="pw",
            admin_email="a@b.c",
            admin_password="pw2",
            jwt_secret="sec",
            flags=flags,
            tuning=tuning,
            is_leader=True,
            flyway_enabled=True,
        )
        follower = build_api_env(
            base_env={},
            port=8082,
            database_password="pw",
            admin_email="a@b.c",
            admin_password="pw2",
            jwt_secret="sec",
            flags=flags,
            tuning=tuning,
            is_leader=False,
            flyway_enabled=False,
        )
        self.assertEqual(leader["APP_SCHEDULING_ENABLED"], "true")
        self.assertEqual(leader["SPRING_FLYWAY_ENABLED"], "true")
        self.assertEqual(follower["APP_SCHEDULING_ENABLED"], "false")
        self.assertEqual(follower["SPRING_FLYWAY_ENABLED"], "false")
        self.assertEqual(leader["ORDER_SEARCH_MODE"], "batch")
        self.assertEqual(leader["AUTH_USER_CACHE_ENABLED"], "true")
        self.assertEqual(leader["PRODUCT_CACHE_INVALIDATION_MODE"], "selective")
        self.assertEqual(leader["PRODUCT_SEARCH_MODE"], "fulltext")
        self.assertEqual(leader["TOKEN_BLACKLIST_BACKEND"], "redis")
        self.assertEqual(leader["LOGIN_ATTEMPT_BACKEND"], "redis")
        self.assertEqual(leader["RATE_LIMIT_ENABLED"], "false")
        self.assertEqual(leader["SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"], "20")

    def test_render_mysql_and_nginx_configs(self):
        tuning = RuntimeTuning.from_env(instances=1, env={})
        my_cnf = render_mysql_config(tuning)
        self.assertIn("skip-log-bin", my_cnf)
        self.assertIn("innodb_flush_log_at_trx_commit = 2", my_cnf)
        self.assertIn("innodb_ft_min_token_size = 3", my_cnf)

        nginx_cfg = render_nginx_config([8081, 8082], listen_port=18080)
        self.assertIn("server 127.0.0.1:8081", nginx_cfg)
        self.assertIn("server 127.0.0.1:8082", nginx_cfg)
        self.assertIn("location /actuator", nginx_cfg)
        self.assertIn("return 403;", nginx_cfg)
        self.assertIn("X-Forwarded-For", nginx_cfg)
        self.assertIn("X-Request-Id", nginx_cfg)

    def test_resolve_helpers(self):
        self.assertEqual(resolve_instance_ports(1), [18080])
        self.assertEqual(resolve_instance_ports(3, base_port=8081), [8081, 8082, 8083])
        self.assertEqual(resolve_locust_processes("auto", users=60, cpu_count=4), 1)
        self.assertEqual(resolve_locust_processes("auto", users=120, cpu_count=4), 2)
        self.assertEqual(resolve_locust_processes("3", users=10, cpu_count=4), 3)
        self.assertEqual(len(resolve_profile("phase2")), 5)
        self.assertEqual(len(resolve_profile("phase1")), 4)

    def test_runner_cli_and_flyway_versions(self):
        args = parse_args(["--instances", "2", "--compare-instances", "--verify-rate-limit", "--reuse-jar"])
        self.assertEqual(args.instances, 2)
        self.assertTrue(args.compare_instances)
        self.assertTrue(args.verify_rate_limit)
        self.assertTrue(args.reuse_jar)
        self.assertEqual(expected_flyway_versions(REPO), "1,2,3,4,5,6,7")


class ReportTests(unittest.TestCase):
    def test_prometheus_and_redis_deltas(self):
        delta = summarize_prometheus_delta(SAMPLE_PROM_BEFORE, SAMPLE_PROM_AFTER)
        self.assertEqual(delta["cache"]["product_list"]["hit"], 80)
        self.assertEqual(delta["cache"]["product_list"]["miss"], 20)
        self.assertEqual(delta["cache"]["product_list"]["hit_rate_percent"], 80.0)
        self.assertEqual(delta["http_status"]["status_429"], 3)
        self.assertEqual(delta["http_status"]["status_503"], 2)
        self.assertEqual(delta["circuit_breakers"]["database"]["not_permitted_calls"], 2)
        self.assertEqual(delta["business"]["orders_placed"], 40)

        agg = aggregate_cluster_prometheus([delta, delta])
        self.assertEqual(agg["instances_scraped"], 2)
        self.assertEqual(agg["cache"]["product_list"]["hit"], 160)
        self.assertEqual(agg["http_status"]["status_429"], 6)
        self.assertEqual(agg["http_status"]["status_503"], 4)
        self.assertEqual(agg["business"]["orders_placed"], 80)

        r_before = "# Stats\nkeyspace_hits:100\nkeyspace_misses:20\nevicted_keys:0\ntotal_commands_processed:500\n# Memory\nused_memory:1048576\n"
        r_after = "# Stats\nkeyspace_hits:900\nkeyspace_misses:120\nevicted_keys:1\ntotal_commands_processed:2500\n# Memory\nused_memory:5242880\n"
        r_delta = summarize_redis_delta(r_before, r_after)
        self.assertEqual(r_delta["keyspace_hits"], 800)
        self.assertEqual(r_delta["keyspace_misses"], 100)
        self.assertAlmostEqual(r_delta["hit_rate_percent"], 88.89, places=2)
        self.assertEqual(r_delta["used_memory_mb"], 5.0)

    def test_build_report_end_to_end_and_scaling_compare(self):
        with tempfile.TemporaryDirectory() as tmp:
            run1 = Path(tmp) / "run_single"
            run2 = Path(tmp) / "run_multi"
            for idx, run_dir in enumerate((run1, run2), start=1):
                run_dir.mkdir()
                (run_dir / "main_stats.csv").write_text(SAMPLE_STATS_CSV, encoding="utf-8")
                (run_dir / "api.log").write_text("INFO started cleanly\n", encoding="utf-8")
                meta = {
                    "started_at_utc": "2026-12-14T15:00:00+00:00",
                    "environment": "Kaggle CPU Notebook (Phase 2 Optimized)",
                    "git_commit": "7f3774b",
                    "cpu_count": 4,
                    "memory_gb": 30.0,
                    "java_version": "openjdk 21",
                    "mysql_version": "8.4.0",
                    "redis_version": "Redis 7.4",
                    "locust_version": "locust 2.32.1",
                    "load_profile": "phase2",
                    "workload": "phase2",
                    "http_client": "fast",
                    "locust_processes_setting": "auto",
                    "api_instances": idx,
                    "api_ports": [18080] if idx == 1 else [8081, 8082],
                    "feature_flags": Phase2FeatureFlags.from_env(instances=idx, env={}).to_dict(),
                    "tuning": RuntimeTuning.from_env(instances=idx, env={}).to_dict(),
                    "phases": {
                        "main": {
                            "users": 60,
                            "duration_seconds": 120,
                            "spawn_rate": 15,
                            "locust_processes": 1,
                            "exit_code": 0,
                            "metrics": summarize_prometheus_delta(SAMPLE_PROM_BEFORE, SAMPLE_PROM_AFTER),
                            "redis_stats": {
                                "keyspace_hits": 800,
                                "keyspace_misses": 100,
                                "hit_rate_percent": 88.89,
                                "used_memory_mb": 5.0,
                            },
                            "resources": {
                                "api": {"peak_rss_mb": 420.0, "avg_cpu_percent": 140.0},
                                "mysql": {"peak_rss_mb": 650.0, "avg_cpu_percent": 80.0},
                                "redis": {"peak_rss_mb": 25.0, "avg_cpu_percent": 12.0},
                                "locust": {"peak_rss_mb": 95.0, "avg_cpu_percent": 92.0},
                            },
                        }
                    },
                    "integrity_audit": {
                        "passed": True,
                        "negative_stock_products": 0,
                        "invalid_movement_equations": 0,
                        "stock_ledger_mismatches": 0,
                        "orders_without_items": 0,
                        "orphaned_active_reservations": 0,
                        "stuck_processing_idempotency_keys": 0,
                        "final_table_counts": {
                            "users": 2060,
                            "products": 20060,
                            "orders": 30050,
                            "order_items": 60050,
                            "cart_items": 0,
                            "inventory_movements": 50050,
                            "inventory_reservations": 0,
                            "idempotency_keys": 50,
                        },
                    },
                }
                (run_dir / "metadata.json").write_text(json.dumps(meta), encoding="utf-8")

            results = build_report(run1)
            self.assertEqual(len(results), 1)
            report_text = (run1 / "REPORT.md").read_text(encoding="utf-8")
            self.assertIn("ORDER_SEARCH_MODE", report_text)
            self.assertIn("HTTP 429 / 503", report_text)
            self.assertIn("Redis Global Hit%", report_text)
            self.assertIn("Locust Client", report_text)
            self.assertIn("Cảnh báo client bottleneck", report_text)
            self.assertIn("inventory_reservations", report_text)
            self.assertIn("idempotency_keys", report_text)

            comparison = compare_scaling_runs(run1, run2)
            self.assertIn("1 Instance vs Multi-Instance", comparison)

    def test_notebook_is_valid_nbformat_and_references_phase2_runner(self):
        nb_path = REPO / "performance/kaggle_phase2/kaggle_load_test.ipynb"
        nb = json.loads(nb_path.read_text(encoding="utf-8"))
        self.assertEqual(nb["nbformat"], 4)
        joined = "\n".join("".join(cell.get("source", [])) for cell in nb["cells"])
        self.assertIn("performance/kaggle_phase2/runner.py", joined)
        self.assertIn("ORDER_SEARCH_MODE", joined)
        self.assertIn("AUTH_USER_CACHE_ENABLED", joined)
        self.assertIn("PRODUCT_SEARCH_MODE", joined)
        self.assertIn("--verify-rate-limit", joined)


if __name__ == "__main__":
    unittest.main()
