"""Regression tests for Release Integration CI cross-platform Maven Wrapper execution & artifact checks."""

from __future__ import annotations

from pathlib import Path
import os
import re
import tempfile
import subprocess
import unittest


REPO_ROOT = Path(__file__).resolve().parent.parent


class ReleaseCiScriptContractTests(unittest.TestCase):
    def test_bootstrap_retries_only_failed_downloads_and_checks_version(self):
        bash = "bash"
        if os.name == "nt":
            git = subprocess.check_output(["where.exe", "git"], text=True).splitlines()[0]
            bash = str(Path(git).parents[1] / "bin" / "bash.exe")
        script = (REPO_ROOT / "scripts/bootstrap-maven.sh").read_text(encoding="utf-8")
        error = "wget: Failed to fetch https://repo.maven.apache.org/maven2/maven.zip"
        success = "echo 'Apache Maven 3.9.11 (test)'"
        for wrapper, expected_calls, ok in [
            (success, 1, True),
            (f"if [ $(wc -l < calls) = 1 ]; then echo '{error}'; exit 1; fi; {success}", 2, True),
            (f"echo '{error}'; exit 1", 4, False),
            ("echo 'checksum mismatch'; exit 1", 1, False),
            ("echo 'bad configuration'; exit 1", 1, False),
            ("echo 'Apache Maven 3.9.110'", 1, False),
        ]:
            with self.subTest(wrapper=wrapper), tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / "mvnw").write_bytes(("echo x >> calls\n" + wrapper + "\n").encode())
                # Git Bash on Windows may resolve timeout to the Windows executable.
                prelude = 'sleep() { :; }\ntimeout() { shift 2; "$@"; }\n'
                result = subprocess.run([bash, "-c", prelude + script], cwd=root,
                                        capture_output=True, text=True, timeout=15)
                self.assertEqual(result.returncode == 0, ok, result.stderr)
                self.assertEqual(len((root / "calls").read_text().splitlines()), expected_calls)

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
