"""Unit tests for init_local_env.py, prepare_demo_dataset.py, CSV demo fixtures, and Phase 2 runner CLI (T02-T05)."""

from __future__ import annotations

import base64
import csv
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from scripts.init_local_env import generate_secret_values, init_env_file
from scripts.prepare_demo_dataset import (
    DEMO_CUSTOMER_SPECS,
    DEMO_PRODUCTS,
    HOT_CONTENTION_SKU,
    SAMPLE_ORDER_CHAINS,
    ensure_safe_demo_target,
)


REPO_ROOT = Path(__file__).resolve().parent.parent


class InitEnvAndDemoToolTests(unittest.TestCase):
    def test_env_example_contains_no_hardcoded_personal_passwords_and_covers_profiles(self):
        env_example = (REPO_ROOT / ".env.example").read_text(encoding="utf-8")
        self.assertNotIn("722006", env_example, ".env.example must not contain hardcoded literal passwords")
        kv: dict[str, str] = {}
        for line in env_example.splitlines():
            s = line.strip()
            if not s or s.startswith("#") or "=" not in s:
                continue
            k, _, v = s.partition("=")
            kv[k.strip()] = v.strip()

        for secret_key in (
            "MYSQL_PASSWORD",
            "MYSQL_ROOT_PASSWORD",
            "MYSQL_REPLICA_PASSWORD",
            "JWT_SECRET",
            "BOOTSTRAP_ADMIN_PASSWORD",
            "OBJECT_STORAGE_ACCESS_KEY",
            "OBJECT_STORAGE_SECRET_KEY",
            "RABBITMQ_PASSWORD",
        ):
            self.assertIn(secret_key, kv, f"Missing {secret_key} in .env.example")
            self.assertEqual("", kv[secret_key], f"{secret_key} in .env.example must be empty by default")

    def test_init_local_env_generates_valid_disposable_secrets_and_refuses_overwrite_without_force(self):
        secrets_map = generate_secret_values("lead@store.local")
        rep_bytes = len(secrets_map["MYSQL_REPLICA_PASSWORD"].encode("ascii"))
        self.assertGreaterEqual(rep_bytes, 16)
        self.assertLessEqual(rep_bytes, 32, "MySQL 8.4 replication password must not exceed 32 bytes")
        jwt_raw = base64.b64decode(secrets_map["JWT_SECRET"])
        self.assertGreaterEqual(len(jwt_raw), 32, "JWT_SECRET must decode to >= 32 bytes")
        admin_pw = secrets_map["BOOTSTRAP_ADMIN_PASSWORD"]
        self.assertGreaterEqual(len(admin_pw), 12)
        self.assertLessEqual(len(admin_pw), 72)

        with tempfile.TemporaryDirectory() as tmp:
            out_env = Path(tmp) / ".env"
            _, status, _ = init_env_file(REPO_ROOT / ".env.example", out_env, force=False, admin_email="lead@store.local")
            self.assertEqual(status, "created")
            first_content = out_env.read_text(encoding="utf-8")
            self.assertIn("BOOTSTRAP_ADMIN_EMAIL=lead@store.local", first_content)

            # Re-running on an already complete .env must modify nothing
            _, status2, filled2 = init_env_file(REPO_ROOT / ".env.example", out_env, force=False)
            self.assertEqual(status2, "unchanged")
            self.assertEqual(filled2, [])
            self.assertEqual(first_content, out_env.read_text(encoding="utf-8"))

            # Running on an older Phase 2 .env must preserve existing DB passwords while backfilling Phase 3 keys
            legacy_env = Path(tmp) / "legacy.env"
            legacy_env.write_text("MYSQL_PASSWORD=keep_my_existing_db_pw\nMYSQL_ROOT_PASSWORD=keep_root_pw\n", encoding="utf-8")
            _, status3, filled3 = init_env_file(REPO_ROOT / ".env.example", legacy_env, force=False)
            self.assertEqual(status3, "backfilled")
            self.assertIn("OBJECT_STORAGE_ACCESS_KEY", filled3)
            self.assertIn("OBJECT_STORAGE_SECRET_KEY", filled3)
            self.assertIn("RABBITMQ_PASSWORD", filled3)
            self.assertIn("MYSQL_REPLICA_PASSWORD", filled3)
            merged_text = legacy_env.read_text(encoding="utf-8")
            self.assertIn("MYSQL_PASSWORD=keep_my_existing_db_pw", merged_text)
            self.assertIn("MYSQL_ROOT_PASSWORD=keep_root_pw", merged_text)

    def test_demo_dataset_specs_and_csv_fixtures_match_t05_requirements(self):
        self.assertEqual(len(DEMO_CUSTOMER_SPECS), 3)
        self.assertGreaterEqual(len(DEMO_PRODUCTS), 20)
        self.assertLessEqual(len(DEMO_PRODUCTS), 30)
        low_stock = [p for p in DEMO_PRODUCTS if p["sku"].startswith("DEMO-LOW-")]
        self.assertEqual(len(low_stock), 3)
        hot = [p for p in DEMO_PRODUCTS if p["sku"] == HOT_CONTENTION_SKU]
        self.assertEqual(len(hot), 1)
        self.assertEqual(hot[0]["stockQuantity"], 10)
        self.assertEqual(len(SAMPLE_ORDER_CHAINS), 10)

        # Loopback safety guardrail
        self.assertEqual(ensure_safe_demo_target("http://127.0.0.1:8080/", False), "http://127.0.0.1:8080")
        with self.assertRaises(ValueError):
            ensure_safe_demo_target("https://production.store.example.com", False)

        # Validate 60-row CSV fixture
        csv_60 = REPO_ROOT / "scripts" / "demo" / "sample_products_import_60.csv"
        self.assertTrue(csv_60.is_file())
        with csv_60.open("r", encoding="utf-8", newline="") as fh:
            rows = list(csv.DictReader(fh))
        self.assertEqual(len(rows), 60)
        self.assertEqual(
            list(rows[0].keys()),
            ["sku", "name", "description", "price", "stockQuantity", "status"],
        )
        self.assertEqual(len({r["sku"] for r in rows}), 60)

    def test_phase2_runner_supports_help_and_pins_candidate_c_sha(self):
        proc = subprocess.run(
            [sys.executable, str(REPO_ROOT / "performance" / "run_phase2_benchmarks.py"), "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("--candidate-c", proc.stdout)
        runner_src = (REPO_ROOT / "performance" / "run_phase2_benchmarks.py").read_text(encoding="utf-8")
        self.assertIn("f0ee1065c2d6cd38f9ec8d7c26cc423ae092c8a4", runner_src)

    def test_release_integration_workflow_runs_on_main_push(self):
        wf = (REPO_ROOT / ".github" / "workflows" / "release-integration.yml").read_text(encoding="utf-8")
        self.assertIn("- 'main'", wf)

        handover_files = sorted((REPO_ROOT / "docs" / "handover").glob("*.md"))
        self.assertEqual(len(handover_files), 12, "Expected all 12 handover guides (00..11) in docs/handover/")
        diagram_files = sorted((REPO_ROOT / "docs" / "diagrams").glob("*.md"))
        self.assertEqual(len(diagram_files), 4, "Expected README + 3 diagram files (D01..D15) in docs/diagrams/")


if __name__ == "__main__":
    unittest.main()
