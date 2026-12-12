"""Regression tests for F01 & R03:
- MySQL entrypoint shell scripts never leak `set -u`/`set -e` or `exit` into parent shell when sourced.
- All `.sh` scripts strictly use LF line endings.
- `provision-cluster.sh` captures `mysqldump` and `mysql` import failures without pipeline masking,
  cleans up `0600` temporary snapshot files on all exit paths, rejects Primary (`server_id=1`),
  and fails closed on interrupted/partial bootstrap reruns instead of reporting a false PASS.
"""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
MYSQL_DIR = ROOT / "deploy" / "mysql"
PROVISION_SCRIPT = MYSQL_DIR / "provision-cluster.sh"


def find_posix_sh() -> str | None:
    found = shutil.which("sh")
    if found:
        return found
    git_sh = Path("C:/Program Files/Git/bin/sh.exe")
    return str(git_sh) if git_sh.exists() else None


class MysqlInitScriptsTest(unittest.TestCase):
    def test_all_mysql_scripts_use_lf_and_do_not_have_top_level_set_u(self):
        scripts = sorted(MYSQL_DIR.glob("*.sh"))
        self.assertGreaterEqual(len(scripts), 3)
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

    def test_provision_cluster_eliminates_unmasked_mysqldump_pipe_and_uses_secure_mktemp(self):
        provision = PROVISION_SCRIPT.read_text(encoding="utf-8")
        self.assertNotRegex(provision, r"mysqldump[\s\S]{0,400}\|\s*MYSQL_PWD=")
        self.assertIn("mktemp", provision)
        self.assertIn("umask 077", provision)
        self.assertIn("trap 'rm -f \"$snapshot_file\"' EXIT INT TERM HUP", provision)
        self.assertIn("Dump completed", provision)
        self.assertIn('if [ "$local_server_id" = "1" ]; then', provision)
        self.assertIn("CREATE USER IF NOT EXISTS 'replicator'@'%'", provision)
        self.assertIn("CREATE USER IF NOT EXISTS 'replica_monitor'@'%'", provision)
        self.assertIn("SET PERSIST read_only = ON;", provision)
        self.assertIn("SET PERSIST super_read_only = ON;", provision)

    def _run_provision_with_stubs(
        self,
        tmp_path: Path,
        *,
        server_id: str = "2",
        local_tables_before: str = "0",
        local_tables_after: str = "7",
        primary_tables: str = "7",
        dump_exit: int = 0,
        dump_complete_footer: bool = True,
        import_exit: int = 0,
        primary_gtid: str = "11111111-1111-1111-1111-111111111111:1-9",
        replica_gtid: str = "11111111-1111-1111-1111-111111111111:1-9",
        replica_status_healthy: bool = True,
        replica_password: str = "RepSecret!'2026",
        root_password: str = "RootSecret!'2026",
        app_password: str = "AppSecret!'2026",
    ) -> tuple[subprocess.CompletedProcess[str], Path, Path, Path]:
        sh_bin = find_posix_sh()
        if not sh_bin:
            self.skipTest("POSIX sh not found on host")

        bin_dir = tmp_path / "bin"
        snap_dir = tmp_path / "snaps"
        bin_dir.mkdir(exist_ok=True)
        snap_dir.mkdir(exist_ok=True)
        state_file = tmp_path / "bootstrap_state"
        call_log = tmp_path / "calls.log"
        imported_flag = tmp_path / "imported.flag"

        fake_mysqldump = bin_dir / "fake-mysqldump.sh"
        footer = "-- Dump completed on 2026-12-10 12:00:00" if dump_complete_footer else "-- TRUNCATED STREAM"
        fake_mysqldump.write_bytes(
            (
                "#!/bin/sh\n"
                f'echo "MYSQLDUMP $*" >> "{call_log.as_posix()}"\n'
                'echo "-- MySQL dump 10.13"\n'
                'echo "CREATE TABLE demo (id INT);"\n'
                f'echo "{footer}"\n'
                f"exit {dump_exit}\n"
            ).encode("utf-8")
        )
        fake_mysqldump.chmod(0o755)

        rep_io = "Yes" if replica_status_healthy else "No"
        fake_mysql = bin_dir / "fake-mysql.sh"
        fake_mysql.write_bytes(
            (
                "#!/bin/sh\n"
                'args="$*"\n'
                f'echo "MYSQL $args" >> "{call_log.as_posix()}"\n'
                'is_primary="0"\n'
                'case "$args" in *"-hprimary-db"*) is_primary="1" ;; esac\n'
                'case "$args" in\n'
                '  *"SELECT 1"*)\n'
                '    exit 0 ;;\n'
                '  *"@@GLOBAL.server_id"*)\n'
                f'    echo "{server_id}"; exit 0 ;;\n'
                '  *"information_schema.tables"*)\n'
                '    if [ "$is_primary" = "1" ]; then\n'
                f'      echo "{primary_tables}"\n'
                '    elif [ -f "' + imported_flag.as_posix() + '" ]; then\n'
                f'      echo "{local_tables_after}"\n'
                '    else\n'
                f'      echo "{local_tables_before}"\n'
                '    fi\n'
                '    exit 0 ;;\n'
                '  *"@@GLOBAL.gtid_executed"*)\n'
                '    if [ "$is_primary" = "1" ]; then\n'
                f'      echo "{primary_gtid}"\n'
                '    else\n'
                f'      echo "{replica_gtid}"\n'
                '    fi\n'
                '    exit 0 ;;\n'
                '  *"SHOW REPLICA STATUS"*)\n'
                '    echo "Source_Host: primary-db"\n'
                '    echo "Auto_Position: 1"\n'
                f'    echo "Replica_IO_Running: {rep_io}"\n'
                f'    echo "Replica_SQL_Running: {rep_io}"\n'
                '    echo "Last_IO_Errno: 0"\n'
                '    echo "Last_SQL_Errno: 0"\n'
                '    exit 0 ;;\n'
                '  *"@@GLOBAL.read_only"*)\n'
                '    echo "1:1"; exit 0 ;;\n'
                '  *"-e "*)\n'
                '    exit 0 ;;\n'
                'esac\n'
                'stdin_sql=$(cat)\n'
                f'echo "STDIN $stdin_sql" >> "{call_log.as_posix()}"\n'
                'case "$stdin_sql" in\n'
                '  *"MySQL dump"*)\n'
                f'    touch "{imported_flag.as_posix()}"\n'
                f'    exit {import_exit} ;;\n'
                'esac\n'
                'exit 0\n'
            ).encode("utf-8")
        )
        fake_mysql.chmod(0o755)

        env = {
            **os.environ,
            "MYSQL_BIN": fake_mysql.as_posix(),
            "MYSQLDUMP_BIN": fake_mysqldump.as_posix(),
            "MYSQL_PRIMARY_HOST": "primary-db",
            "MYSQL_PRIMARY_PORT": "3306",
            "MYSQL_ROOT_PASSWORD": root_password,
            "MYSQL_REPLICA_PASSWORD": replica_password,
            "MYSQL_APP_DATABASE": "single_store_team",
            "MYSQL_APP_USER": "app_user",
            "MYSQL_APP_PASSWORD": app_password,
            "BOOTSTRAP_STATE_FILE": state_file.as_posix(),
            "BOOTSTRAP_TMP_DIR": snap_dir.as_posix(),
        }
        proc = subprocess.run([sh_bin, PROVISION_SCRIPT.as_posix()], env=env, capture_output=True, text=True, check=False)
        return proc, state_file, snap_dir, call_log

    def test_running_on_primary_server_id_1_is_rejected_without_touching_state(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc, state_file, snap_dir, call_log = self._run_provision_with_stubs(Path(tmp), server_id="1")
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("Refusing to run replica provisioning on Primary", proc.stderr)
            self.assertFalse(state_file.exists())
            self.assertEqual(list(snap_dir.iterdir()), [])
            self.assertNotIn("MYSQLDUMP", call_log.read_text(encoding="utf-8"))

    def test_mysqldump_failure_aborts_before_import_cleans_temp_file_and_marks_failed(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc, state_file, snap_dir, call_log = self._run_provision_with_stubs(Path(tmp), dump_exit=2)
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("mysqldump snapshot export from Primary failed", proc.stderr)
            self.assertEqual(state_file.read_text(encoding="utf-8").strip(), "FAILED")
            self.assertEqual(list(snap_dir.iterdir()), [], "Temporary snapshot file must be deleted on dump failure")
            logged = call_log.read_text(encoding="utf-8")
            self.assertNotIn("MySQL dump", logged)
            self.assertNotIn("START REPLICA", logged)

    def test_truncated_dump_missing_completion_footer_is_rejected_before_import(self):
        with tempfile.TemporaryDirectory() as tmp:
            proc, state_file, snap_dir, call_log = self._run_provision_with_stubs(
                Path(tmp), dump_exit=0, dump_complete_footer=False
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("missing 'Dump completed' footer", proc.stderr)
            self.assertEqual(state_file.read_text(encoding="utf-8").strip(), "FAILED")
            self.assertEqual(list(snap_dir.iterdir()), [])
            self.assertNotIn("START REPLICA", call_log.read_text(encoding="utf-8"))

    def test_import_failure_blocks_start_replica_and_subsequent_rerun_fails_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_p = Path(tmp)
            proc1, state_file, snap_dir, call_log = self._run_provision_with_stubs(
                tmp_p, import_exit=1, local_tables_after="3", primary_tables="7"
            )
            self.assertNotEqual(proc1.returncode, 0)
            self.assertIn("Snapshot import into Replica failed", proc1.stderr)
            self.assertEqual(state_file.read_text(encoding="utf-8").strip(), "FAILED")
            self.assertEqual(list(snap_dir.iterdir()), [])
            self.assertNotIn("START REPLICA", call_log.read_text(encoding="utf-8"))

            # Rerun 1: With FAILED state file and 3 partial tables -> MUST fail closed (no false PASS!)
            proc2, _, _, _ = self._run_provision_with_stubs(
                tmp_p, local_tables_before="3", primary_tables="7"
            )
            self.assertNotEqual(proc2.returncode, 0)
            self.assertIn("previous bootstrap was incomplete", proc2.stderr)

            # Rerun 2: Even if state file were absent, 3 < 7 partial tables -> MUST fail closed!
            state_file.unlink()
            proc3, _, _, _ = self._run_provision_with_stubs(
                tmp_p, local_tables_before="3", local_tables_after="3", primary_tables="7"
            )
            self.assertNotEqual(proc3.returncode, 0)
            self.assertIn("Partial replica schema detected (3/7 tables)", proc3.stderr)

    def test_successful_bootstrap_and_idempotent_rerun_pass_cleanly(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_p = Path(tmp)
            proc1, state_file, snap_dir, call_log = self._run_provision_with_stubs(tmp_p)
            self.assertEqual(proc1.returncode, 0, proc1.stderr)
            self.assertEqual(state_file.read_text(encoding="utf-8").strip(), "COMPLETED")
            self.assertEqual(list(snap_dir.iterdir()), [])
            self.assertIn("START REPLICA;", call_log.read_text(encoding="utf-8"))

            # Re-entrant run on already-provisioned healthy replica (7/7 tables, Auto_Position=1, IO/SQL=Yes, 1:1)
            proc2, _, _, _ = self._run_provision_with_stubs(tmp_p, local_tables_before="7", primary_tables="7")
            self.assertEqual(proc2.returncode, 0, proc2.stderr)
            self.assertIn("Verified existing replica", proc2.stderr)

    def test_replica_password_exceeding_32_bytes_fails_upfront_without_logging_secret_or_touching_db(self):
        """Regression test for Phase 3.0.1 (MySQL ERROR 3056): >32-byte replication password rejected at config validation."""
        overlong_secret = "Rep@9" + ("a" * 40)  # 45 bytes, exact shape of former CI bug
        with tempfile.TemporaryDirectory() as tmp:
            proc, state_file, snap_dir, call_log = self._run_provision_with_stubs(
                Path(tmp), replica_password=overlong_secret
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("maximum length of 32 bytes (got 45 bytes)", proc.stderr)
            self.assertNotIn(overlong_secret, proc.stderr)
            self.assertNotIn(overlong_secret, proc.stdout)
            self.assertFalse(state_file.exists())
            self.assertEqual(list(snap_dir.iterdir()), [])
            self.assertFalse(call_log.exists(), "Must fail before invoking mysql or mysqldump")

    def test_init_primary_rejects_overlong_replica_password_without_leaking_secret_or_parent_flags(self):
        sh_bin = find_posix_sh()
        if not sh_bin:
            self.skipTest("POSIX sh not found on host")
        overlong_secret = "RepPrimarySecretExceeding32Bytes_XYZ!"
        init_primary = (MYSQL_DIR / "init-primary.sh").as_posix()
        probe = (
            'flags_before="$-"; '
            f'MYSQL_REPLICA_PASSWORD="{overlong_secret}" . "{init_primary}"; '
            'rc=$?; '
            'flags_after="$-"; '
            'if [ "$flags_before" != "$flags_after" ]; then exit 99; fi; '
            'exit $rc'
        )
        res = subprocess.run([sh_bin, "-c", probe], capture_output=True, text=True, check=False)
        self.assertNotEqual(res.returncode, 0)
        self.assertNotEqual(res.returncode, 99)
        self.assertIn("maximum length of 32 bytes", res.stderr)
        self.assertNotIn(overlong_secret, res.stderr)
        self.assertNotIn(overlong_secret, res.stdout)

    def test_exact_32_byte_replica_password_with_48_byte_root_and_app_passwords_succeeds(self):
        """Ensures the 32-byte MySQL replication limit is NOT mechanically imposed on root or application DB users."""
        rep_32 = "R" * 32
        long_root_48 = "Root@" + ("x" * 43)
        long_app_48 = "App#@" + ("y" * 43)
        with tempfile.TemporaryDirectory() as tmp:
            proc, state_file, _, _ = self._run_provision_with_stubs(
                Path(tmp),
                replica_password=rep_32,
                root_password=long_root_48,
                app_password=long_app_48,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertEqual(state_file.read_text(encoding="utf-8").strip(), "COMPLETED")


if __name__ == "__main__":
    unittest.main()
