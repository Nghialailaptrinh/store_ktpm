#!/bin/sh
set -eu

# Creates a dedicated least-privilege replication user on MySQL Primary when MYSQL_REPLICA_PASSWORD is set.
if [ -n "${MYSQL_REPLICA_PASSWORD:-}" ]; then
  MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot <<SQL
CREATE USER IF NOT EXISTS 'replicator'@'%' IDENTIFIED WITH caching_sha2_password BY '${MYSQL_REPLICA_PASSWORD}';
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'replicator'@'%';
FLUSH PRIVILEGES;
SQL
fi
