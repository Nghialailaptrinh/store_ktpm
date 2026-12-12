"""Offline unit tests for scripts/verify_gateway_and_cluster.py and deploy/nginx/gatekeeper.conf (H01)."""
from pathlib import Path
import re
import unittest
from unittest.mock import patch

import verify_gateway_and_cluster as verifier


REPO_ROOT = Path(__file__).resolve().parents[1]
GATEKEEPER_CONF = REPO_ROOT / "deploy" / "nginx" / "gatekeeper.conf"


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
                return 200, {}, {}
            return 403, {}, {"code": "BLOCKED_BY_GATEKEEPER"}

        with patch.object(verifier, "http_call", side_effect=fake_http):
            with self.assertRaisesRegex(RuntimeError, "Gatekeeper failed to block /h2-console"):
                verifier.verify_gateway_flows("http://127.0.0.1:8080", "a@b.c", "pw")

    def test_gateway_verifier_rejects_html_413_error_page_regression(self):
        """Regression test for H01: Nginx returning text/html 413 on /api/auth/login must fail verification."""
        def fake_http(_base, path, method="GET", body=None, headers=None, timeout=10):
            corr = (headers or {}).get("X-Request-Id", "req-1")
            json_hdrs = {
                "Content-Type": "application/json",
                "X-Request-Id": corr,
                "X-Content-Type-Options": "nosniff",
            }
            if path == "/gatekeeper/health":
                return 200, json_hdrs, {"status": "UP"}
            if path in ("/h2-console", "/actuator", "/swagger-ui/index.html", "/v3/api-docs", "/.env", "/api/internal/telemetry"):
                return 403, json_hdrs, {"timestamp": "2026-12-10T07:00:00+00:00", "code": "BLOCKED_BY_GATEKEEPER"}
            if path == "/api/health":
                return 200, json_hdrs, {"status": "UP"}
            if path == "/api/auth/login" and isinstance(body, (bytes, bytearray)) and len(body) > 256_000:
                return 413, {"Content-Type": "text/html", "X-Request-Id": corr}, {"raw": "<html>413 Request Entity Too Large</html>"}
            return 200, json_hdrs, {}

        with patch.object(verifier, "http_call", side_effect=fake_http):
            with self.assertRaisesRegex(RuntimeError, "Expected 413 PAYLOAD_TOO_LARGE JSON on /api/auth/login"):
                verifier.verify_gateway_flows("http://127.0.0.1:8080", "a@b.c", "pw")

    def test_gatekeeper_nginx_conf_declares_error_pages_only_at_server_scope_without_epoch_timestamps(self):
        """Prevents Nginx child-location error_page inheritance override bug (H01)."""
        conf = GATEKEEPER_CONF.read_text(encoding="utf-8")
        self.assertNotIn("1970-01-01T00:00:00Z", conf)
        self.assertIn("proxy_intercept_errors off;", conf)
        for code, target in (
            ("413", "@payload_too_large_json"),
            ("429", "@rate_limited_json"),
            ("502", "@bad_gateway_json"),
            ("504", "@gateway_timeout_json"),
        ):
            self.assertRegex(conf, re.compile(rf"^\s{{4}}error_page\s+{code}\s+=\s+{re.escape(target)};", re.MULTILINE))
            # Ensure every named error handler disables extension MIME override (`types { }`) and preserves security headers + X-Request-Id
            block_match = re.search(rf"location\s+{re.escape(target)}\s*\{{(.*?return\s+\d+[^;]+;\s*)\}}", conf, flags=re.DOTALL)
            self.assertIsNotNone(block_match, f"Missing location {target}")
            block_body = block_match.group(1)
            self.assertIn("types { }", block_body)
            self.assertIn("default_type application/json;", block_body)
            self.assertIn("X-Request-Id $corr_id always;", block_body)
            self.assertIn('X-Content-Type-Options "nosniff" always;', block_body)

        # No `error_page` may appear inside a `location` block (8+ leading spaces)
        nested_error_pages = re.findall(r"^\s{8,}error_page\b.*$", conf, flags=re.MULTILINE)
        self.assertEqual(nested_error_pages, [], f"Child location error_page overrides server handlers: {nested_error_pages}")

    def test_validate_replication_password_config_enforces_32_byte_cap_without_leaking_secret(self):
        secret_33 = "S" * 33
        with self.assertRaises(RuntimeError) as ctx:
            verifier.validate_replication_password_config(
                {"MYSQL_REPLICA_PASSWORD": secret_33, "MYSQL_PASSWORD": "P" * 48}
            )
        self.assertIn("32 bytes (got 33 bytes)", str(ctx.exception))
        self.assertNotIn(secret_33, str(ctx.exception))

        # 32-byte replica password + 48-byte app/root passwords must pass cleanly
        verifier.validate_replication_password_config(
            {
                "MYSQL_REPLICA_PASSWORD": "R" * 32,
                "MYSQL_PASSWORD": "P" * 48,
                "MYSQL_ROOT_PASSWORD": "M" * 48,
            }
        )

    def test_ci_workflow_pins_supported_ubuntu_24_04_for_playwright_and_caps_replica_password_to_32_bytes(self):
        """Regression test for Phase 3.0.1 (ERROR 3056) and Phase 3.0.2 (Playwright ubuntu26.04-x64)."""
        ci_text = (REPO_ROOT / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")
        self.assertNotIn("runs-on: ubuntu-latest", ci_text)
        self.assertGreaterEqual(ci_text.count("runs-on: ubuntu-24.04"), 5)
        self.assertIn("npx playwright install --with-deps chromium", ci_text)
        self.assertIn("npm run test:e2e", ci_text)

        match = re.search(r'"MYSQL_REPLICA_PASSWORD":\s*([^\n,]+)', ci_text)
        self.assertIsNotNone(match, "Missing MYSQL_REPLICA_PASSWORD generator in ci.yml")
        import secrets as py_secrets
        generated = eval(match.group(1), {"__builtins__": {}}, {"secrets": py_secrets})  # noqa: S307
        encoded_len = len(generated.encode("utf-8"))
        self.assertGreaterEqual(encoded_len, 16)
        self.assertLessEqual(encoded_len, 32)


if __name__ == "__main__":
    unittest.main()
