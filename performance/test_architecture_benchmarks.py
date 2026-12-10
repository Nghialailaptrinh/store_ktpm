"""Offline unit tests for ARCH-0..ARCH-5 benchmark report formatter (F10)."""

from pathlib import Path
import tempfile
import unittest

from performance.run_architecture_benchmarks import percentile, write_markdown_report


class ArchitectureBenchmarkReportTest(unittest.TestCase):
    def test_percentile_handles_empty_and_ordered_samples(self):
        self.assertEqual(percentile([], 95), 0.0)
        self.assertEqual(percentile([10.0, 20.0, 30.0, 40.0, 100.0], 50), 30.0)
        self.assertEqual(percentile([10.0, 20.0, 30.0, 40.0, 100.0], 99), 100.0)

    def test_write_markdown_report_preserves_not_verified_and_primary_replica_sql(self):
        sample_report = {
            "timestamp_utc": "2026-12-10T03:00:00+00:00",
            "commit_sha": "abc1234",
            "environment": {
                "os": "Windows 11",
                "logical_cpus": 20,
                "ram_gib": 31.7,
                "java": "openjdk version 21",
                "disclosure": "Single physical host disclosure",
            },
            "models": [
                {
                    "model": "ARCH-0",
                    "label": "Baseline Single-DB (Cache OFF)",
                    "status": "MEASURED_LOCAL_JVM_H2",
                    "workloads": {
                        "W1_catalog_cached_page0": {"rps": 500.0, "p95_ms": 20.0},
                        "W2_deep_page_uncached_read": {
                            "rps": 450.0,
                            "p95_ms": 25.0,
                            "primary_sql_delta": 900,
                            "replica_sql_delta": 0,
                        },
                        "W3_admin_overview_experience": {"rps": 300.0, "p95_ms": 30.0},
                        "W4_mixed_85read_15write": {"rps": 350.0, "p95_ms": 28.0},
                    },
                    "correctness": {"oversell_count": 0, "duplicate_order_count": 0},
                },
                {
                    "model": "ARCH-2",
                    "label": "Nginx Gatekeeper + API Gateway",
                    "status": "NOT_VERIFIED_DOCKER_INACTIVE",
                },
            ],
        }
        with tempfile.TemporaryDirectory() as tmp:
            out_md = Path(tmp) / "ARCH_COMPARISON.md"
            write_markdown_report(sample_report, out_md)
            rendered = out_md.read_text(encoding="utf-8")
            self.assertIn("abc1234", rendered)
            self.assertIn("`NOT_VERIFIED_DOCKER_INACTIVE`", rendered)
            self.assertIn("900 / 0", rendered)
            self.assertIn("0 / 0", rendered)


if __name__ == "__main__":
    unittest.main()
