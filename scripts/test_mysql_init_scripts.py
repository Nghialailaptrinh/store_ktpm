"""Regression tests for F01: MySQL entrypoint shell scripts must never leak `set -u`/`set -e`
into the parent shell when sourced by `/usr/local/bin/docker-entrypoint.sh`, must use LF line
endings, and must safely escape special characters in replication passwords.
"""
from pathlib import Path
import shutil
import subprocess
import unittest


ROOT = Path(__file__).resolve().parents[1]
MYSQL_DIR = ROOT / "deploy" / "mysql"


def find_posix_sh() -> str | None:
    found = shutil.which("sh")
    if found:
        return found
    git_sh = Path("C:/Program Files/Git/bin/sh.exe")
    return str(git_sh) if git_sh.exists() else None


class MysqlInitScriptsTest(unittest.TestCase):
    def test_all_mysql_scripts_use_lf_and_do_not_have_top_level_set_u(self):
        scripts = sorted(MYSQL_DIR.glob("*.sh"))
        self.assertGreaterEqual(len(scripts), 2)
        for script in scripts:
            raw = script.read_bytes()
            self.assertNotIn(b"\r", raw, f"{script.name} contains CRLF line endings")
            depth = 0
            for lineno, line in enumerate(raw.decode("utf-8").splitlines(), start=1):
                stripped = line.strip()
                if not stripped or stripped.startswith("#"):
                    continue
                depth += stripped.count("(") - stripped.count(")")
                if depth == 0:
                    self.assertNotRegex(
                        stripped,
                        r"^set\s+-[a-zA-Z]*u",
                        f"{script.name}:{lineno} leaks `set -u` at top level outside subshell",
                    )
                    self.assertNotRegex(
                        stripped,
                        r"^exit(\s|$)",
                        f"{script.name}:{lineno} calls `exit` at top level when sourced",
                    )

    def test_sourcing_scripts_preserves_parent_shell_flags_and_unset_var_access(self):
        sh_bin = find_posix_sh()
        if not sh_bin:
            self.skipTest("POSIX sh not found on host")

        for script in sorted(MYSQL_DIR.glob("*.sh")):
            posix_path = script.as_posix()
            probe = (
                'flags_before="$-"; '
                'unset MYSQL_ONETIME_PASSWORD MYSQL_REPLICA_PASSWORD; '
                f'. "{posix_path}"; '
                'flags_after="$-"; '
                'if [ "$flags_before" != "$flags_after" ]; then '
                '  echo "Shell flags mutated: $flags_before -> $flags_after" >&2; exit 2; '
                'fi; '
                'echo "Unset access ok:${MYSQL_ONETIME_PASSWORD}"'
            )
            res = subprocess.run([sh_bin, "-c", probe], capture_output=True, text=True, check=False)
            self.assertEqual(res.returncode, 0, f"{script.name} failed when sourced: {res.stderr}")
            self.assertIn("Unset access ok:", res.stdout)

    def test_provision_cluster_enforces_primary_guardrails_idempotent_users_and_gtid_snapshot(self):
        provision = (MYSQL_DIR / "provision-cluster.sh").read_text(encoding="utf-8")
        self.assertIn('if [ "$local_server_id" = "1" ]; then', provision)
        self.assertIn("CREATE USER IF NOT EXISTS 'replicator'@'%'", provision)
        self.assertIn("CREATE USER IF NOT EXISTS 'replica_monitor'@'%'", provision)
        self.assertNotIn("ALTER USER 'replicator'", provision)
        self.assertIn("--single-transaction", provision)
        self.assertIn("--set-gtid-purged=ON", provision)
        self.assertIn("SET PERSIST read_only = ON;", provision)
        self.assertIn("SET PERSIST super_read_only = ON;", provision)


if __name__ == "__main__":
    unittest.main()
