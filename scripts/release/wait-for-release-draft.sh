#!/usr/bin/env bash
# wait-for-release-draft.sh — the draft release of a tag, and the wait for it.
#
# Usage:
#   wait-for-release-draft.sh <tag> <sha> [<deadline-seconds>] [<interval-seconds>]
#       Wait until the DRAFT release of <tag> exists at <sha>, and prove it.
#   wait-for-release-draft.sh --check <tag>
#       Ask ONCE what the release of <tag> is:
#         exit 0 — it is a draft of this tag;
#         exit 3 — there is no such release;
#         exit 1 — anything else, and the caller must refuse.
#
# semantic-release creates the tag FIRST and the draft release SECOND: the tag
# push is what starts the release workflow, so the workflow can arrive before
# the draft exists. The wait for that draft is therefore a normal part of the
# publication — bounded, and a refusal when the deadline passes.
#
# What the wait proves, before it lets the publication continue:
#
#   * the release of this tag EXISTS and is a DRAFT — a published release is
#     not a draft, and the release that is acted upon is the one that carries
#     THIS tag, so a release of another tag is never published;
#   * the tag of the checkout still points at the SHA that CI verified — the
#     release belongs to the commit that was released, not to a tag that moved;
#   * the answer came from the GitHub API — an API that cannot answer is a
#     refusal, never a silent pass.
#
# What it never does: it does not create a release, it does not delete one and
# it does not touch the notes. The draft belongs to semantic-release.
#
# A draft release is visible only to a credential with push access. The job
# that WAITS therefore has to hold such a credential — the publisher, which
# holds `contents: write`. A read-only credential sees a 404 for a draft that
# exists and cannot tell it apart from a draft that does not exist yet: that
# is why the read-only job asks with `--check` and leaves the decision to the
# publisher.
#
# The draft is looked for in the LIST of the releases, and not in the release
# of the tag: the endpoint `GET /repos/{owner}/{repo}/releases/tags/{tag}`
# answers for PUBLISHED releases only — a draft is not there, even for a
# credential with push access. That endpoint is therefore a permanent 404 for
# the very thing this script waits for. The list of the releases is the one
# place where a draft is visible to a credential with push access.

set -euo pipefail

#: How long the wait lasts when the caller does not say. semantic-release
#: creates the draft in seconds; ten minutes is a failure, not a wait.
readonly DEFAULT_DEADLINE_SECONDS=600

#: How long the wait sleeps between two attempts.
readonly DEFAULT_INTERVAL_SECONDS=15

#: The exit code of "there is no such release". It is not a failure of the
#: script — it is the answer to the question — so it is its own code.
readonly EXIT_ABSENT=3

usage() {
  echo "usage: wait-for-release-draft.sh <tag> <sha> [<deadline-seconds>] [<interval-seconds>]" >&2
  echo "       wait-for-release-draft.sh --check <tag>" >&2
}

mode="wait"
if [ "${1:-}" = "--check" ]; then
  mode="check"
  shift
fi

tag="${1:-}"
sha="${2:-}"
deadline_seconds="${3:-$DEFAULT_DEADLINE_SECONDS}"
interval_seconds="${4:-$DEFAULT_INTERVAL_SECONDS}"

if [ -z "$tag" ]; then
  usage
  exit 2
fi
if [ "$mode" = "wait" ] && [ -z "$sha" ]; then
  usage
  exit 2
fi

case "$deadline_seconds" in
  ''|*[!0-9]*)
    echo "::error::the deadline is not a number of seconds: $deadline_seconds" >&2
    exit 2
    ;;
esac
case "$interval_seconds" in
  ''|*[!0-9]*)
    echo "::error::the interval is not a number of seconds: $interval_seconds" >&2
    exit 2
    ;;
esac

# The repository the release lives in. It is named by the caller: a script
# that guesses the repository is a script that can check somebody else's
# release.
repo="${GH_REPO:-}"
if [ -z "$repo" ]; then
  echo "::error::GH_REPO is not set — the release to wait for is unknown" >&2
  exit 2
fi

error_file=$(mktemp)
trap 'rm -f "$error_file"' EXIT

# What is the release of this tag?
#
#   0  it is a draft of this tag
#   3  there is no such release
#   1  something is wrong, and the caller must refuse
read_release_state() {
  local payload entry is_draft tag_name
  # `--jq` asks gh for the two fields and nothing else: the script does not
  # need the whole release, and it does not need a JSON parser of its own.
  # The list is asked with `--paginate`, because a repository can hold more
  # releases than one page carries.
  if payload=$(gh api --paginate "repos/$repo/releases?per_page=100" \
      --jq '.[] | [.draft, .tag_name] | join(" ")' 2>"$error_file"); then
    # The release of THIS tag is the one entry that carries this tag. The
    # entry is chosen here and not by the query, because the tag is a value
    # and not a part of the URL: a tag that is not a plain word cannot be put
    # into a path.
    entry=$(printf '%s\n' "$payload" | awk -v wanted="$tag" '$2 == wanted { print; exit }')
    if [ -z "$entry" ]; then
      # There is no release of this tag — yet. The API answered, and the
      # answer was that the release is not there.
      return "$EXIT_ABSENT"
    fi
    is_draft=${entry%% *}
    if [ "$is_draft" != "true" ]; then
      echo "::error::the release of $tag is published, not a draft" >&2
      return 1
    fi
    return 0
  fi
  # The API could not answer. That is not the same answer as "there is no
  # release": an API that could not answer must not be read as a green
  # light, and it must not be read as an absence either.
  echo "::error::the GitHub API could not answer for the release of $tag" >&2
  cat "$error_file" >&2
  return 1
}

if [ "$mode" = "check" ]; then
  state=0
  read_release_state || state=$?
  exit "$state"
fi

deadline=$((SECONDS + deadline_seconds))

while :; do
  state=0
  read_release_state || state=$?
  case "$state" in
    0)
      # A release belongs to its tag, so the commit of the release is the
      # commit of the tag. The tag of the checkout has to be the commit that
      # CI verified — a tag that moved after the release was created would
      # publish the artifacts of one commit under the name of another.
      commit=$(git rev-parse --verify --quiet "refs/tags/$tag^{commit}" || true)
      if [ -z "$commit" ]; then
        echo "::error::the tag $tag is not in the checkout — nothing is published" >&2
        exit 1
      fi
      if [ "$commit" != "$sha" ]; then
        echo "::error::the tag $tag points at $commit, not at $sha — nothing is published" >&2
        exit 1
      fi
      echo "the semantic-release draft for $tag is ready"
      exit 0
      ;;
    "$EXIT_ABSENT")
      if [ "$SECONDS" -ge "$deadline" ]; then
        echo "::error::no semantic-release draft appeared for $tag within ${deadline_seconds}s — nothing is published" >&2
        exit 1
      fi
      echo "waiting for the semantic-release draft of $tag"
      if [ "$interval_seconds" -gt 0 ]; then
        sleep "$interval_seconds"
      fi
      ;;
    *)
      exit 1
      ;;
  esac
done
