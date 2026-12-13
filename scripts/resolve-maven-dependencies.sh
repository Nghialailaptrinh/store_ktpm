#!/usr/bin/env bash
set -euo pipefail

# Prefetch all Maven project dependencies and lifecycle plugins (including maven-clean-plugin:3.4.1,
# resources, compiler, surefire + JUnitPlatformProvider, jar, spring-boot, and failsafe) WITHOUT
# running any business unit or integration tests.
# Bounded outer retries apply ONLY to transient repository download / HTTP 429 / 5xx transport errors.

m2_repo="${MAVEN_USER_HOME:-${HOME}/.m2}/repository"

clean_negative_cache_markers() {
  if [[ -d "$m2_repo" ]]; then
    find "$m2_repo" \( -name '*.lastUpdated' -o -name 'resolver-status.properties' \) -delete 2>/dev/null || true
  fi
}

transient_pattern='Status code: 429|Too Many Requests|Status code: 50[234]|Service Unavailable|Gateway Timeout|Could not transfer artifact|PluginResolutionException|PluginContainerException|Non-resolvable parent POM|Connection reset|ConnectTimeoutException|Read timed out|Remote host terminated the handshake'

attempt=0
for base_delay in 0 20 50; do
  attempt=$((attempt + 1))
  if [[ $base_delay -gt 0 ]]; then
    jitter=$((RANDOM % 12))
    sleep "$((base_delay + jitter))"
  fi

  clean_negative_cache_markers

  if output=$(
    bash mvnw -B --no-transfer-progress \
      -Dmaven.artifact.threads=2 \
      -Daether.connector.http.reuseConnections=true \
      -Daether.connector.http.retryHandler.count=8 \
      -Daether.connector.http.retryHandler.interval=4000 \
      -Daether.connector.http.retryHandler.intervalMax=180000 \
      -Daether.connector.http.retryHandler.serviceUnavailable=429,502,503,504 \
      clean verify \
      -Dtest=__PrefetchOnlyNoTest__ \
      -Dit.test=__PrefetchOnlyNoIT__ \
      -DfailIfNoTests=false \
      -Dsurefire.failIfNoSpecifiedTests=false \
      -Dfailsafe.failIfNoSpecifiedTests=false 2>&1
  ); then
    printf '%s\n' "$output"
    rm -rf target
    exit 0
  else
    status=$?
  fi

  printf 'Maven dependency/plugin prefetch attempt %s failed (exit %s):\n%s\n' "$attempt" "$status" "$output" >&2
  if ! grep -Eq "$transient_pattern" <<< "$output"; then
    exit "$status"
  fi
done

echo 'Maven dependency/plugin prefetch failed after 3 bounded transport attempts' >&2
exit 1
