#!/bin/sh
# Idempotent MySQL 8.4 Primary -> Replica cluster bootstrap & existing-Primary upgrade utility (H06 & H02.4.4).
# Supports BOTH:
#   Case A: Fresh Primary + Fresh Replica
#   Case B: Existing Single-DB Primary (with pre-existing Flyway schema/orders & even purged binlogs) + Fresh Replica
#
# Safety guardrails:
#   1. Isolated inside a subshell so `set -eu` never leaks if sourced.
#   2. Refuses to run on Primary (`@@GLOBAL.server_id = 1`).
#   3. Refuses to wipe GTIDs if local `single_store_team` already contains user tables.
#   4. Never resets Primary, never drops application user, never logs secrets, and uses `CREATE USER IF NOT EXISTS`
#      so existing replication credentials are never unexpectedly rotated.

(
  set -eu

  if [ -z "${MYSQL_REPLICA_PASSWORD:-}" ]; then
    echo "ERROR: MYSQL_REPLICA_PASSWORD is required to provision mysql-replica" >&2
    exit 1
  fi

  primary_host="${MYSQL_PRIMARY_HOST:-mysql}"
  primary_port="${MYSQL_PRIMARY_PORT:-3306}"
  app_db="${MYSQL_APP_DATABASE:-single_store_team}"
  monitor_raw="${MYSQL_REPLICA_MONITOR_PASSWORD:-$MYSQL_REPLICA_PASSWORD}"

  escaped_rep_pw=$(printf '%s' "$MYSQL_REPLICA_PASSWORD" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
  escaped_mon_pw=$(printf '%s' "$monitor_raw" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")

  # Decide local connection mode: socket during docker-entrypoint-initdb.d, TCP if invoked post-start
  local_conn="--protocol=socket"
  if ! MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot -e "SELECT 1" >/dev/null 2>&1; then
    local_conn="--protocol=tcp -h127.0.0.1"
  fi

  # Guardrail 1: NEVER execute replica reset logic on server_id=1 (Primary)
  local_server_id=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql $local_conn -uroot -N -e "SELECT @@GLOBAL.server_id")
  if [ "$local_server_id" = "1" ]; then
    echo "ERROR: Refusing to run replica provisioning on Primary (server_id=1)" >&2
    exit 1
  fi

  # Step 1: Idempotently provision least-privilege 'replicator' & 'replica_monitor' on Primary
  # Safe to re-run at any time; handles Case B where Primary started earlier in Single-DB mode.
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=tcp --get-server-public-key \
    -h"$primary_host" -P"$primary_port" -uroot <<SQL
CREATE DATABASE IF NOT EXISTS \`${app_db}\`;
CREATE USER IF NOT EXISTS 'replicator'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_rep_pw}';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'replicator'@'%';
CREATE USER IF NOT EXISTS 'replica_monitor'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_mon_pw}';
GRANT REPLICATION CLIENT ON *.* TO 'replica_monitor'@'%';
GRANT SELECT ON \`${app_db}\`.* TO 'replica_monitor'@'%';
FLUSH PRIVILEGES;
SQL

  # Guardrail 2: NEVER reset GTIDs if local replica database already holds user tables
  existing_tables=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql $local_conn -uroot -N -e \
    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${app_db}'")
  if [ "${existing_tables:-0}" != "0" ]; then
    echo "INFO: Local replica schema '${app_db}' already has ${existing_tables} tables; skipping destructive GTID reset." >&2
    exit 0
  fi

  # Step 2: Create local least-privilege accounts on Replica with sql_log_bin=0 (zero local divergent GTIDs)
  local_app_user_sql=""
  if [ -n "${MYSQL_APP_USER:-}" ] && [ -n "${MYSQL_APP_PASSWORD:-}" ]; then
    escaped_app_user=$(printf '%s' "$MYSQL_APP_USER" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
    escaped_app_pw=$(printf '%s' "$MYSQL_APP_PASSWORD" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
    local_app_user_sql="CREATE USER IF NOT EXISTS '${escaped_app_user}'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_app_pw}'; GRANT SELECT, INSERT, UPDATE, DELETE ON \`${app_db}\`.* TO '${escaped_app_user}'@'%';"
  fi

  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql $local_conn -uroot <<SQL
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

  # Step 3: Stream consistent MVCC snapshot + exact GTID_PURGED position from Primary
  # Works seamlessly even when Primary already contains production data and has purged older binary logs!
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump --protocol=tcp --get-server-public-key \
    -h"$primary_host" -P"$primary_port" -uroot \
    --databases "$app_db" \
    --single-transaction \
    --triggers \
    --routines \
    --events \
    --set-gtid-purged=ON \
    | MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql $local_conn -uroot

  # Step 4: Activate GTID auto-position replication and persist super_read_only across restarts
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql $local_conn -uroot <<SQL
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
)
