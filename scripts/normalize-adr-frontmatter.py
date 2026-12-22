#!/usr/bin/env python3
"""normalize-adr-frontmatter.py — report (or repair) YAML frontmatter in all ADR files.

Operations:
  - Add `status: accepted` if status is missing
  - Rename `created:` key to `date:`
  - Strip quotes from tag values (both " and ')
  - Lowercase tag values
  - Backfill `date:` from the filename when missing
  - Backfill `title:` from the first H1 heading, or from the filename slug
  - Preserve all other frontmatter keys

The frontmatter *contract* — which keys exist, their order, and the status a new ADR
is born with — is declared in `config/docs/adr-corpus.json` and read through
`adr_corpus` (#518). This file does not restate it.

Usage:
  python3 ./scripts/normalize-adr-frontmatter.py          # report only, writes nothing
  python3 ./scripts/normalize-adr-frontmatter.py --apply  # write the changes

Any other argument is a usage error (exit 2), not a silently ignored flag.
"""

import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import adr_corpus  # noqa: E402  — single owner of corpus discovery (#520)

ROOT = Path(__file__).resolve().parent.parent
CORPUS = adr_corpus.load(ROOT)
DECISIONS_DIR = CORPUS.root

# The frontmatter contract lives in config/docs/adr-corpus.json and is read from
# there, not restated here (#518). This module used to carry its own KNOWN_KEYS,
# KEY_ORDER and SECTION_KEYS next to AdrStorage.writeAdr's implicit rules, and the
# two had already drifted: updateAdr started writing `review-by` in #527 and this
# script rejected the repo's own tool output as `unknown frontmatter key`. Binding
# them to one object is what makes that class of drift impossible — there is no
# second copy left to fall behind.
#
# The allowlist is not a passthrough, and the reason is specific: a body written
# INSIDE the frontmatter block still parses as valid YAML, so nothing else catches
# it. Emitting those "keys" is how a body gets duplicated into the file. An unknown
# key is therefore a hard error here, which means every key a writer emits MUST be
# in `frontmatter_keys` or the corpus breaks itself.
#
# Rules sourced from adr_corpus (config/docs/adr-corpus.json):
#   frontmatter_keys, section_keys, frontmatter_key_order
# Local rules (this module only, not in the config):
#   slug_to_title() — derives a title from the filename slug
#   first_word() — extracts the leading keyword from a status value
KNOWN_KEYS = CORPUS.frontmatter_keys

# Capitalized section names used as keys. These are the signature of a body written
# *inside* the frontmatter block: the block parses as valid YAML, so nothing else
# catches it, but the file has no real body and cannot be rendered.
SECTION_KEYS = CORPUS.section_keys


class StructuralError(Exception):
    """Raised when a file's frontmatter block cannot be trusted. Never write on this."""


class UnrepresentableValue(StructuralError):
    """The key's value cannot survive this script's flat str->str round-trip.

    A YAML list or block scalar would be flattened to an empty string and its items
    dropped on write, so the file is reported and left alone instead.
    """


# Frontmatter key order — `title` first so the digest and listings read naturally.
# From config/docs/adr-corpus.json, for the same reason as KNOWN_KEYS (#518).
KEY_ORDER = list(CORPUS.frontmatter_key_order)

# DATE_RE: anchors to line start; `\d{4}` is strict (no 3-digit year), so "2026-10-11"
# in a code block or inline code is not matched — the leading `^` is load-bearing (#535).
DATE_RE = re.compile(r"^(\d{4}-\d{2}-\d{2})-")
# H1_RE: multiline (`re.M`) so `^` matches after each newline, not just at the file start.
# `.+?` is non-greedy; `\s+` after `#` consumes optional leading whitespace, and `\.+?` is
# deliberately minimal so trailing `#` in a heading like "Architecture #1" is not consumed.
# Constraint: the heading must be on its own line — a `#` mid-sentence is not captured.
H1_RE = re.compile(r"^#\s+(.+?)\s*$", re.M)


def slug_to_title(slug: str) -> str:
    """`2026-09-27-some-slug` -> `Some slug`."""
    stem = DATE_RE.sub("", slug)
    return stem.replace("-", " ").strip().capitalize()


def parse_frontmatter(lines: list[str]) -> tuple[dict[str, str], list[str], int | None]:
    """Returns (fm_dict, body_lines, dash_close_line_index).

    Raises StructuralError if the block is unterminated or carries a key outside
    KNOWN_KEYS. Both mean the 'frontmatter' is really body text, and re-emitting it
    would duplicate the body and promote prose to metadata.
    """
    if not lines or lines[0].strip() != "---":
        raise StructuralError("file does not start with a frontmatter delimiter")

    fm: dict[str, str] = {}
    body_start: int | None = None
    multiline: set[str] = set()

    for i, line in enumerate(lines[1:], start=1):
        stripped = line.strip()
        if stripped == "---":
            body_start = i + 1
            break
        if not stripped or stripped.startswith("#"):
            continue
        # A key with no inline value opens a list or block scalar. This script models
        # frontmatter as flat str->str, so those cannot be re-emitted without losing
        # their items — record the key and refuse to rewrite the file.
        if line.startswith((" ", "\t", "-")) or stripped in ("|", ">", "|-", ">-"):
            if line.startswith((" ", "\t", "-")) and fm and not multiline:
                multiline.add(next(reversed(fm)))
            continue
        if ":" in stripped:
            key, _, val = stripped.partition(":")
            key = key.strip()
            if key in SECTION_KEYS:
                raise StructuralError(
                    f"section key {key!r} at line {i + 1} — the body is written inside "
                    "the frontmatter block, so the file has no real body"
                )
            if key not in KNOWN_KEYS:
                raise StructuralError(
                    f"unknown frontmatter key {key!r} at line {i + 1} — "
                    "the frontmatter block is probably unterminated body text"
                )
            fm[key] = val.strip()
            if val.strip() in ("|", ">", "|-", ">-"):
                multiline.add(key)

    if body_start is None:
        raise StructuralError("frontmatter block is never closed with ---")

    if multiline:
        raise UnrepresentableValue(
            f"key(s) {sorted(multiline)} have list or block-scalar values, which this "
            "normalizer cannot round-trip without dropping items"
        )

    return fm, lines[body_start:], body_start


def normalize_frontmatter(
    fm: dict[str, str], body_text: str = "", path: Path | None = None
) -> dict[str, str]:
    """Apply normalization rules to frontmatter dict."""
    result = dict(fm)

    # created: -> date:
    if "created" in result and "date" not in result:
        result["date"] = result.pop("created")

    # Add status: accepted if missing
    if "status" not in result:
        result["status"] = "accepted"

    # Backfill date from the filename
    if "date" not in result and path is not None:
        m = DATE_RE.match(path.stem)
        if m:
            result["date"] = m.group(1)

    # Backfill title from the first H1, else from the filename slug
    if "title" not in result and not result.get("title"):
        title = ""
        m = H1_RE.search(body_text)
        if m:
            title = m.group(1).strip()
        elif path is not None:
            title = slug_to_title(path.stem)
        if title:
            result["title"] = title

    # Normalize tags: strip quotes, lowercase, deduplicate
    if "tags" in result:
        raw = result["tags"].strip()
        # Remove surrounding [] if present
        raw = raw.strip("[]")
        tags = []
        for t in raw.split(","):
            t = t.strip().strip("\"'").lower()
            if t and t not in tags:
                tags.append(t)
        result["tags"] = "[" + ", ".join(tags) + "]"

    return result


def format_frontmatter(fm: dict[str, str]) -> list[str]:
    """Format frontmatter dict as YAML lines, in a stable key order."""
    lines = ["---"]
    seen: set[str] = set()
    for key in KEY_ORDER:
        if key in fm:
            lines.append(f"{key}: {fm[key]}")
            seen.add(key)
    for key, val in fm.items():
        if key not in seen:
            lines.append(f"{key}: {val}")
    lines.append("---")
    return lines


def process_file(path: Path, dry_run: bool = True) -> tuple[bool, str]:
    """Process one ADR file. Returns (changed, message).

    Raises StructuralError without touching the file if the frontmatter is untrusted.
    """
    original = path.read_text()
    lines = original.splitlines()

    try:
        fm, body, body_start = parse_frontmatter(lines)
    except StructuralError as exc:
        # Preserve the specific subclass so callers/tests can distinguish an
        # untrusted block from a value this normalizer simply cannot round-trip.
        raise type(exc)(f"{path.name}: {exc}") from exc
    original_fm = dict(fm)
    fm = normalize_frontmatter(fm, body_text="\n".join(body), path=path)

    # Check if anything changed
    if fm == original_fm:
        return False, "no changes"

    new_lines = format_frontmatter(fm) + body
    new_text = "\n".join(new_lines) + "\n"

    if not dry_run:
        path.write_text(new_text)

    # Show diff summary
    changes = []
    for k in set(list(original_fm.keys()) + list(fm.keys())):
        old = original_fm.get(k, "<missing>")
        new = fm.get(k, "<missing>")
        if old != new:
            changes.append(f"{k}: {old!r} -> {new!r}")

    return True, "; ".join(changes)


def parse_argv(argv: list[str]) -> bool:
    """Parse this script's flags. Returns True for `--apply` (write), False for report.

    Strict on purpose (#518). This script used to decide with `'--apply' not in
    sys.argv`, which silently ignores everything else — and two callers were already
    passing `--dry-run`, a flag no code had ever read. A dead flag is not cosmetic:
    it looks like it is doing something, so nobody notices when the invocation stops
    matching the script. An unknown flag is now a usage error (exit 2), which is the
    same contract `singularity-adr` gives for a mistyped subcommand.
    """
    for arg in argv:
        if arg == "--apply":
            continue
        if arg in ("-h", "--help"):
            print(__doc__)
            sys.exit(0)
        print(
            f"normalize-adr-frontmatter: unknown argument {arg!r}\n"
            "usage: normalize-adr-frontmatter.py [--apply]",
            file=sys.stderr,
        )
        sys.exit(2)
    return "--apply" in argv


def main() -> None:
    dry_run = not parse_argv(sys.argv[1:])

    # Scope is unchanged (dated, top level, no archive) — widening it is #516's
    # decision. What changes is that this script stops guessing its own glob and
    # asks adr_corpus, so the next scope change is one edit in one file.
    entries = adr_corpus.decisions_in(DECISIONS_DIR, CORPUS)

    changed = []
    unchanged = 0
    errors = []
    unrepresentable: list[str] = []

    for path in entries:
        try:
            did_change, msg = process_file(path, dry_run=dry_run)
        except UnrepresentableValue as exc:
            # Valid ADR, but a value this flat str->str model cannot round-trip. The file
            # is left byte-identical and the corpus is fine — this is a limitation of the
            # normalizer, not a defect, so it must not fail the build.
            unrepresentable.append(str(exc))
            unchanged += 1
            continue
        except StructuralError as exc:
            # The frontmatter itself is untrustworthy. That is a real defect.
            errors.append(str(exc))
            continue
        if did_change:
            changed.append((path.stem, msg))
        else:
            unchanged += 1

    label = f"{len(changed)} files need changes" if dry_run else f"{len(changed)} files changed"
    print(
        f"[{'DRY RUN' if dry_run else 'APPLIED'}] {label}, {unchanged} unchanged, "
        f"{len(errors)} structurally broken, {len(unrepresentable)} not normalizable"
    )
    for err in errors:
        print(f"  SKIPPED (not written): {err}")
    for msg in unrepresentable:
        print(f"  SKIPPED (valid YAML, not normalizable): {msg}")
    if changed and dry_run:
        print("Run with --apply to write changes:")
        for slug, msg in changed:
            print(f"  {slug}: {msg}")
    elif changed:
        for slug, msg in changed:
            print(f"  {slug}: {msg}")

    # A structural error means an ADR is silently unparseable — a real corpus defect.
    # Exit non-zero so CI sees it, but only after writing the files that are safe.
    if errors:
        sys.exit(3)
    if changed and dry_run:
        sys.exit(2)  # indicate changes needed


if __name__ == "__main__":
    main()
