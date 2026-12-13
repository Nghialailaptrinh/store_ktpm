"""Offline unit tests for Phase 2 Kaggle CPU Before/After Comparative Runner (F05)."""

import csv
from pathlib import Path
import tempfile
import unittest

from performance.kaggle_run import (
    DEFAULT_AFTER_C_SHA,
    DEFAULT_BEFORE_B_SHA,
    KAGGLE_AB_WORKLOADS,
    aggregate_repetitions,
    build_arg_parser,
    compute_telemetry_delta,
    format_ab_markdown_report,
    parse_locust_stats_csv,
)


class KaggleAbRunnerUnitTest(unittest.TestCase):
    def test_declares_all_ten_mandatory_workloads_and_pinned_40_char_shas(self):
        self.assertEqual(len(DEFAULT_BEFORE_B_SHA), 40)
        self.assertEqual(len(DEFAULT_AFTER_C_SHA), 40)
        workload_ids = [w[0] for w in KAGGLE_AB_WORKLOADS]
        for code in ("K01", "K02", "K03", "K04", "K05", "K06", "K07", "K08", "K09", "K10_COLD", "K10_WARM"):
            self.assertIn(code, workload_ids)

        args = build_arg_parser().parse_args(["--compare-ab"])
        self.assertTrue(args.compare_ab)
        self.assertGreaterEqual(args.warmup_seconds, 30)
        self.assertGreaterEqual(args.measure_seconds, 60)
        self.assertGreaterEqual(args.repetitions, 3)

    def test_separates_http_409_business_rejections_from_system_failures(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path = Path(tmp) / "rep1_stats.csv"
            with csv_path.open("w", encoding="utf-8", newline="") as fh:
                writer = csv.DictWriter(
                    fh,
                    fieldnames=["Type", "Name", "Request Count", "Failure Count", "50%", "95%", "99%"],
                )
                writer.writeheader()
                writer.writerow({
                    "Type": "POST",
                    "Name": "K07 POST /api/orders [TOTAL]",
                    "Request Count": "250",
                    "Failure Count": "0",
                    "50%": "14",
                    "95%": "38",
                    "99%": "62",
                })
                writer.writerow({
                    "Type": "BIZ",
                    "Name": "K07_BIZ_201_SUCCESS",
                    "Request Count": "50",
                    "Failure Count": "0",
                    "50%": "15",
                    "95%": "40",
                    "99%": "60",
                })
                writer.writerow({
                    "Type": "BIZ",
                    "Name": "K07_BIZ_409_REJECTED",
                    "Request Count": "200",
                    "Failure Count": "0",
                    "50%": "12",
                    "95%": "35",
                    "99%": "55",
                })
                writer.writerow({
                    "Type": "",
                    "Name": "Aggregated",
                    "Request Count": "500",
                    "Failure Count": "0",
                    "50%": "14",
                    "95%": "38",
                    "99%": "62",
                })

            parsed = parse_locust_stats_csv(csv_path, duration_seconds=50.0)
            self.assertEqual(parsed["http_requests"], 250)
            self.assertEqual(parsed["business_success_count"], 50)
            self.assertEqual(parsed["business_rejection_409_count"], 200)
            self.assertEqual(parsed["system_failures"], 0)
            self.assertEqual(parsed["http_throughput_rps"], 5.0)
            self.assertEqual(parsed["successful_business_ops_per_sec"], 1.0)
            self.assertEqual(parsed["system_error_rate_pct"], 0.0)
            self.assertEqual(parsed["business_rejection_rate_pct"], 80.0)

    def test_unavailable_telemetry_returns_none_and_not_zero_and_report_renders_not_available(self):
        missing = compute_telemetry_delta({}, {})
        self.assertEqual(missing["telemetry_status"], "NOT_AVAILABLE")
        self.assertIsNone(missing["sql_queries"])
        self.assertIsNone(missing["cache_hit_ratio"])

        measured = compute_telemetry_delta(
            {"sqlQueries": 100, "sqlTimeUs": 10_000, "cacheHits": 50, "cacheMisses": 10, "poolWaiting": 0},
            {"sqlQueries": 140, "sqlTimeUs": 25_000, "cacheHits": 130, "cacheMisses": 30, "poolWaiting": 0},
        )
        self.assertEqual(measured["telemetry_status"], "MEASURED")
        self.assertEqual(measured["sql_queries"], 40)
        self.assertEqual(measured["cache_hit_ratio"], 0.8)

        rep_b = [{
            "locust": {
                "http_throughput_rps": 120.0,
                "successful_business_ops_per_sec": 120.0,
                "p50_ms": 10.0,
                "p95_ms": 28.0,
                "p99_ms": 45.0,
                "system_error_rate_pct": 0.0,
                "business_rejection_rate_pct": 0.0,
            },
            "telemetry_delta": missing,
            "resources": {"jvm_cpu_host_avg_pct": 35.0, "jvm_memory_peak_mib": 410.0,
                          "mysql_cpu_host_avg_pct": 22.0, "mysql_memory_peak_mib": 390.0},
            "correctness": {"all_invariants_passed": True},
        }]
        rep_c = [{
            "locust": {
                "http_throughput_rps": 360.0,
                "successful_business_ops_per_sec": 360.0,
                "p50_ms": 4.0,
                "p95_ms": 11.0,
                "p99_ms": 19.0,
                "system_error_rate_pct": 0.0,
                "business_rejection_rate_pct": 0.0,
            },
            "telemetry_delta": measured,
            "resources": {"jvm_cpu_host_avg_pct": 24.0, "jvm_memory_peak_mib": 425.0,
                          "mysql_cpu_host_avg_pct": 8.0, "mysql_memory_peak_mib": 395.0},
            "correctness": {"all_invariants_passed": True},
        }]

        summary_doc = {
            "generated_at_utc": "2026-12-13T06:00:00Z",
            "environment": {
                "description": "Kaggle CPU Test Fixture",
                "cpu_count": 4,
                "memory_gb": 29.0,
                "java_version": "openjdk 21.0.5",
                "mysql_version": "8.0.40",
                "locust_version": "locust 2.32.1",
            },
            "experimental_parameters": {
                "mode_tier": "OFFICIAL_KAGGLE_PHASE2_AB",
                "jvm_heap": "-Xms512m -Xmx1024m",
                "total_connection_budget": 20,
                "catalog_products": 2000,
                "users": 30,
                "spawn_rate": 10,
                "warmup_seconds": 30,
                "measure_seconds": 60,
                "repetitions": 3,
            },
            "baselines": {
                "before_B": {
                    "commit_sha": DEFAULT_BEFORE_B_SHA,
                    "artifact_jar_sha256": "a" * 64,
                    "workloads": {"K01": {"summary": aggregate_repetitions(rep_b)}},
                },
                "after_C": {
                    "commit_sha": DEFAULT_AFTER_C_SHA,
                    "artifact_jar_sha256": "b" * 64,
                    "workloads": {"K01": {"summary": aggregate_repetitions(rep_c)}},
                },
            },
        }
        md = format_ab_markdown_report(summary_doc)
        self.assertIn(DEFAULT_BEFORE_B_SHA, md)
        self.assertIn(DEFAULT_AFTER_C_SHA, md)
        self.assertIn("+200.0%", md)
        self.assertIn("NOT_AVAILABLE", md)


if __name__ == "__main__":
    unittest.main()
