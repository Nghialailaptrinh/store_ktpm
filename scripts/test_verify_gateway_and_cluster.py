"""Offline unit tests for scripts/verify_gateway_and_cluster.py orchestration logic."""
import unittest
from unittest.mock import patch

import verify_gateway_and_cluster as verifier


class VerifyGatewayAndClusterScriptTest(unittest.TestCase):
    def test_poll_until_succeeds_as_soon_as_predicate_returns_truthy(self):
        attempts = {"n": 0}

        def pred():
            attempts["n"] += 1
            return "READY" if attempts["n"] >= 2 else False

        result = verifier.poll_until("demo condition", pred, timeout_sec=2.0, interval_sec=0.01)
        self.assertEqual(result, "READY")
        self.assertEqual(attempts["n"], 2)

    def test_poll_until_raises_runtime_error_on_timeout(self):
        with self.assertRaisesRegex(RuntimeError, "Timed out waiting for never-ready"):
            verifier.poll_until("never-ready", lambda: False, timeout_sec=0.05, interval_sec=0.01)

    def test_compose_cmd_includes_project_and_all_compose_files(self):
        cmd = verifier.compose_cmd("ci-proj-1", ["compose.yaml", "compose.cluster.yaml"], ["ps"])
        self.assertEqual(
            cmd,
            ["docker", "compose", "--project-name", "ci-proj-1", "-f", "compose.yaml", "-f", "compose.cluster.yaml", "ps"],
        )

    def test_gateway_verifier_rejects_unblocked_internal_endpoint(self):
        def fake_http(_base, path, method="GET", body=None, headers=None, timeout=10):
            if path == "/gatekeeper/health":
                return 200, {}, {"status": "UP"}
            if path == "/h2-console":
                return 200, {}, {}  # simulated security misconfiguration
            return 403, {}, {"code": "BLOCKED_BY_GATEKEEPER"}

        with patch.object(verifier, "http_call", side_effect=fake_http):
            with self.assertRaisesRegex(RuntimeError, "Gatekeeper failed to block /h2-console"):
                verifier.verify_gateway_flows("http://127.0.0.1:8080", "a@b.c", "pw")


if __name__ == "__main__":
    unittest.main()
