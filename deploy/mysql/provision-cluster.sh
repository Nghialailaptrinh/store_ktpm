#!/bin/sh
# Idempotent, fail-closed MySQL 8.4 Primary -> Replica cluster bootstrap utility (H06, H02.4.4, R03).
# Supports:
#   Case A: Fresh Primary + Fresh Replica
#   Case B: Existing Single-DB Primary (with pre-existing Flyway schema/orders & purged binlogs) + Fresh Replica
#   Case C: Restart / re-entry verification on an already-provisioned Replica (rejects partial/failed state)
#
# Data-safety invariants (R03):
#   1. Isolated inside a subshell so `set -eu` and `exit` never leak into docker-entrypoint.sh (F01).
#   2. Refuses to run on Primary (`@@GLOBAL.server_id = 1`); never resets Primary binlogs/GTIDs or drops data.
#   3. Exports snapshot via `mktemp` (`umask 077`) with `trap` cleanup instead of `mysqldump | mysql`,
#      verifying BOTH `mysqldump` exit status AND `-- Dump completed` trailer before importing a single byte.
#   4. Tracks bootstrap state (`IN_PROGRESS` / `FAILED` / `COMPLETED`) and validates schema count, GTID state,
#      replication IO/SQL threads, and `read_only=1` + `super_read_only=1` so partial imports NEVER pass silently.

(
  set -eu

  if [ -z "${MYSQL_REPLICA_PASSWORD:-}" ]; then
    echo "ERROR: MYSQL_REPLICA_PASSWORD is required to provision mysql-replica" >&2
    exit 1
  fi

  rep_pw_bytes=$(printf '%s' "$MYSQL_REPLICA_PASSWORD" | wc -c | tr -d ' \t\r\n')
  if [ "$rep_pw_bytes" -gt 32 ]; then
    echo "ERROR: MYSQL_REPLICA_PASSWORD exceeds MySQL CHANGE REPLICATION SOURCE maximum length of 32 bytes (got ${rep_pw_bytes} bytes); refusing to truncate." >&2
    exit 1
  fi

  mysql_bin="${MYSQL_BIN:-mysql}"
  mysqldump_bin="${MYSQLDUMP_BIN:-mysqldump}"
  primary_host="${MYSQL_PRIMARY_HOST:-mysql}"
  primary_port="${MYSQL_PRIMARY_PORT:-3306}"
  app_db="${MYSQL_APP_DATABASE:-single_store_team}"
  monitor_raw="${MYSQL_REPLICA_MONITOR_PASSWORD:-$MYSQL_REPLICA_PASSWORD}"
  state_file="${BOOTSTRAP_STATE_FILE:-/var/lib/mysql/.store_ktpm_replica_bootstrap_state}"
  tmp_dir="${BOOTSTRAP_TMP_DIR:-/tmp}"

  escaped_rep_pw=$(printf '%s' "$MYSQL_REPLICA_PASSWORD" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
  escaped_mon_pw=$(printf '%s' "$monitor_raw" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")

  # Decide local connection mode: socket during docker-entrypoint-initdb.d, TCP if invoked post-start
  local_conn="--protocol=socket"
  if ! MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" --protocol=socket -uroot -e "SELECT 1" >/dev/null 2>&1; then
    local_conn="--protocol=tcp -h127.0.0.1"
  fi

  # Guardrail 1: NEVER execute replica provisioning or reset logic on server_id=1 (Primary)
  local_server_id=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -N -e "SELECT @@GLOBAL.server_id")
  if [ "$local_server_id" = "1" ]; then
    echo "ERROR: Refusing to run replica provisioning on Primary (server_id=1)" >&2
    exit 1
  fi

  existing_tables=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -N -e \
    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${app_db}'")

  boot_state=""
  if [ -f "$state_file" ]; then
    boot_state=$(tr -d ' \t\r\n' <"$state_file")
  fi

  # Guardrail 2A: Reject interrupted or failed bootstrap state immediately (never report false PASS or wipe data)
  if [ "$boot_state" = "IN_PROGRESS" ] || [ "$boot_state" = "FAILED" ]; then
    echo "ERROR: Replica bootstrap state is '${boot_state}' (tables=${existing_tables:-0}); previous bootstrap was incomplete. Recreate ONLY the replica volume." >&2
    exit 1
  fi

  # Step 1: Idempotently ensure least-privilege 'replicator' & 'replica_monitor' exist on Primary
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" --protocol=tcp --get-server-public-key \
    -h"$primary_host" -P"$primary_port" -uroot <<SQL
CREATE DATABASE IF NOT EXISTS \`${app_db}\`;
CREATE USER IF NOT EXISTS 'replicator'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_rep_pw}';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'replicator'@'%';
CREATE USER IF NOT EXISTS 'replica_monitor'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_mon_pw}';
GRANT REPLICATION CLIENT ON *.* TO 'replica_monitor'@'%';
GRANT SELECT ON \`${app_db}\`.* TO 'replica_monitor'@'%';
FLUSH PRIVILEGES;
SQL

  primary_tables=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" --protocol=tcp --get-server-public-key \
    -h"$primary_host" -P"$primary_port" -uroot -N -e \
    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${app_db}'")

  # Guardrail 2B: If tables already exist on Replica, verify completeness & live replication instead of assuming healthy
  if [ "${existing_tables:-0}" != "0" ]; then
    if [ "${primary_tables:-0}" -gt 0 ] && [ "${existing_tables:-0}" -lt "${primary_tables:-0}" ]; then
      echo "ERROR: Partial replica schema detected (${existing_tables}/${primary_tables} tables) without COMPLETED state; failing closed." >&2
      exit 1
    fi

    rep_check=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -e "SHOW REPLICA STATUS\G" || true)
    if ! printf '%s\n' "$rep_check" | grep -q "Auto_Position: 1"; then
      echo "ERROR: Replica holds ${existing_tables} pre-existing tables in '${app_db}' without GTID Auto_Position configured; refusing destructive reset." >&2
      exit 1
    fi

    if ! printf '%s\n' "$rep_check" | grep -q "Replica_IO_Running: Yes" || ! printf '%s\n' "$rep_check" | grep -q "Replica_SQL_Running: Yes"; then
      MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -e "START REPLICA;" >/dev/null 2>&1 || true
    fi

    ready_ok="0"
    attempt=0
    while [ "$attempt" -lt 15 ]; do
      rep_check=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -e "SHOW REPLICA STATUS\G" || true)
      if printf '%s\n' "$rep_check" | grep -q "Replica_IO_Running: Yes" \
        && printf '%s\n' "$rep_check" | grep -q "Replica_SQL_Running: Yes" \
        && printf '%s\n' "$rep_check" | grep -q "Last_IO_Errno: 0" \
        && printf '%s\n' "$rep_check" | grep -q "Last_SQL_Errno: 0"; then
        ready_ok="1"
        break
      fi
      attempt=$((attempt + 1))
      sleep 1
    done

    if [ "$ready_ok" != "1" ]; then
      echo "ERROR: Existing replica failed replication thread health verification." >&2
      exit 1
    fi

    MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -e \
      "SET PERSIST read_only = ON; SET PERSIST super_read_only = ON;"
    ro_flags=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -N -e \
      "SELECT CONCAT(@@GLOBAL.read_only, ':', @@GLOBAL.super_read_only)")
    if [ "$ro_flags" != "1:1" ]; then
      echo "ERROR: Replica failed to enforce read_only/super_read_only (got ${ro_flags})." >&2
      exit 1
    fi

    (umask 077 && printf 'COMPLETED\n' >"$state_file") 2>/dev/null || true
    echo "INFO: Verified existing replica '${app_db}' (${existing_tables} tables, GTID replication active, super_read_only=1)." >&2
    exit 0
  fi

  # Fresh bootstrap starts here: mark IN_PROGRESS and allocate 0600 temporary snapshot file with trap cleanup
  (umask 077 && printf 'IN_PROGRESS\n' >"$state_file")
  old_umask=$(umask)
  umask 077
  snapshot_file=$(mktemp "${tmp_dir}/replica-snapshot.XXXXXX")
  umask "$old_umask"
  trap 'rm -f "$snapshot_file"' EXIT INT TERM HUP

  # Step 2: Create local least-privilege accounts on Replica with sql_log_bin=0 (zero local divergent GTIDs)
  local_app_user_sql=""
  if [ -n "${MYSQL_APP_USER:-}" ] && [ -n "${MYSQL_APP_PASSWORD:-}" ]; then
    escaped_app_user=$(printf '%s' "$MYSQL_APP_USER" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
    escaped_app_pw=$(printf '%s' "$MYSQL_APP_PASSWORD" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
    local_app_user_sql="CREATE USER IF NOT EXISTS '${escaped_app_user}'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_app_pw}'; GRANT SELECT, INSERT, UPDATE, DELETE ON \`${app_db}\`.* TO '${escaped_app_user}'@'%';"
  fi

  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot <<SQL
SET GLOBAL super_read_only = OFF;
SET GLOBAL read_only = OFF;
STOP REPLICA;
RESET REPLICA ALL;
SET SESSION sql_log_bin = 0;
CREATE DATABASE IF NOT EXISTS \`${app_db}\`;
CREATE USER IF NOT EXISTS 'replica_monitor'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_mon_pw}';
GRANT REPLICATION CLIENT ON *.* TO 'replica_monitor'@'%';
GRANT SELECT ON \`${app_db}\`.* TO 'replica_monitor'@'%';
${local_app_user_sql}
FLUSH PRIVILEGES;
SET SESSION sql_log_bin = 1;
RESET BINARY LOGS AND GTIDS;
SQL

  # Step 3A: Export consistent MVCC + GTID snapshot to temporary file (captures mysqldump exit code directly)
  if ! MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysqldump_bin" --protocol=tcp --get-server-public-key \
    -h"$primary_host" -P"$primary_port" -uroot \
    --databases "$app_db" \
    --single-transaction \
    --triggers \
    --routines \
    --events \
    --set-gtid-purged=ON >"$snapshot_file"; then
    (umask 077 && printf 'FAILED\n' >"$state_file") 2>/dev/null || true
    echo "ERROR: mysqldump snapshot export from Primary failed; aborting before import." >&2
    exit 1
  fi

  # Step 3B: Verify snapshot file is non-empty and contains mysqldump completion trailer before importing
  if [ ! -s "$snapshot_file" ] || ! tail -n 5 "$snapshot_file" | grep -q "Dump completed"; then
    (umask 077 && printf 'FAILED\n' >"$state_file") 2>/dev/null || true
    echo "ERROR: Snapshot file is empty or truncated (missing 'Dump completed' footer); aborting before import." >&2
    exit 1
  fi

  # Step 3C: Import validated snapshot into local Replica and verify import exit status
  if ! MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot <"$snapshot_file"; then
    (umask 077 && printf 'FAILED\n' >"$state_file") 2>/dev/null || true
    echo "ERROR: Snapshot import into Replica failed; replication will NOT be started." >&2
    exit 1
  fi
  rm -f "$snapshot_file"

  # Step 3D: Validate imported schema count and GTID state against Primary
  imported_tables=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -N -e \
    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${app_db}'")
  if [ "${primary_tables:-0}" -gt 0 ] && [ "${imported_tables:-0}" -lt "${primary_tables:-0}" ]; then
    (umask 077 && printf 'FAILED\n' >"$state_file") 2>/dev/null || true
    echo "ERROR: Imported table count (${imported_tables}) is less than Primary (${primary_tables})." >&2
    exit 1
  fi

  primary_gtid=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" --protocol=tcp --get-server-public-key \
    -h"$primary_host" -P"$primary_port" -uroot -N -e "SELECT @@GLOBAL.gtid_executed" | tr -d ' \t\r\n')
  replica_gtid=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -N -e \
    "SELECT @@GLOBAL.gtid_executed" | tr -d ' \t\r\n')
  if [ -n "$primary_gtid" ] && [ -z "$replica_gtid" ]; then
    (umask 077 && printf 'FAILED\n' >"$state_file") 2>/dev/null || true
    echo "ERROR: Primary has executed GTIDs but Replica GTID set is empty after snapshot import." >&2
    exit 1
  fi

  # Step 4: Activate GTID auto-position replication, verify IO/SQL threads, and persist super_read_only
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot <<SQL
CHANGE REPLICATION SOURCE TO
  SOURCE_HOST='${primary_host}',
  SOURCE_PORT=${primary_port},
  SOURCE_USER='replicator',
  SOURCE_PASSWORD='${escaped_rep_pw}',
  SOURCE_AUTO_POSITION=1,
  GET_SOURCE_PUBLIC_KEY=1;
START REPLICA;
SET PERSIST read_only = ON;
SET PERSIST super_read_only = ON;
SQL

  rep_ready="0"
  attempt=0
  while [ "$attempt" -lt 20 ]; do
    rep_status=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -e "SHOW REPLICA STATUS\G" || true)
    if printf '%s\n' "$rep_status" | grep -q "Replica_IO_Running: Yes" \
      && printf '%s\n' "$rep_status" | grep -q "Replica_SQL_Running: Yes" \
      && printf '%s\n' "$rep_status" | grep -q "Last_IO_Errno: 0" \
      && printf '%s\n' "$rep_status" | grep -q "Last_SQL_Errno: 0"; then
      rep_ready="1"
      break
    fi
    attempt=$((attempt + 1))
    sleep 1
  done

  if [ "$rep_ready" != "1" ]; then
    (umask 077 && printf 'FAILED\n' >"$state_file") 2>/dev/null || true
    echo "ERROR: Replica IO/SQL replication threads did not reach healthy state after START REPLICA." >&2
    exit 1
  fi

  ro_flags=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" "$mysql_bin" $local_conn -uroot -N -e \
    "SELECT CONCAT(@@GLOBAL.read_only, ':', @@GLOBAL.super_read_only)")
  if [ "$ro_flags" != "1:1" ]; then
    (umask 077 && printf 'FAILED\n' >"$state_file") 2>/dev/null || true
    echo "ERROR: Replica failed to enforce read_only=1 and super_read_only=1 (got ${ro_flags})." >&2
    exit 1
  fi

  (umask 077 && printf 'COMPLETED\n' >"$state_file")
)
