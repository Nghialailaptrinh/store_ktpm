"""Offline unit tests for ARCH-0..ARCH-5 benchmark report formatter and provenance schema (F10 & H10)."""

from pathlib import Path
import tempfile
import unittest

from performance.run_architecture_benchmarks import percentile, write_markdown_report


class ArchitectureBenchmarkReportTest(unittest.TestCase):
    def test_performance_requirements_and_ci_install_step_are_declared(self):
        repo_root = Path(__file__).resolve().parents[1]
        req_file = repo_root / "performance" / "requirements.txt"
        self.assertTrue(req_file.is_file(), "Missing performance/requirements.txt (R01)")
        req_text = req_file.read_text(encoding="utf-8")
        self.assertIn("psutil", req_text)
        self.assertIn("urllib3", req_text)

        ci_text = (repo_root / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")
        self.assertIn("actions/setup-python@v5", ci_text)
        self.assertIn("python -m pip install -r performance/requirements.txt", ci_text)

    def test_percentile_handles_empty_and_ordered_samples(self):
        self.assertEqual(percentile([], 95), 0.0)
        self.assertEqual(percentile([10.0, 20.0, 30.0, 40.0, 100.0], 50), 30.0)
        self.assertEqual(percentile([10.0, 20.0, 30.0, 40.0, 100.0], 99), 100.0)

    def test_write_markdown_report_renders_full_sha_clean_provenance_dispersion_and_simulation_labels(self):
        sample_report = {
            "timestamp_utc": "2026-12-10T07:30:00+00:00",
            "provenance": {
                "full_commit_sha": "0123456789abcdef0123456789abcdef01234567",
                "short_commit_sha": "0123456",
                "working_tree_clean": True,
                "dirty_files": [],
                "diff_sha256": None,
                "artifact_jar": "single-store-service-0.0.1-SNAPSHOT.jar",
                "artifact_jar_sha256": "deadbeef" * 8,
            },
            "methodology": {
                "jvm_heap": "-Xms512m -Xmx1024m",
                "total_connection_budget": 20,
                "seeded_products": 261,
                "seeded_customers": 32,
                "repetitions": 3,
                "duration_sec_per_repetition": 2.5,
            },
            "environment": {
                "os": "Windows 11",
                "logical_cpus": 20,
                "ram_gib": 15.71,
                "java": "openjdk version 21",
                "disclosure": "Simulation vs integrated disclosure",
            },
            "models": [
                {
                    "model": "ARCH-4-H2-SIMULATION",
                    "label": "Dual-Pool Read/Write Routing Simulation on H2 (Pool=10+10)",
                    "status": "MEASURED_H2_JVM_SIMULATION",
                    "workloads": {
                        "W1_catalog_cached_page0": {"rps": 1750.0, "rps_stdev": 35.2, "p95_ms": 42.0},
                        "W2_deep_page_uncached_read": {
                            "rps": 1480.0,
                            "rps_stdev": 28.1,
                            "p95_ms": 50.0,
                            "primary_sql_delta": 0,
                            "replica_sql_delta": 7200,
                        },
                        "W3_admin_overview_experience": {"rps": 490.0, "p95_ms": 62.0},
                        "W4_mixed_85read_15write": {
                            "rps": 1410.0,
                            "rps_stdev": 22.4,
                            "p95_ms": 55.0,
                            "successful_order_201_count": 480,
                        },
                    },
                    "correctness": {"oversell_count": 0, "duplicate_order_count": 0},
                },
                {
                    "model": "ARCH-4-MYSQL-INTEGRATED",
                    "label": "Full Stack + MySQL 8.4 GTID Primary-Replica Cluster",
                    "status": "NOT_VERIFIED_DOCKER_INACTIVE",
                },
            ],
        }
        with tempfile.TemporaryDirectory() as tmp:
            out_md = Path(tmp) / "ARCH_COMPARISON.md"
            write_markdown_report(sample_report, out_md)
            rendered = out_md.read_text(encoding="utf-8")
            self.assertIn("0123456789abcdef0123456789abcdef01234567", rendered)
            self.assertIn("`CLEAN`", rendered)
            self.assertIn("`MEASURED_H2_JVM_SIMULATION`", rendered)
            self.assertIn("`NOT_VERIFIED_DOCKER_INACTIVE`", rendered)
            self.assertIn("0 / 7200", rendered)
            self.assertIn("1410.0 ± 22.4 / 480", rendered)


if __name__ == "__main__":
    unittest.main()
