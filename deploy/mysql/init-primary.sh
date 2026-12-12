#!/bin/sh
# Sourced or executed by mysql:8.4 /usr/local/bin/docker-entrypoint.sh on fresh Primary volume init.
# Isolated inside a subshell so `set -eu` never mutates the parent entrypoint shell options (F01).
# Idempotent: uses CREATE USER IF NOT EXISTS without overwriting existing credentials (H06.8.4).

(
  set -eu

  if [ -n "${MYSQL_REPLICA_PASSWORD:-}" ]; then
    rep_pw_bytes=$(printf '%s' "$MYSQL_REPLICA_PASSWORD" | wc -c | tr -d ' \t\r\n')
    if [ "$rep_pw_bytes" -gt 32 ]; then
      echo "ERROR: MYSQL_REPLICA_PASSWORD exceeds MySQL CHANGE REPLICATION SOURCE maximum length of 32 bytes (got ${rep_pw_bytes} bytes); refusing to truncate." >&2
      exit 1
    fi
    escaped_rep_pw=$(printf '%s' "$MYSQL_REPLICA_PASSWORD" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
    monitor_raw="${MYSQL_REPLICA_MONITOR_PASSWORD:-$MYSQL_REPLICA_PASSWORD}"
    escaped_mon_pw=$(printf '%s' "$monitor_raw" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
    app_db="${MYSQL_DATABASE:-single_store_team}"

    MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot <<SQL
CREATE USER IF NOT EXISTS 'replicator'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_rep_pw}';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'replicator'@'%';
CREATE USER IF NOT EXISTS 'replica_monitor'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_mon_pw}';
GRANT REPLICATION CLIENT ON *.* TO 'replica_monitor'@'%';
GRANT SELECT ON \`${app_db}\`.* TO 'replica_monitor'@'%';
FLUSH PRIVILEGES;
SQL
  fi
)
