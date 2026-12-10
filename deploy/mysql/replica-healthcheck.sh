#!/bin/sh
# Verifies real MySQL 8.4 Replica readiness (F03.3.4):
# 1. Process responds
# 2. Replica_IO_Running = Yes AND Replica_SQL_Running = Yes
# 3. Last_IO_Errno = 0 AND Last_SQL_Errno = 0
# 4. read_only = 1 AND super_read_only = 1

(
  set -eu

  status_output=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=tcp -h127.0.0.1 -uroot -e "SHOW REPLICA STATUS\G")
  printf '%s\n' "$status_output" | grep -q "Replica_IO_Running: Yes"
  printf '%s\n' "$status_output" | grep -q "Replica_SQL_Running: Yes"
  printf '%s\n' "$status_output" | grep -q "Last_IO_Errno: 0"
  printf '%s\n' "$status_output" | grep -q "Last_SQL_Errno: 0"

  ro_flags=$(MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=tcp -h127.0.0.1 -uroot -N -e "SELECT CONCAT(@@GLOBAL.read_only, ':', @@GLOBAL.super_read_only)")
  [ "$ro_flags" = "1:1" ]
)
