"""Regression tests for Release Integration CI cross-platform Maven Wrapper execution & artifact checks."""

from __future__ import annotations

from pathlib import Path
import re
import subprocess
import unittest


REPO_ROOT = Path(__file__).resolve().parent.parent


class ReleaseCiScriptContractTests(unittest.TestCase):
    def test_mvnw_has_executable_git_mode_100755_and_lf_line_endings(self):
        stage = subprocess.check_output(
            ["git", "ls-files", "--stage", "mvnw"],
            cwd=REPO_ROOT,
            text=True,
        ).strip()
        self.assertTrue(
            stage.startswith("100755 "),
            f"mvnw must be tracked with Git executable mode 100755 so Linux runners never fall back to xdg-open; got: {stage}",
        )
        raw = (REPO_ROOT / "mvnw").read_bytes()
        self.assertNotIn(b"\r\n", raw, "mvnw must use LF line endings for bash on Ubuntu")

    def test_verify_release_dependencies_executes_bash_mvnw_clean_verify_and_verifies_fresh_artifacts(self):
        script = (REPO_ROOT / "scripts" / "verify_release_dependencies.ps1").read_text(encoding="utf-8")
        self.assertNotRegex(script, r"&\s+\$mvnw\b", "Must not invoke bare & $mvnw in PowerShell")
        self.assertIn('& (Join-Path $repoRoot "mvnw.cmd") @options clean verify', script)
        self.assertIn('& bash (Join-Path $repoRoot "mvnw") @options clean verify', script)
        self.assertIn('$null -eq $mvnExit -or $mvnExit -ne 0', script)

        # Mandatory artifact & non-skipped IT checks
        self.assertIn("Assert-FreshBuildAndMandatoryTestArtifacts", script)
        self.assertIn("BOOT-INF/classes/vn/edu/sales/", script)
        self.assertIn("surefire-reports", script)
        self.assertIn("failsafe-reports", script)
        self.assertIn("failsafe-summary.xml", script)
        for mandatory_it in (
            "MySqlCheckoutConcurrencyIT",
            "MySqlConcurrencyIT",
            "MySqlBackgroundJobConcurrencyIT",
            "BackgroundJobOwnershipAndFencingIT",
            "DurableJobDispatchOutboxIT",
            "RealRabbitMqPubSubOutboxIT",
            "RealRabbitMqJobsAndPipelineIT",
            "RealS3ValetKeyIT",
            "ExternalIntegrationResilienceApiIT",
            "EmailDeliveryCrashAndRecoveryIT",
            "ProductionProfileSecurityAndCrossPatternIT",
        ):
            self.assertIn(mandatory_it, script, f"Missing mandatory release IT assertion for {mandatory_it}")

        fqcn_matches = re.findall(r'"(vn\.edu\.sales\.[A-Za-z0-9_.]+IT)"', script)
        self.assertGreaterEqual(len(fqcn_matches), 11)
        for fqcn in fqcn_matches:
            java_file = REPO_ROOT / "src" / "test" / "java" / (fqcn.replace(".", "/") + ".java")
            self.assertTrue(java_file.is_file(), f"Mandatory suite FQCN does not match test source path: {fqcn}")

    def test_verify_release_gateway_uses_cross_platform_mvnw_and_preserves_upload_artifact_error_gate(self):
        gw_script = (REPO_ROOT / "scripts" / "verify_release_gateway.ps1").read_text(encoding="utf-8")
        self.assertNotRegex(gw_script, r"&\s+\$mvnw\b", "Must not invoke bare & $mvnw in PowerShell")
        self.assertIn('& (Join-Path $repoRoot "mvnw.cmd") @pkgOptions', gw_script)
        self.assertIn('& bash (Join-Path $repoRoot "mvnw") @pkgOptions', gw_script)
        self.assertIn('$env:E2E_PHASE3_FULL = "true"', gw_script)
        self.assertIn("verify_two_instance_payment.mjs", gw_script)

        workflow = (REPO_ROOT / ".github" / "workflows" / "release-integration.yml").read_text(encoding="utf-8")
        self.assertIsNotNone(
            re.search(r"name:\s*release-jar[\s\S]*?if-no-files-found:\s*error", workflow),
            "release-jar upload-artifact must keep if-no-files-found: error",
        )


if __name__ == "__main__":
    unittest.main()
