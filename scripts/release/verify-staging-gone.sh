#!/usr/bin/env bash
# Prove a run-scoped staging repository is no longer publicly readable.
set -euo pipefail

staging_base="${1:?usage: verify-staging-gone.sh <staging-base-url> <version>}"
version="${2:?usage: verify-staging-gone.sh <staging-base-url> <version>}"
wait_seconds="${STAGING_GONE_WAIT_SECONDS:-300}"
poll_seconds="${STAGING_GONE_POLL_SECONDS:-10}"
[[ "$wait_seconds" =~ ^[0-9]+$ ]] || {
  echo "::error::STAGING_GONE_WAIT_SECONDS must be a non-negative integer" >&2
  exit 1
}
[[ "$poll_seconds" =~ ^[1-9][0-9]*$ ]] || {
  echo "::error::STAGING_GONE_POLL_SECONDS must be a positive integer" >&2
  exit 1
}

urls=(
  "$staging_base/singularity-todo.repo"
  "$staging_base/RPM-GPG-KEY-singularity"
  "$staging_base/x86_64/repodata/repomd.xml"
  "$staging_base/x86_64/repodata/repomd.xml.asc"
)
if [ -n "$version" ]; then
  urls+=("$staging_base/x86_64/singularity-$version-linux-x64.rpm")
fi

# Duplicate the exact public artifact set the smoke read. A 404 on repomd.xml
# alone is not enough: a cached RPM can still be downloadable after the index
# is gone, which is precisely the failed-package state this cleanup exists to
# prevent.

deadline=$((SECONDS + wait_seconds))
last_status=""
while (( SECONDS <= deadline )); do
  all_gone=true
  for url in "${urls[@]}"; do
    status=$(curl \
      --silent \
      --show-error \
      --location \
      --proto '=https' \
      --proto-redir '=https' \
      --max-redirs 0 \
      --connect-timeout 10 \
      --max-time 30 \
      --output /dev/null \
      --write-out '%{http_code}' \
      "$url" || true)
    if [ "$status" != 404 ] && [ "$status" != 410 ]; then
      all_gone=false
      last_status="$url (HTTP ${status:-unknown})"
      break
    fi
  done
  if [ "$all_gone" = true ]; then
    echo "staging URLs are gone under $staging_base"
    exit 0
  fi
  if (( SECONDS >= deadline )); then
    break
  fi
  sleep "$poll_seconds"
done

echo "::error::staging URL was not confirmed absent within the timeout: ${last_status:-unknown}" >&2
exit 1
