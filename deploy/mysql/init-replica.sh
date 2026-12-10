#!/bin/sh
# Isolated in a subshell so `set -eu` never leaks into mysql docker-entrypoint.sh if sourced.

(
  set -eu

  if [ -n "${MYSQL_REPLICA_PASSWORD:-}" ]; then
    escaped_pw=$(printf '%s' "$MYSQL_REPLICA_PASSWORD" | sed "s/\\\\/\\\\\\\\/g; s/'/''/g")
    MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot <<SQL
STOP REPLICA;
RESET REPLICA ALL;
CHANGE REPLICATION SOURCE TO
  SOURCE_HOST='${MYSQL_PRIMARY_HOST:-mysql}',
  SOURCE_PORT=${MYSQL_PRIMARY_PORT:-3306},
  SOURCE_USER='replicator',
  SOURCE_PASSWORD='${escaped_pw}',
  SOURCE_AUTO_POSITION=1,
  GET_SOURCE_PUBLIC_KEY=1;
START REPLICA;
SET GLOBAL read_only = ON;
SET GLOBAL super_read_only = ON;
SQL
  fi
)
