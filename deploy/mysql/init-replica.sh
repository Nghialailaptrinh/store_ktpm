#!/bin/sh
set -eu

# Configures GTID auto-position replication from mysql (primary) to mysql-replica,
# then locks mysql-replica in super_read_only mode so accidental writes are rejected at engine level.
if [ -n "${MYSQL_REPLICA_PASSWORD:-}" ]; then
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot <<SQL
STOP REPLICA;
CHANGE REPLICATION SOURCE TO
  SOURCE_HOST='mysql',
  SOURCE_PORT=3306,
  SOURCE_USER='replicator',
  SOURCE_PASSWORD='${MYSQL_REPLICA_PASSWORD}',
  SOURCE_AUTO_POSITION=1,
  GET_SOURCE_PUBLIC_KEY=1;
START REPLICA;
SET GLOBAL read_only = ON;
SET GLOBAL super_read_only = ON;
SQL
fi
