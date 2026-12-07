#!/usr/bin/env bash
# Prove production is back at the repository tree saved before promotion.
set -euo pipefail

production_base="${1:?usage: verify-production-rollback.sh <production-base-url> <backup-dir> <failed-version>}"
backup_dir="${2:?usage: verify-production-rollback.sh <production-base-url> <backup-dir> <failed-version>}"
failed_version="${3:?usage: verify-production-rollback.sh <production-base-url> <backup-dir> <failed-version>}"
failed_rpm_url="${FAILED_RPM_URL:-https://github.com/gazon1/sing/releases/download/internal-rpm-payload/singularity-$failed_version-linux-x64.rpm}"
wait_seconds="${ROLLBACK_WAIT_SECONDS:-300}"
poll_seconds="${ROLLBACK_POLL_SECONDS:-10}"
[[ "$wait_seconds" =~ ^[0-9]+$ ]] || {
  echo "::error::ROLLBACK_WAIT_SECONDS must be a non-negative integer" >&2
  exit 1
}
[[ "$poll_seconds" =~ ^[1-9][0-9]*$ ]] || {
  echo "::error::ROLLBACK_POLL_SECONDS must be a positive integer" >&2
  exit 1
}
[ -f "$backup_dir/existed" ] || {
  echo "::error::previous-production marker is missing: $backup_dir/existed" >&2
  exit 1
}

existed="$(cat "$backup_dir/existed")"
if [ "$existed" != true ]; then
  # The repository did not exist before this release. Rolling back means making
  # every public repository artifact absent again.
  exec bash "$(dirname "$0")/verify-staging-gone.sh" "$production_base" "$failed_version"
fi

expected_repo="$backup_dir/rpm/singularity-todo.repo"
expected_key="$backup_dir/rpm/RPM-GPG-KEY-singularity"
expected_repomd="$backup_dir/rpm/x86_64/repodata/repomd.xml"
expected_signature="$backup_dir/rpm/x86_64/repodata/repomd.xml.asc"
for path in "$expected_repo" "$expected_key" "$expected_repomd" "$expected_signature"; do
  [ -f "$path" ] || {
    echo "::error::previous production tree is missing $path" >&2
    exit 1
  }
done

repo_url="$production_base/singularity-todo.repo"
key_url="$production_base/RPM-GPG-KEY-singularity"
repomd_url="$production_base/x86_64/repodata/repomd.xml"
signature_url="$repomd_url.asc"
observed_dir="$(mktemp -d)"
trap 'rm -rf -- "$observed_dir"' EXIT

fetch_to() {
  curl \
    --fail \
    --silent \
    --show-error \
    --location \
    --proto '=https' \
    --proto-redir '=https' \
    --max-redirs 0 \
    --connect-timeout 10 \
    --max-time 30 \
    --output "$2" \
    "$1"
}

deadline=$((SECONDS + wait_seconds))
last_mismatch=""
while (( SECONDS <= deadline )); do
  # A failed fetch must not leave the previous attempt's body behind and look
  # like a successful match. The metadata glob is intentionally absent-safe.
  rm -f -- "$observed_dir/singularity-todo.repo" \
    "$observed_dir/RPM-GPG-KEY-singularity" \
    "$observed_dir/repomd.xml" \
    "$observed_dir/repomd.xml.asc" \
    "$observed_dir/metadata.tsv"
  find "$observed_dir" -maxdepth 1 -type f -name 'metadata-*' -delete
    observed_repo="$observed_dir/singularity-todo.repo"
  observed_key="$observed_dir/RPM-GPG-KEY-singularity"
  observed_repomd="$observed_dir/repomd.xml"
  observed_signature="$observed_dir/repomd.xml.asc"
  if fetch_to "$repo_url" "$observed_repo" \
    && fetch_to "$key_url" "$observed_key" \
    && fetch_to "$repomd_url" "$observed_repomd" \
    && fetch_to "$signature_url" "$observed_signature" \
    && cmp -s "$observed_repo" "$expected_repo" \
    && cmp -s "$observed_key" "$expected_key" \
    && cmp -s "$observed_repomd" "$expected_repomd" \
    && cmp -s "$observed_signature" "$expected_signature"; then
    rollback_gnupg="$observed_dir/gnupg"
    mkdir -p "$rollback_gnupg"
    chmod 700 "$rollback_gnupg"
    if ! gpg --batch --homedir "$rollback_gnupg" \
      --import "$observed_key" >/dev/null 2>&1 \
      || ! gpg --batch --homedir "$rollback_gnupg" --verify \
        "$observed_signature" "$observed_repomd" >/dev/null 2>&1; then
      echo "::error::the restored repomd.xml signature is not valid in the release keyring" >&2
      exit 1
    fi

    # repomd.xml is the index of the repository. Fetch every metadata file it
    # names and compare the bytes against the checksum in that same index.
    python3 - "$observed_repomd" "$production_base/x86_64/" > "$observed_dir/metadata.tsv" <<'PY'
import sys
import xml.etree.ElementTree as ET
from urllib.parse import urljoin, urlparse

repomd = sys.argv[1]
repo_base = sys.argv[2]
root = ET.parse(repomd).getroot()
rows = []
for data in root:
    if data.tag.rsplit("}", 1)[-1] != "data":
        continue
    location = next(
        (child for child in data if child.tag.rsplit("}", 1)[-1] == "location"),
        None,
    )
    checksum = next(
        (child for child in data if child.tag.rsplit("}", 1)[-1] == "checksum"),
        None,
    )
    if location is None or checksum is None:
        raise SystemExit("repomd.xml data entry has no location or checksum")
    href = location.get("href", "")
    kind = checksum.get("type", "")
    value = (checksum.text or "").strip()
    url = urljoin(repo_base, href)
    parsed = urlparse(url)
    if parsed.scheme != "https" or not parsed.netloc:
        raise SystemExit(f"metadata URL is not HTTPS: {url}")
    if kind not in {"sha256", "sha512"} or not value:
        raise SystemExit(f"unsupported checksum for {href}: {kind!r}")
    rows.append((kind, value, url))
if not rows:
    raise SystemExit("repomd.xml names no metadata files")
for row in rows:
    print("\t".join(row))
PY
    metadata_complete=true
    while IFS=$'\t' read -r checksum_kind checksum_value metadata_url; do
      metadata_file="$observed_dir/metadata-$(printf '%s' "$metadata_url" | sha256sum | cut -c1-16)"
      if ! fetch_to "$metadata_url" "$metadata_file"; then
        last_mismatch="metadata fetch failed: $metadata_url"
        metadata_complete=false
        break
      fi
      checksum_cmd="${checksum_kind}sum"
      observed_checksum=$("$checksum_cmd" "$metadata_file" | awk '{print $1}')
      if [ "$observed_checksum" != "$checksum_value" ]; then
        last_mismatch="metadata checksum mismatch: $metadata_url"
        metadata_complete=false
        break
      fi
    done < "$observed_dir/metadata.tsv"
    if [ "$metadata_complete" != true ]; then
      if (( SECONDS >= deadline )); then
        break
      fi
      sleep "$poll_seconds"
      continue
    fi

    # DNF makecache is the package-manager proof: it fetches the repository
    # through the restored .repo with gpgcheck=1 and repo_gpgcheck=1, and does
    # not install or upgrade anything.
    # Rewrite baseurl/gpgkey to the exact URL being verified. The backup may have
    # been created while the .repo named a staging URL, and the test must not
    # silently exercise that host instead of production.
    dnf_repo="$observed_dir/singularity-todo.repo"
    sed "s#^baseurl=.*#baseurl=$production_base/x86_64/#; s#^gpgkey=.*#gpgkey=$key_url#" \
      "$observed_repo" > "$dnf_repo"
    if ! docker run --rm \
      -v "$dnf_repo:/etc/yum.repos.d/singularity-todo.repo:ro" \
      fedora:45 dnf makecache --refresh -y \
        --disablerepo='*' --enablerepo=singularity-todo \
        --setopt=skip_if_unavailable=False >/dev/null 2>&1; then
      last_mismatch="dnf makecache failed against the restored production repository"
      if (( SECONDS >= deadline )); then
        break
      fi
      sleep "$poll_seconds"
      continue
    fi

    # Release assets legitimately redirect to release-assets.githubusercontent.com;
    # still forbid any downgrade away from HTTPS.
    failed_rpm_status=$(curl \
      --silent \
      --show-error \
      --location \
      --proto '=https' \
      --proto-redir '=https' \
      --max-redirs 5 \
      --connect-timeout 10 \
      --max-time 30 \
      --output /dev/null \
      --write-out '%{http_code}' \
      "$failed_rpm_url" || true)
    if [ "$failed_rpm_status" = 404 ] || [ "$failed_rpm_status" = 410 ]; then
      echo "production rollback is live: $production_base"
      exit 0
    fi
    echo "production metadata is back to the saved tree, but the failed RPM is still public: $failed_rpm_url (HTTP ${failed_rpm_status:-unknown})" >&2
    last_mismatch="the failed RPM is still public: $failed_rpm_url (HTTP ${failed_rpm_status:-unknown})"
  else
    last_mismatch="the public repository does not match the saved production tree"
  fi
  if (( SECONDS >= deadline )); then
    break
  fi
  sleep "$poll_seconds"
done

echo "::error::production rollback was not confirmed within the timeout: $last_mismatch" >&2
exit 1
