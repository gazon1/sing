#!/usr/bin/env bash
# Run the Fedora HTTPS clean-install/upgrade smoke against one repository URL.
#
# The release job runs this twice: once against a run-scoped staging tree and
# once against the promoted production tree. Using one script for both is what
# makes "the staged bytes and the production bytes passed the same test" true
# rather than a claim.
set -euo pipefail

repo_root="${1:?usage: smoke-rpm-repository.sh <repository-root-url>}"
: "${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is required}"
: "${EXPECT_VERSION:?EXPECT_VERSION is required}"
: "${EXPECT_VERSION_CODE:?EXPECT_VERSION_CODE is required}"
: "${EXPECTED_REPOMD:?EXPECTED_REPOMD is required}"

repomd_wait_seconds="${REPOMD_WAIT_SECONDS:-300}"
repomd_poll_seconds="${REPOMD_POLL_SECONDS:-10}"
[[ "$repomd_wait_seconds" =~ ^[0-9]+$ ]] || {
  echo "::error::REPOMD_WAIT_SECONDS must be a non-negative integer" >&2
  exit 1
}
[[ "$repomd_poll_seconds" =~ ^[1-9][0-9]*$ ]] || {
  echo "::error::REPOMD_POLL_SECONDS must be a positive integer" >&2
  exit 1
}
[ -f "$EXPECTED_REPOMD" ] || {
  echo "::error::expected local repomd.xml is missing: $EXPECTED_REPOMD" >&2
  exit 1
}
# raw.githubusercontent.com can serve the previous gh-pages commit with HTTP 200
# for a short time after a deploy. A 200 is not proof that the new metadata is
# live, so wait for the remote repomd.xml to match the metadata we promoted.
# This is bounded: a genuinely stale or wrong repository still fails the smoke.
remote_repomd="$RUNNER_TEMP/observed-repomd.xml"
deadline=$((SECONDS + repomd_wait_seconds))
metadata_live=false
while (( SECONDS <= deadline )); do
  # Drop a stale body before each attempt so a failed fetch cannot leave the
  # previous attempt's bytes looking like a matching response.
  rm -f -- "$remote_repomd"
  if curl \
    --fail \
    --silent \
    --show-error \
    --location \
    --proto '=https' \
    --proto-redir '=https' \
    --max-redirs 0 \
    --connect-timeout 10 \
    --max-time 30 \
    --output "$remote_repomd" \
    "$repo_root/x86_64/repodata/repomd.xml"; then
    if cmp -s "$remote_repomd" "$EXPECTED_REPOMD"; then
      metadata_live=true
      break
    fi
  fi
  if (( SECONDS >= deadline )); then
    break
  fi
  sleep "$repomd_poll_seconds"
done
if [ "$metadata_live" != true ]; then
  echo "::error::timed out after ${repomd_wait_seconds}s waiting for $repo_root to serve the expected repomd.xml" >&2
  exit 1
fi
echo "HTTPS repository metadata is live: $repo_root"

previous_dir="$RUNNER_TEMP/previous-rpm-$(printf '%s' "$repo_root" | sha256sum | cut -c1-12)"
mkdir -p "$previous_dir"

previous_rpm=""
previous_tag=$(gh release list --exclude-drafts --limit 100 --json tagName \
  --jq '[.[] | select(.tagName | startswith("v"))][0].tagName // ""')
if [ -n "$previous_tag" ] && [ "$previous_tag" != "${GITHUB_REF_NAME:-}" ]; then
  has_previous_rpm=$(gh release view "$previous_tag" --json assets \
    --jq '[.assets[].name | select(endswith("-linux-x64.rpm"))] | length')
  if [ "$has_previous_rpm" -gt 0 ]; then
    gh release download "$previous_tag" --pattern '*-linux-x64.rpm' \
      --dir "$previous_dir" --clobber
    shopt -s nullglob
    rpms=("$previous_dir"/*.rpm)
    previous_rpm="/previous/${rpms[0]##*/}"
  fi
fi

docker run --rm \
  -v "$GITHUB_WORKSPACE/scripts/release:/scripts:ro" \
  -v "$previous_dir:/previous:ro" \
  -e REPO_ROOT="$repo_root" \
  -e EXPECT_VERSION="$EXPECT_VERSION" \
  -e EXPECT_VERSION_CODE="$EXPECT_VERSION_CODE" \
  -e TEST_USER=singtest \
  -e TEST_HOME=/home/singtest \
  -e PREVIOUS_RPM="$previous_rpm" \
  fedora:45 bash -c \
  'dnf install -y python3 curl util-linux >/tmp/bootstrap.log 2>&1 || { cat /tmp/bootstrap.log; exit 1; }; useradd --create-home --shell /bin/bash singtest || exit 1; exec python3 /scripts/verify-rpm-repository.py'
