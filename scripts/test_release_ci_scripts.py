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

    def test_maven_plugin_prefetch_script_and_http_429_cache_recovery_contract(self):
        bash = "bash"
        if os.name == "nt":
            git = subprocess.check_output(["where.exe", "git"], text=True).splitlines()[0]
            bash = str(Path(git).parents[1] / "bin" / "bash.exe")

        prefetch_path = REPO_ROOT / "scripts" / "resolve-maven-dependencies.sh"
        raw = prefetch_path.read_bytes()
        self.assertNotIn(b"\r", raw, "resolve-maven-dependencies.sh must strictly use LF line endings")
        script = raw.decode("utf-8")

        err_429 = (
            "Plugin org.apache.maven.plugins:maven-clean-plugin:3.4.1 or one of its dependencies "
            "could not be resolved: Could not transfer artifact org.apache.maven.plugins:maven-clean-plugin:pom:3.4.1 "
            "from/to central (https://repo.maven.apache.org/maven2): status code: 429, reason phrase: Too Many Requests (429)"
        )
        cases = [
            ("mkdir -p target && touch target/stale.jar && echo 'BUILD SUCCESS'", 1, True),
            (f"if [ $(wc -l < calls) = 1 ]; then echo '{err_429}'; exit 1; fi; echo 'BUILD SUCCESS'", 2, True),
            (f"echo '{err_429}'; exit 1", 3, False),
            ("echo '[ERROR] COMPILATION ERROR : bad syntax'; exit 1", 1, False),
        ]
        for wrapper_body, expected_calls, expected_ok in cases:
            with self.subTest(wrapper_body=wrapper_body), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                m2_home = root / "m2"
                poison = m2_home / "repository" / "org" / "apache" / "maven" / "plugins" / "clean.pom.lastUpdated"
                poison.parent.mkdir(parents=True, exist_ok=True)
                poison.write_text("429-cached", encoding="utf-8")
                (root / "mvnw").write_bytes(('echo "$@" >> calls\n' + wrapper_body + "\n").encode("utf-8"))

                env = {**os.environ, "MAVEN_USER_HOME": m2_home.as_posix()}
                result = subprocess.run(
                    [bash, "-c", "sleep() { :; }\n" + script],
                    cwd=root,
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertEqual(result.returncode == 0, expected_ok, result.stderr)
                calls = (root / "calls").read_text(encoding="utf-8").splitlines()
                self.assertEqual(len(calls), expected_calls)
                self.assertIn("clean verify", calls[0])
                self.assertIn("-Dtest=__PrefetchOnlyNoTest__", calls[0])
                self.assertFalse(poison.exists(), "Stale .lastUpdated negative-cache markers must be purged")
                if expected_ok:
                    self.assertFalse((root / "target").exists(), "Prefetch must clean target/ before real test step")

        action_yml = (REPO_ROOT / ".github" / "actions" / "bootstrap-maven" / "action.yml").read_text(encoding="utf-8")
        self.assertIn("m2-repo-clean-verify-v2-", action_yml)
        self.assertIn("!~/.m2/repository/**/*.lastUpdated", action_yml)

        for cfg_rel in (".github/workflows/ci.yml", "scripts/verify_release_dependencies.ps1"):
            cfg_text = (REPO_ROOT / cfg_rel).read_text(encoding="utf-8")
            self.assertNotIn("http.keepAlive=false", cfg_text)
            self.assertNotIn("intervalMax=15000", cfg_text)
            self.assertIn("aether.connector.http.retryHandler.intervalMax=180000", cfg_text)
            self.assertIn("aether.connector.http.retryHandler.serviceUnavailable=429,502,503,504", cfg_text)


if __name__ == "__main__":
    unittest.main()
