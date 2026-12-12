"""Regression tests for F05: Observability Sidecar header contract parity with HealthController.java,
missing-header `None` semantics (never fake `0`), error recording, and bounded JSONL rotation.
"""
import importlib.util
import json
from pathlib import Path
import re
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SIDECAR_PATH = ROOT / "deploy" / "sidecar" / "telemetry_collector.py"
HEALTH_JAVA = ROOT / "src/main/java/vn/edu/sales/api/system/HealthController.java"

spec = importlib.util.spec_from_file_location("telemetry_collector", SIDECAR_PATH)
sidecar = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sidecar)


class TelemetrySidecarContractTest(unittest.TestCase):
    def test_every_header_read_by_sidecar_exists_in_health_controller(self):
        java_text = HEALTH_JAVA.read_text(encoding="utf-8")
        # Public /api/health method must NOT emit any headers.set(...) calls (H05)
        public_health_match = re.search(
            r'@GetMapping\("/api/health"\)\s*public\s+[^{]+\{([^}]+)\}',
            java_text,
        )
        self.assertIsNotNone(public_health_match)
        self.assertNotIn("headers.set", public_health_match.group(1))
        self.assertTrue(sidecar.TARGET_URL.endswith("/api/internal/telemetry"))

        emitted_headers = set(re.findall(r'headers\.set\("([^"]+)"', java_text))
        sidecar_text = SIDECAR_PATH.read_text(encoding="utf-8")
        consumed_headers = set(re.findall(r'parse_optional_(?:int|float|bool)\(headers,\s*"([^"]+)"', sidecar_text))
        self.assertTrue(consumed_headers, "Sidecar did not declare any headers")
        self.assertTrue(
            consumed_headers.issubset(emitted_headers),
            f"Sidecar reads headers not emitted by HealthController: {consumed_headers - emitted_headers}",
        )

    def test_missing_headers_yield_none_never_fake_zero(self):
        parsed = sidecar.parse_telemetry_response({}, b'{"status":"UP"}')
        self.assertEqual(parsed["status"], "UP")
        self.assertIsNone(parsed["sqlQueries"])
        self.assertIsNone(parsed["primarySqlQueries"])
        self.assertIsNone(parsed["replicaSqlQueries"])
        self.assertIsNone(parsed["cacheHits"])
        self.assertIsNone(parsed["poolActive"])
        self.assertIsNone(parsed["replicaHealthy"])
        self.assertIsNone(parsed["outboxPending"])
        self.assertIsNone(parsed["eventQueueDepth"])
        self.assertIsNone(parsed["dlqCount"])
        self.assertIsNone(parsed["jobQueueDepth"])
        self.assertIsNone(parsed["shippingCircuitState"])
        self.assertIsNone(parsed["objectStorageHealthy"])
        self.assertIsNone(parsed["throttlingState"])
        self.assertIsNone(parsed["metricErrors"])

    def test_measured_zeros_and_cluster_metrics_parse_accurately(self):
        headers = {
            "X-Sql-Queries": "15",
            "X-Sql-Time-Us": "4200",
            "X-Primary-Sql-Queries": "3",
            "X-Primary-Sql-Time-Us": "1200",
            "X-Replica-Sql-Queries": "12",
            "X-Replica-Sql-Time-Us": "3000",
            "X-Cache-Hits": "0",
            "X-Cache-Misses": "4",
            "X-Cache-Evictions": "0",
            "X-Cache-Hit-Rate": "0.0000",
            "X-Pool-Active": "1",
            "X-Pool-Idle": "4",
            "X-Pool-Total": "5",
            "X-Pool-Waiting": "0",
            "X-Cluster-Enabled": "true",
            "X-Replica-Healthy": "true",
            "X-Replica-Lag-Sec": "0",
            "X-Outbox-Pending": "0",
            "X-Outbox-Publish-Failures": "0",
            "X-Event-Queue-Depth": "2",
            "X-Dlq-Count": "0",
            "X-Consumer-Processed": "14",
            "X-Consumer-Failures": "0",
            "X-Job-Queue-Depth": "1",
            "X-Job-Oldest-Age-Ms": "340",
            "X-Jobs-Completed": "9",
            "X-Jobs-Failed": "0",
            "X-Cb-Shipping-State": "CLOSED",
            "X-Cb-Payment-State": "CLOSED",
            "X-Bulkhead-Rejected": "0",
            "X-Retry-Attempts": "2",
            "X-Shipping-Latency-Ms": "18",
            "X-Storage-Healthy": "true",
            "X-Throttling-State": "NORMAL",
            "X-Throttling-Shed": "0",
        }
        parsed = sidecar.parse_telemetry_response(headers, b'{"status":"UP"}')
        self.assertEqual(parsed["sqlQueries"], 15)
        self.assertEqual(parsed["primarySqlQueries"], 3)
        self.assertEqual(parsed["replicaSqlQueries"], 12)
        self.assertEqual(parsed["cacheHits"], 0)
        self.assertEqual(parsed["poolWaiting"], 0)
        self.assertTrue(parsed["clusterEnabled"])
        self.assertTrue(parsed["replicaHealthy"])
        self.assertEqual(parsed["replicaLagSeconds"], 0)
        self.assertEqual(parsed["outboxPending"], 0)
        self.assertEqual(parsed["eventQueueDepth"], 2)
        self.assertEqual(parsed["dlqCount"], 0)
        self.assertEqual(parsed["jobQueueDepth"], 1)
        self.assertEqual(parsed["oldestJobAgeMs"], 340)
        self.assertEqual(parsed["shippingCircuitState"], "CLOSED")
        self.assertEqual(parsed["retryAttempts"], 2)
        self.assertTrue(parsed["objectStorageHealthy"])
        self.assertEqual(parsed["throttlingState"], "NORMAL")
        self.assertEqual(parsed["throttlingShedCount"], 0)
        self.assertIsNone(parsed["metricErrors"])

    def test_malformed_header_records_metric_error_and_none(self):
        parsed = sidecar.parse_telemetry_response({"X-Sql-Queries": "not-an-int"}, b'{"status":"UP"}')
        self.assertIsNone(parsed["sqlQueries"])
        self.assertIsNotNone(parsed["metricErrors"])

    def test_bounded_log_rotation_caps_file_growth(self):
        with tempfile.TemporaryDirectory() as tmp:
            log_file = Path(tmp) / "telemetry.jsonl"
            for idx in range(30):
                sidecar.write_bounded_jsonl(log_file, {"seq": idx, "msg": "x" * 200}, max_bytes=1024)
            self.assertTrue(log_file.exists())
            self.assertLessEqual(log_file.stat().st_size, 1024)
            rotated = Path(str(log_file) + ".1")
            self.assertTrue(rotated.exists())
            self.assertLessEqual(rotated.stat().st_size, 1024)


if __name__ == "__main__":
    unittest.main()
