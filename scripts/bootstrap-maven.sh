#!/usr/bin/env bash
set -euo pipefail

# Only retry transport failures before Maven starts. Never retry the build.
for delay in 0 3 10 20; do
  sleep "$delay"
  if output=$(timeout --kill-after=5s 90s bash mvnw -B -v 2>&1); then
    printf '%s\n' "$output"
    if ! grep -Eq '^Apache Maven 3\.9\.11([[:space:]]|$)' <<< "$output"; then
      echo 'Expected Apache Maven 3.9.11' >&2
      exit 1
    fi
    exit 0
  else
    status=$?
  fi
  printf 'Wrapper exit %s: %s\n' "$status" "$output" >&2
  if [[ $status != 124 && ! $output =~ (wget|curl):\ Failed\ to\ fetch\ https://repo\.maven\.apache\.org/ ]]; then
    exit "$status"
  fi
done
echo 'Maven distribution unavailable after four attempts' >&2
exit 1
