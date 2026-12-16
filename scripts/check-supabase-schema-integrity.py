#!/usr/bin/env python3
"""check-supabase-schema-integrity.py — the versioned sync schema is self-consistent.

Why this exists (2026-10-07): `infra/supabase/migrations/2026-10-07-sync_schema.sql` is the only
reviewable description of the server's sync schema, and nothing checks it. Not the live
database — that needs credentials and cannot be a blocking gate — but the file itself.

The live half is #221 and stays manual. This is the half that can be a gate, and it catches
the failure that actually happens: somebody edits the SQL in the file and the header stops
describing it. A header that is quietly false is worse than no header, because the header is
the part a reader trusts.

## What it checks

1. **Every function in the file has a fingerprint line, and every fingerprint line names a
   function in the file.** One-directional in each half, so both failure modes are caught:
   a new `sync_*` function with no `md5` claim (the file asserts less than it does), and a
   fingerprint left behind after a function is deleted (the file asserts more than it does).
2. **No object is declared twice.** Two `create table` statements for one name mean the
   file is not the single capture it claims to be.
3. **Every table a policy names is created in the file.** RLS is the part of a snapshot that
   looks authoritative and is the part that decides whether one account can read another's
   tasks; a policy pointing at a table the file does not define is a policy nobody reviewed.
4. **Every grant on a function names a signature the migrations create.** Postgres resolves
   a grant by signature, so a grant that names a signature nobody creates fails at replay —
   and under `ON_ERROR_STOP` it aborts the rest of the file, which is how the
   `sync_field_allowlist` seed once went missing from a from-scratch deploy (2026-12-16).

## What it deliberately does not check

It cannot tell you the fingerprints are *correct*. Those are md5 of `pg_proc.prosrc` in a live
database, and reading them requires credentials. This gate proves the claim and its subject
still refer to the same set of functions — which is what makes a stale one visible — and no
more. Claiming otherwise would be the defect class this repository measures itself
against: a gate that reports success where it has no evidence.

Usage:
    python3 scripts/check-supabase-schema-integrity.py [--dir infra/supabase/migrations]

Exit codes:
    0 — every function is fingerprinted, every fingerprint is a function, nothing declared twice
    1 — a finding, printed one per line
"""

from __future__ import annotations

import pathlib
import re
import sys

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run

CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_DIR = ROOT / "infra" / "supabase" / "migrations"

#: `--   <32 hex>  name(sig)` — one per function, inside the file's own header comment.
FINGERPRINT = re.compile(r"^--\s+([0-9a-f]{32})\s+(\w+)\s*\(", re.M)

#: `create or replace function public.sync_health()` and the multi-line signature form.
CREATE_FUNCTION = re.compile(r"^\s*create\s+(?:or\s+replace\s+)?function\s+(?:public\.)?(\w+)\s*\(", re.M | re.I)

CREATE_TABLE = re.compile(r"^\s*create\s+table\s+(?:if\s+not\s+exists\s+)?(\w+)", re.M | re.I)

CREATE_INDEX = re.compile(r"^\s*create\s+(?:unique\s+)?index\s+(?:if\s+not\s+exists\s+)?(\w+)", re.M | re.I)

CREATE_POLICY_ON = re.compile(
    r"^\s*create\s+policy\s+\w+\s+on\s+(\w+)", re.M | re.I
)

#: `create or replace function public.sync_health(` — the head of a definition. The
#: argument list that follows it is read with a paren matcher, not a regex, because the
#: list may span lines and may carry a default value.
FUNCTION_HEAD = re.compile(
    r"create\s+(?:or\s+replace\s+)?function\s+(?:public\.)?(\w+)\s*\(", re.I
)

#: `grant execute on function public.f(bigint, integer)` and the `revoke` form.
GRANT_ON_FUNCTION = re.compile(
    r"\b(?:grant|revoke)\b[^;]*?\bon\s+function\s+(?:public\.)?(\w+)\s*\(([^)]*)\)",
    re.I,
)

#: Postgres type aliases that name the same type as their canonical spelling.
TYPE_ALIASES = {
    "int": "integer",
    "int4": "integer",
    "int8": "bigint",
    "bool": "boolean",
}


def strip_comments(text: str) -> str:
    """The text with its `--` and `/* */` comments removed.

    A comment that quotes a grant would make the grant look real, and a comment that
    quotes a definition would make the definition look absent. Neither is what the file
    does when it is replayed, so the comments go before anything is read out of it.
    """
    out: list[str] = []
    index = 0
    in_string = False
    while index < len(text):
        char = text[index]
        if char == "'":
            in_string = not in_string
        elif not in_string:
            if text.startswith("--", index):
                end = text.find("\n", index)
                index = len(text) if end == -1 else end
                continue
            if text.startswith("/*", index):
                end = text.find("*/", index + 2)
                index = len(text) if end == -1 else end + 2
                continue
        out.append(char)
        index += 1
    return "".join(out)


def argument_list(text: str, open_index: int) -> str:
    """The text between the parentheses that open at `open_index`, and where they close."""
    depth = 0
    in_string = False
    for index in range(open_index, len(text)):
        char = text[index]
        if char == "'":
            in_string = not in_string
            continue
        if in_string:
            continue
        if char == "(":
            depth += 1
        elif char == ")":
            depth -= 1
            if depth == 0:
                return text[open_index + 1 : index]
    return text[open_index + 1 :]


def split_arguments(arguments: str) -> list[str]:
    """The argument list split on its top-level commas."""
    parts: list[str] = []
    current: list[str] = []
    depth = 0
    in_string = False
    for char in arguments:
        if char == "'":
            in_string = not in_string
        elif not in_string:
            if char == "(":
                depth += 1
            elif char == ")":
                depth -= 1
            elif char == "," and depth == 0:
                parts.append("".join(current))
                current = []
                continue
        current.append(char)
    parts.append("".join(current))
    return [part.strip() for part in parts if part.strip()]


def normalize_type(type_text: str) -> str:
    """One canonical spelling of a type, so `int` and `integer` are the same type."""
    normalized = " ".join(type_text.lower().split())
    return TYPE_ALIASES.get(normalized, normalized)


def argument_types(argument: str) -> tuple[str, ...]:
    """The type of one argument, without its name, its mode and its default."""
    lowered = argument.lower()
    default_at = lowered.find(" default ")
    if default_at != -1:
        argument = argument[:default_at]
    tokens = argument.split()
    if tokens and tokens[0].lower() in {"in", "out", "inout", "variadic"}:
        tokens = tokens[1:]
    # A named parameter reads `name type`; an unnamed one is the type alone.
    types = tokens[1:] if len(tokens) >= 2 else tokens
    if not types:
        return ()
    return (normalize_type(" ".join(types)),)


def function_signatures(text: str) -> dict[str, set[tuple[str, ...]]]:
    """Every function the file creates, with the signature it creates it under."""
    signatures: dict[str, set[tuple[str, ...]]] = {}
    body = strip_comments(text)
    for match in FUNCTION_HEAD.finditer(body):
        name = match.group(1)
        arguments = argument_list(body, match.end() - 1)
        types: list[str] = []
        for argument in split_arguments(arguments):
            types.extend(argument_types(argument))
        signatures.setdefault(name, set()).add(tuple(types))
    return signatures


def function_grants(text: str) -> list[tuple[str, tuple[str, ...]]]:
    """Every grant or revoke on a function, with the signature it names."""
    grants: list[tuple[str, tuple[str, ...]]] = []
    body = strip_comments(text)
    for name, arguments in GRANT_ON_FUNCTION.findall(body):
        types = tuple(normalize_type(part) for part in split_arguments(arguments))
        grants.append((name, types))
    return grants


def check(
    text: str,
    name: str,
    corpus: dict[str, set[tuple[str, ...]]] | None = None,
) -> list[str]:
    errors: list[str] = []

    functions = CREATE_FUNCTION.findall(text)
    fingerprinted = [f for _, f in FINGERPRINT.findall(text)]

    missing = [fn for fn in functions if fn not in fingerprinted]
    for fn in missing:
        errors.append(
            f"{name}: function '{fn}' has no md5 fingerprint in the header. The file now "
            f"asserts less than it does — add `--   <md5>  {fn}(<signature>)` to the "
            f"Fingerprint block, or the header understates the schema."
        )

    orphans = [fn for fn in fingerprinted if fn not in functions]
    for fn in orphans:
        errors.append(
            f"{name}: the header fingerprints '{fn}', which this file does not define. "
            f"The header claims a function the capture no longer contains."
        )

    dupes = [fn for fn in set(functions) if functions.count(fn) > 1]
    for fn in sorted(dupes):
        errors.append(
            f"{name}: function '{fn}' is declared more than once. This file is a capture of "
            f"one schema; two definitions of one name means it is not."
        )

    tables = set(CREATE_TABLE.findall(text))
    for table in sorted(set(CREATE_POLICY_ON.findall(text))):
        if table not in tables:
            errors.append(
                f"{name}: a policy is defined on '{table}', which this file never creates. "
                f"Either the table definition is missing or the policy is a leftover."
            )

    # Indexes are named globally in Postgres, so a duplicate name is a real conflict —
    # and unlike tables it is silent: the second statement wins.
    indexes = CREATE_INDEX.findall(text)
    for index in sorted({i for i in indexes if indexes.count(i) > 1}):
        errors.append(
            f"{name}: index '{index}' is created more than once. Postgres index names are "
            f"global, so the second creation silently replaces the first."
        )

    # A grant is resolved by signature, so a grant that names a signature nobody creates
    # is a statement that fails when the file is replayed. It fails quietly in a loop
    # that ignores errors and loudly under ON_ERROR_STOP, where it takes the rest of the
    # file with it — the `sync_field_allowlist` seed was lost that way once.
    signatures = function_signatures(text)
    for function, types in function_grants(text):
        own = signatures.get(function)
        known = own if own is not None else (corpus or {}).get(function)
        if known is None:
            errors.append(
                f"{name}: the grant on '{function}' names a function that no migration "
                f"file creates. Postgres resolves a grant by signature, so this statement "
                f"fails at replay and takes the rest of the file with it under "
                f"ON_ERROR_STOP."
            )
            continue
        if types in known:
            continue
        subject = "this file" if own is not None else "the migrations"
        created = "; ".join(", ".join(signature) for signature in sorted(known))
        errors.append(
            f"{name}: the grant on '{function}({', '.join(types)})' names a signature "
            f"{subject} does not create — it creates '{function}({created})'. The "
            f"statement fails at replay, and under ON_ERROR_STOP it aborts the rest of "
            f"the file."
        )

    return errors


def main_for(directories: list[str]) -> int:
    """`main()`'s body, taking the directory list directly.

    Split out so the self-test can point it at a directory that does not exist. That case
    is the one worth testing and it cannot be reached through the command line: argparse
    accepts any string as a path, so "scan nothing" is reachable without a typo being
    caught first — which is exactly why it needs a test rather than a read-through.
    """
    errors: list[str] = []
    scanned = 0

    corpus: dict[str, set[tuple[str, ...]]] = {}
    files: list[tuple[str, str]] = []
    for raw in directories:
        directory = pathlib.Path(raw)
        found = sorted(directory.glob("*.sql")) if directory.is_dir() else []
        if not found:
            click.echo(
                f"no .sql files under {directory} — the path this gate reads has moved, and a "
                f"gate that scans nothing reports success",
                err=True,
            )
            return IO_ERROR
        scanned += len(found)
        for path in found:
            text = path.read_text(encoding="utf-8")
            files.append((path.name, text))
            for function, signature in function_signatures(text).items():
                corpus.setdefault(function, set()).update(signature)

    for name, text in files:
        errors += check(text, name, corpus)

    if errors:
        for error in errors:
            click.echo(f"supabase schema integrity: {error}", err=True)
        click.echo(f"{len(errors)} finding(s) in {scanned} migration file(s)", err=True)
        return VALIDATION_FAILURE

    click.echo(
        f"supabase schema integrity: {scanned} migration file(s) self-consistent "
        f"(fingerprints match the functions they describe)"
    )
    return CLEAN


@click.command()
@click.option("--dir", default=str(DEFAULT_DIR), help="migration directory")
@click.pass_context
def cli(ctx: click.Context, dir: str) -> None:
    exit_code = main_for([dir])
    raise ctx.exit(exit_code)




if __name__ == "__main__":
    raise SystemExit(run(cli))
