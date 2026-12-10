#!/bin/sh
# Sourced or executed by mysql:8.4 /usr/local/bin/docker-entrypoint.sh.
# Must run inside a subshell so `set -eu` never mutates the parent entrypoint shell options
# (which accesses unset variables such as MYSQL_ONETIME_PASSWORD).

(
  set -eu

  if [ -n "${MYSQL_REPLICA_PASSWORD:-}" ]; then
    escaped_pw=$(printf '%s' "$MYSQL_REPLICA_PASSWORD" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
    MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot <<SQL
CREATE USER IF NOT EXISTS 'replicator'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_pw}';
ALTER USER 'replicator'@'%' IDENTIFIED WITH caching_sha2_password BY '${escaped_pw}';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'replicator'@'%';
FLUSH PRIVILEGES;
SQL
  fi
)
