#!/bin/sh
# Sourced or executed once by mysql:8.4 /usr/local/bin/docker-entrypoint.sh on fresh Replica volume init.
# Isolated inside a subshell so `set -eu` never leaks into docker-entrypoint.sh (F01 & H06).

(
  set -eu
  /bin/sh /usr/local/bin/provision-cluster.sh
)
