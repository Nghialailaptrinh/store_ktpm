"""Offline unit tests for ARCH-0..ARCH-5 benchmark runner, Docker CPU/RAM collector (R04),
and Quick/Full methodology & report formatting (F10, H10, R01, R04, R05).
"""
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from performance.docker_metrics import (
    ComposeResourceCollector,
    inspect_project_containers,
    parse_cpu_pct,
    parse_docker_stats_output,
    parse_mem_usage_to_mib,
    summarize_resource_snapshots,
)
from performance.run_architecture_benchmarks import MODE_PRESETS, percentile, write_markdown_report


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

    def test_kaggle_notebook_and_runner_target_official_repo_and_verify_7_tables(self):
        repo_root = Path(__file__).resolve().parents[1]
        nb_text = (repo_root / "performance" / "kaggle_load_test.ipynb").read_text(encoding="utf-8")
        self.assertIn("https://github.com/Nghialailaptrinh/store_ktpm.git", nb_text)
        self.assertNotIn("khoizz247", nb_text)

        runner_text = (repo_root / "performance" / "kaggle_run.py").read_text(encoding="utf-8")
        self.assertIn("order_idempotency", runner_text)
        self.assertIn("artifact_jar_sha256", runner_text)
        self.assertIn("unverified_topologies_no_docker_on_kaggle", runner_text)
        self.assertIn("stock_movement_conservation_mismatches", runner_text)

    def test_percentile_handles_empty_and_ordered_samples(self):
        self.assertEqual(percentile([], 95), 0.0)
        self.assertEqual(percentile([10.0, 20.0, 30.0, 40.0, 100.0], 50), 30.0)
        self.assertEqual(percentile([10.0, 20.0, 30.0, 40.0, 100.0], 99), 100.0)

    def test_quick_and_full_modes_are_distinct_and_properly_configured(self):
        self.assertEqual(MODE_PRESETS["quick"]["tier"], "QUICK_REGRESSION_SMOKE")
        self.assertEqual(MODE_PRESETS["full"]["tier"], "FULL_SUSTAINED_LOAD")
        self.assertGreaterEqual(MODE_PRESETS["full"]["warmup_sec"], 30.0)
        self.assertGreaterEqual(MODE_PRESETS["full"]["duration_sec"], 60.0)
        self.assertGreaterEqual(MODE_PRESETS["full"]["repetitions"], 3)
        self.assertGreater(MODE_PRESETS["full"]["catalog_products"], MODE_PRESETS["quick"]["catalog_products"])

    def test_docker_memory_and_cpu_parsers_handle_kib_mib_gib_over_100_pct_and_missing(self):
        self.assertAlmostEqual(parse_mem_usage_to_mib("512KiB / 16GiB"), 0.5, places=4)
        self.assertAlmostEqual(parse_mem_usage_to_mib("768.25MiB / 15.71GiB"), 768.25, places=4)
        self.assertAlmostEqual(parse_mem_usage_to_mib("1.5GiB / 15.71GiB"), 1536.0, places=4)
        self.assertEqual(parse_mem_usage_to_mib("0B / 0B"), 0.0)
        self.assertIsNone(parse_mem_usage_to_mib("-- / --"))
        self.assertIsNone(parse_mem_usage_to_mib("N/A"))
        self.assertIsNone(parse_mem_usage_to_mib(""))
        self.assertIsNone(parse_mem_usage_to_mib(None))

        self.assertEqual(parse_cpu_pct("0.00%"), 0.0)
        self.assertAlmostEqual(parse_cpu_pct("184.75%"), 184.75, places=4)
        self.assertIsNone(parse_cpu_pct("--"))
        self.assertIsNone(parse_cpu_pct("N/A"))
        self.assertIsNone(parse_cpu_pct(None))

    def test_project_filtering_stopped_containers_and_simultaneous_peak_ram(self):
        # Verify inspect_project_containers filters strictly by com.docker.compose.project label
        fake_inspect = json.dumps([
            {
                "Id": "aaaa111122223333",
                "Name": "/store-bench-cluster-api-1",
                "Config": {"Labels": {"com.docker.compose.project": "store-bench-cluster", "com.docker.compose.service": "api"}},
                "State": {"Running": True},
                "HostConfig": {"NanoCpus": 2_000_000_000, "CpusetCpus": "0-3"},
            },
            {
                "Id": "bbbb111122223333",
                "Name": "/store-bench-cluster-mysql-1",
                "Config": {"Labels": {"com.docker.compose.project": "store-bench-cluster", "com.docker.compose.service": "mysql"}},
                "State": {"Running": True},
                "HostConfig": {"NanoCpus": 0, "CpusetCpus": ""},
            },
            {
                "Id": "cccc111122223333",
                "Name": "/store-bench-cluster-telemetry-sidecar-1",
                "Config": {"Labels": {"com.docker.compose.project": "store-bench-cluster", "com.docker.compose.service": "telemetry-sidecar"}},
                "State": {"Running": False},
                "HostConfig": {"NanoCpus": 0, "CpusetCpus": ""},
            },
            {
                "Id": "zzzz999988887777",
                "Name": "/rabbitmq-pubsub-lab-email-1",
                "Config": {"Labels": {"com.docker.compose.project": "rabbitmq-pubsub-lab", "com.docker.compose.service": "email"}},
                "State": {"Running": True},
                "HostConfig": {},
            },
        ])

        def fake_run(cmd, **_kwargs):
            if cmd[:3] == ["docker", "ps", "-a"]:
                return subprocess.CompletedProcess(cmd, 0, "aaaa11112222\nbbbb11112222\ncccc11112222\n", "")
            return subprocess.CompletedProcess(cmd, 0, fake_inspect, "")

        with patch("performance.docker_metrics.subprocess.run", side_effect=fake_run):
            discovered = inspect_project_containers("store-bench-cluster")

        self.assertEqual(set(discovered.keys()), {"api", "mysql_primary", "sidecar"})
        self.assertEqual(discovered["api"]["quota_cores"], 2.0)
        self.assertEqual(discovered["api"]["cpuset"], "0-3")
        self.assertFalse(discovered["sidecar"]["running"])

        lookup = {
            "aaaa11112222": "api",
            "bbbb11112222": "mysql_primary",
        }
        # Tick 1: api=800 MiB (150% CPU), mysql=400 MiB (50% CPU) -> simultaneous mem = 1200 MiB, CPU = 200%
        # Tick 2: api=500 MiB (90% CPU),  mysql=600 MiB (70% CPU) -> simultaneous mem = 1100 MiB, CPU = 160%
        # Independent peaks sum would be 800 + 600 = 1400 MiB (WRONG); simultaneous peak MUST be 1200 MiB!
        t1_out = (
            json.dumps({"ID": "aaaa11112222", "Name": "store-bench-cluster-api-1", "CPUPerc": "150.00%", "MemUsage": "800MiB / 16GiB"}) + "\n"
            + json.dumps({"ID": "bbbb11112222", "Name": "store-bench-cluster-mysql-1", "CPUPerc": "50.00%", "MemUsage": "400MiB / 16GiB"}) + "\n"
            + json.dumps({"ID": "zzzz99998888", "Name": "rabbitmq-pubsub-lab-email-1", "CPUPerc": "99.00%", "MemUsage": "999MiB / 16GiB"})
        )
        t2_out = (
            json.dumps({"ID": "aaaa11112222", "Name": "store-bench-cluster-api-1", "CPUPerc": "90.00%", "MemUsage": "500MiB / 16GiB"}) + "\n"
            + json.dumps({"ID": "bbbb11112222", "Name": "store-bench-cluster-mysql-1", "CPUPerc": "70.00%", "MemUsage": "600MiB / 16GiB"})
        )
        ticks = [parse_docker_stats_output(t1_out, lookup), parse_docker_stats_output(t2_out, lookup)]
        summary = summarize_resource_snapshots(
            discovered,
            ticks,
            logical_cpus=20,
            sampling_interval_sec=1.0,
            collection_duration_sec=2.0,
            enabled_components={"api", "mysql_primary", "mysql_replica", "gateway", "frontend", "sidecar"},
        )
        self.assertEqual(summary["resource_measurement_status"], "MEASURED")
        self.assertEqual(summary["container_resources"]["api"]["cpu_avg_pct"], 120.0)
        self.assertEqual(summary["container_resources"]["api"]["memory_peak_mib"], 800.0)
        self.assertEqual(summary["container_resources"]["mysql_primary"]["memory_peak_mib"], 600.0)
        self.assertEqual(summary["container_resources"]["sidecar"]["measurement_status"], "CONTAINER_STOPPED")
        self.assertIsNone(summary["container_resources"]["sidecar"]["cpu_avg_pct"])
        self.assertEqual(summary["container_resources"]["mysql_replica"]["measurement_status"], "NOT_AVAILABLE")
        self.assertIsNone(summary["container_resources"]["mysql_replica"]["memory_avg_mib"])
        self.assertEqual(summary["total_resources"]["memory_peak_mib"], 1200.0)
        self.assertEqual(summary["total_resources"]["cpu_avg_pct"], 180.0)
        self.assertEqual(summary["total_resources"]["cpu_host_normalized_avg_pct"], 9.0)

    def test_collector_lifecycle_starts_polls_and_stops_cleanly(self):
        stats_line = json.dumps({"ID": "aaaa11112222", "Name": "proj-api-1", "CPUPerc": "25.00%", "MemUsage": "512MiB / 8GiB"})
        fake_inspect = json.dumps([
            {
                "Id": "aaaa111122223333",
                "Name": "/proj-api-1",
                "Config": {"Labels": {"com.docker.compose.project": "proj", "com.docker.compose.service": "api"}},
                "State": {"Running": True},
                "HostConfig": {},
            }
        ])

        def fake_run(cmd, **_kwargs):
            if cmd[:3] == ["docker", "ps", "-a"]:
                return subprocess.CompletedProcess(cmd, 0, "aaaa11112222\n", "")
            if cmd[:2] == ["docker", "inspect"]:
                return subprocess.CompletedProcess(cmd, 0, fake_inspect, "")
            return subprocess.CompletedProcess(cmd, 0, stats_line + "\n", "")

        with patch("performance.docker_metrics.subprocess.run", side_effect=fake_run):
            collector = ComposeResourceCollector("proj", logical_cpus=10, enabled_components={"api"}, sampling_interval_sec=0.5)
            collector.start()
            res = collector.stop_and_summarize()

        self.assertIsNone(collector._thread)
        self.assertEqual(res["resource_measurement_status"], "MEASURED")
        self.assertEqual(res["container_resources"]["api"]["memory_avg_mib"], 512.0)
        self.assertEqual(res["container_resources"]["mysql_replica"]["measurement_status"], "NOT_ENABLED")

    def test_write_markdown_report_renders_full_sha_docker_resources_and_simulation_labels(self):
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
                "benchmark_tier": "FULL_SUSTAINED_LOAD",
                "warmup_sec": 30.0,
                "cooldown_sec": 5.0,
                "jvm_heap": "-Xms512m -Xmx1024m",
                "total_connection_budget": 20,
                "seeded_products": 2000,
                "seeded_customers": 32,
                "seeded_orders": 120,
                "repetitions": 3,
                "duration_sec_per_repetition": 60.0,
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
                    "model": "ARCH-5-MYSQL-INTEGRATED",
                    "label": "Full Stack + MySQL 8.4 GTID Cluster + Telemetry Sidecar",
                    "status": "MEASURED_DOCKER_MYSQL_INTEGRATED",
                    "workloads": {
                        "W1_catalog_cached_page0": {"rps": 1160.0, "rps_stdev": 24.0, "p95_ms": 55.0},
                        "W2_deep_page_uncached_read": {
                            "rps": 1020.0,
                            "rps_stdev": 18.5,
                            "p95_ms": 59.0,
                            "primary_sql_delta": 0,
                            "replica_sql_delta": 5200,
                        },
                        "W3_admin_overview_experience": {"rps": 330.0, "business_ops_per_sec": 330.0, "http_rps": 330.0, "p95_ms": 66.0},
                        "W4_mixed_85read_15write": {
                            "rps": 980.0,
                            "rps_stdev": 21.0,
                            "p95_ms": 58.0,
                            "successful_order_201_count": 350,
                        },
                    },
                    "docker_resources": {
                        "resource_measurement_status": "MEASURED",
                        "sample_count": 12,
                        "container_resources": {
                            "api": {"measurement_status": "MEASURED", "cpu_avg_pct": 145.2, "memory_peak_mib": 512.4},
                            "mysql_primary": {"measurement_status": "MEASURED", "cpu_avg_pct": 38.0, "memory_peak_mib": 420.0},
                            "mysql_replica": {"measurement_status": "MEASURED", "cpu_avg_pct": 44.5, "memory_peak_mib": 410.0},
                            "gateway": {"measurement_status": "MEASURED", "cpu_avg_pct": 12.1, "memory_peak_mib": 18.5},
                            "frontend": {"measurement_status": "MEASURED", "cpu_avg_pct": 19.4, "memory_peak_mib": 115.0},
                            "sidecar": {"measurement_status": "MEASURED", "cpu_avg_pct": 0.4, "memory_peak_mib": 16.2},
                        },
                        "total_resources": {
                            "cpu_avg_pct": 259.6,
                            "cpu_host_normalized_avg_pct": 12.98,
                            "memory_peak_mib": 1480.5,
                        },
                    },
                    "correctness": {"oversell_count": 0, "duplicate_order_count": 0},
                },
            ],
        }
        with tempfile.TemporaryDirectory() as tmp:
            out_md = Path(tmp) / "ARCH_COMPARISON.md"
            write_markdown_report(sample_report, out_md)
            rendered = out_md.read_text(encoding="utf-8")
            self.assertIn("0123456789abcdef0123456789abcdef01234567", rendered)
            self.assertIn("FULL_SUSTAINED_LOAD", rendered)
            self.assertIn("Chi phí Tài nguyên Container Docker", rendered)
            self.assertIn("1480.5 MiB", rendered)


if __name__ == "__main__":
    unittest.main()
