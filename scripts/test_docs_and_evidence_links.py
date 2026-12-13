"""Verify Markdown file links across README.md and docs/ plus evidence-manifest.json integrity (F07.5)."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import re
import unittest


REPO_ROOT = Path(__file__).resolve().parent.parent
MD_LINK_RE = re.compile(r"\[[^\]]+\]\(([^)]+)\)")
HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")


class DocsAndEvidenceManifestTests(unittest.TestCase):
    def test_markdown_relative_links_resolve_to_existing_paths_in_head(self):
        md_files = [
            REPO_ROOT / "README.md",
            *sorted((REPO_ROOT / "docs").rglob("*.md")),
        ]
        missing: list[str] = []
        for md in md_files:
            text = md.read_text(encoding="utf-8")
            # Strip fenced code blocks before scanning links
            stripped = re.sub(r"```[\s\S]*?```", "", text)
            stripped = re.sub(r"~~~[\s\S]*?~~~", "", stripped)
            for raw_target in MD_LINK_RE.findall(stripped):
                target = raw_target.strip().split(" ")[0]
                if (
                    not target
                    or target.startswith("#")
                    or target.startswith("http://")
                    or target.startswith("https://")
                    or target.startswith("mailto:")
                ):
                    continue
                rel_path = target.split("#")[0]
                if not rel_path:
                    continue
                resolved = (md.parent / rel_path).resolve()
                if not resolved.exists():
                    missing.append(f"{md.relative_to(REPO_ROOT).as_posix()} -> {target}")
        self.assertEqual([], missing, f"Broken relative Markdown links: {missing}")

    def test_evidence_manifest_uses_full_40_char_shas_and_valid_checksums(self):
        manifest_path = REPO_ROOT / "docs" / "phase3" / "evidence-manifest.json"
        self.assertTrue(manifest_path.is_file(), "Missing docs/phase3/evidence-manifest.json")
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        self.assertIn("entries", manifest)
        self.assertGreaterEqual(len(manifest["entries"]), 18)

        for entry in manifest["entries"]:
            bid = entry["benchmark_id"]
            self.assertTrue(bid)
            status = entry["status"]
            self.assertIn(
                status,
                {"VERIFIED_LOCAL_DOCKER", "HISTORICAL_PINNED_COMMIT", "KAGGLE_RUNNER_READY_NOT_VERIFIED"},
                f"Unexpected status on {bid}: {status}",
            )
            self.assertRegex(entry["source_commit_sha"], HEX40_RE, f"Non-40-char SHA on {bid}")
            if entry.get("archive_commit_sha") is not None:
                self.assertRegex(entry["archive_commit_sha"], HEX40_RE, f"Non-40-char archive SHA on {bid}")

            sha256_lf = entry.get("artifact_sha256_lf")
            if status != "KAGGLE_RUNNER_READY_NOT_VERIFIED":
                self.assertIsNotNone(sha256_lf, f"Missing sha256 on {bid}")
                self.assertRegex(sha256_lf, HEX64_RE, f"Invalid sha256 on {bid}")

            if entry.get("tracked_in_head"):
                local_file = REPO_ROOT / entry["artifact_path"]
                self.assertTrue(local_file.is_file(), f"Tracked evidence missing on disk: {local_file}")
                computed_lf = hashlib.sha256(local_file.read_bytes().replace(b"\r\n", b"\n")).hexdigest()
                self.assertEqual(
                    sha256_lf,
                    computed_lf,
                    f"SHA-256 LF mismatch for tracked artifact {entry['artifact_path']}",
                )


if __name__ == "__main__":
    unittest.main()
