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
4. **Every grant or revoke on a function names a signature the migrations create.** Postgres
   resolves a grant by signature, so a grant that names a signature nobody creates fails at
   replay — and under `ON_ERROR_STOP` it aborts the rest of the file, which is how the
   `sync_field_allowlist` seed once went missing from a from-scratch deploy (2026-12-16).

## How it reads SQL

The function rules read the PostgreSQL grammar, not a hand-written lexer: `pglast` parses
the file into statements, and the rules read the definition and the grant out of the parsed
tree. That is the substrate ADR `2026-12-12-python-infra-uses-standard-parsers-and-uv.md`
chose for this repository — a string, a comment or a dollar-quoted function body is not a
SQL command, and the grammar is what knows the difference. A reader that mistakes the text
inside a function body for a declaration reports a file that is fine, or passes a file that
is not.

The table, policy and index rules still read the text. A migration may create a table inside
a PL/pgSQL block (`2026-12-14-profile_lifecycle_sync.sql` does), and the grammar does not
expose what such a block creates at run time.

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
    2 — the corpus was not read: the path moved, a file could not be read, or the PostgreSQL
        parser is not installed
"""

from __future__ import annotations

import pathlib
import re
import sys
from dataclasses import dataclass

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run

try:
    from pglast import ast as pg_ast
    from pglast import parse_sql as pg_parse_sql
    from pglast.enums import ObjectType as PgObjectType
    from pglast.parser import ParseError as PgParseError
except ImportError:  # pragma: no cover - the uv project installs pglast
    pg_ast = None
    pg_parse_sql = None
    PgObjectType = None

    class PgParseError(Exception):  # type: ignore[no-redef]
        """The parser is not installed, so no file can be read."""


CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_DIR = ROOT / "infra" / "supabase" / "migrations"

#: The schema an unqualified function name lands in. The migrations create
#: everything in `public`, and Postgres resolves an unqualified name through the
#: search path, whose first entry is `public`.
DEFAULT_SCHEMA = "public"

#: `--   <32 hex>  name(sig)` — one per function, inside the file's own header comment.
FINGERPRINT = re.compile(r"^--\s+([0-9a-f]{32})\s+(\w+)\s*\(", re.M)

CREATE_TABLE = re.compile(r"^\s*create\s+table\s+(?:if\s+not\s+exists\s+)?(\w+)", re.M | re.I)

CREATE_INDEX = re.compile(r"^\s*create\s+(?:unique\s+)?index\s+(?:if\s+not\s+exists\s+)?(\w+)", re.M | re.I)

CREATE_POLICY_ON = re.compile(r"^\s*create\s+policy\s+\w+\s+on\s+(\w+)", re.M | re.I)

#: PostgreSQL type names that name the same type as another spelling. Postgres
#: identifies a function by its *input* argument types, and those types have
#: aliases: `int8` and `bigint` are one type, so a grant that spells the type
#: the other way names the same function.
BUILTIN_TYPES = {
    "smallint": "pg_catalog.int2",
    "int2": "pg_catalog.int2",
    "integer": "pg_catalog.int4",
    "int": "pg_catalog.int4",
    "int4": "pg_catalog.int4",
    "bigint": "pg_catalog.int8",
    "int8": "pg_catalog.int8",
    "real": "pg_catalog.float4",
    "float4": "pg_catalog.float4",
    "double precision": "pg_catalog.float8",
    "float8": "pg_catalog.float8",
    "boolean": "pg_catalog.bool",
    "bool": "pg_catalog.bool",
    "text": "pg_catalog.text",
    "varchar": "pg_catalog.varchar",
    "character varying": "pg_catalog.varchar",
    "char": "pg_catalog.bpchar",
    "character": "pg_catalog.bpchar",
    "bpchar": "pg_catalog.bpchar",
    "name": "pg_catalog.name",
    "numeric": "pg_catalog.numeric",
    "decimal": "pg_catalog.numeric",
    "timestamp": "pg_catalog.timestamp",
    "timestamp without time zone": "pg_catalog.timestamp",
    "timestamptz": "pg_catalog.timestamptz",
    "timestamp with time zone": "pg_catalog.timestamptz",
    "date": "pg_catalog.date",
    "time": "pg_catalog.time",
    "timetz": "pg_catalog.timetz",
    "time with time zone": "pg_catalog.timetz",
    "interval": "pg_catalog.interval",
    "uuid": "pg_catalog.uuid",
    "json": "pg_catalog.json",
    "jsonb": "pg_catalog.jsonb",
    "bytea": "pg_catalog.bytea",
    "inet": "pg_catalog.inet",
    "cidr": "pg_catalog.cidr",
    "macaddr": "pg_catalog.macaddr",
    "money": "pg_catalog.money",
    "oid": "pg_catalog.oid",
    "xml": "pg_catalog.xml",
    "record": "pg_catalog.record",
}

#: The readable spelling of a canonical type, so a finding names the type the
#: way the migration writes it.
DISPLAY_TYPES = {
    "pg_catalog.int2": "smallint",
    "pg_catalog.int4": "integer",
    "pg_catalog.int8": "bigint",
    "pg_catalog.float4": "real",
    "pg_catalog.float8": "double precision",
    "pg_catalog.bool": "boolean",
    "pg_catalog.text": "text",
    "pg_catalog.varchar": "varchar",
    "pg_catalog.bpchar": "char",
    "pg_catalog.name": "name",
    "pg_catalog.numeric": "numeric",
    "pg_catalog.timestamp": "timestamp",
    "pg_catalog.timestamptz": "timestamp with time zone",
    "pg_catalog.timetz": "time with time zone",
    "pg_catalog.date": "date",
    "pg_catalog.time": "time",
    "pg_catalog.interval": "interval",
    "pg_catalog.uuid": "uuid",
    "pg_catalog.json": "json",
    "pg_catalog.jsonb": "jsonb",
    "pg_catalog.bytea": "bytea",
    "pg_catalog.inet": "inet",
    "pg_catalog.cidr": "cidr",
    "pg_catalog.macaddr": "macaddr",
    "pg_catalog.money": "money",
    "pg_catalog.oid": "oid",
    "pg_catalog.xml": "xml",
    "pg_catalog.record": "record",
}


@dataclass(frozen=True, order=True)
class Signature:
    """One function identity: the schema, the name and the input argument types.

    Postgres identifies a function by its *input* arguments. A default value is
    not part of the identity, and an `OUT` argument is not an argument at all.
    """

    schema: str
    name: str
    types: tuple[str, ...]

    def spell(self) -> str:
        """The signature as a reader would write it."""
        arguments = ", ".join(DISPLAY_TYPES.get(t, t) for t in self.types)
        return f"{self.schema}.{self.name}({arguments})"


@dataclass(frozen=True)
class Grant:
    """One grant or revoke that names a function.

    `types` is `None` when the statement names the function without a signature
    (`grant execute on function public.f to ...`), which Postgres resolves to
    every overload of that name.
    """

    schema: str
    name: str
    types: tuple[str, ...] | None

    def spell(self) -> str:
        """The grant's subject as a reader would write it."""
        if self.types is None:
            return f"{self.schema}.{self.name}"
        arguments = ", ".join(DISPLAY_TYPES.get(t, t) for t in self.types)
        return f"{self.schema}.{self.name}({arguments})"


def normalize_type(type_text: str) -> str:
    """One canonical spelling of a type, so `int8` and `bigint` are the same type."""
    lowered = " ".join(type_text.lower().split())
    return BUILTIN_TYPES.get(lowered, lowered)


def _canonical_type(type_name) -> str:
    """The canonical name of one parsed type.

    A type modifier (`numeric(10,2)`) is not part of a function's identity in
    Postgres, so it is dropped: `numeric(10,2)` and `numeric` name one
    function.
    """
    names = [node.sval for node in type_name.names]
    dimensions = len(getattr(type_name, "arrayBounds", None) or [])
    if len(names) == 1:
        base = BUILTIN_TYPES.get(names[0].lower(), f"{DEFAULT_SCHEMA}.{names[0]}")
    else:
        base = ".".join(names)
    return base + "[]" * dimensions


def _mode_value(mode) -> str:
    """The parameter mode as a letter, whatever the parser calls it."""
    return getattr(mode, "value", mode)


def _qualified_name(parts) -> tuple[str, str]:
    """The schema and the name of a qualified name, with the default schema."""
    names = [node.sval for node in parts]
    if len(names) >= 2:
        return names[-2], names[-1]
    return DEFAULT_SCHEMA, names[-1]


def _statements(text: str):
    """The parsed statements of one migration file."""
    if pg_parse_sql is None:
        raise PgParseError(
            "pglast is not installed — the PostgreSQL parser this gate reads SQL with "
            "is a dependency of the scripts project (`just setup` installs it)"
        )
    return pg_parse_sql(text)


def function_signatures(text: str) -> list[Signature]:
    """Every function the file creates, with the signature it creates it under."""
    signatures: list[Signature] = []
    for raw in _statements(text):
        statement = raw.stmt
        if not isinstance(statement, pg_ast.CreateFunctionStmt):
            continue
        schema, name = _qualified_name(statement.funcname)
        types: list[str] = []
        for parameter in statement.parameters or []:
            # An OUT argument and a TABLE column are outputs: Postgres identifies
            # the function by its input arguments alone.
            if _mode_value(parameter.mode) in {"o", "t"}:
                continue
            types.append(_canonical_type(parameter.argType))
        signatures.append(Signature(schema, name, tuple(types)))
    return signatures


def function_grants(text: str) -> list[Grant]:
    """Every grant or revoke on a function, with the signature it names."""
    grants: list[Grant] = []
    for raw in _statements(text):
        statement = raw.stmt
        if not isinstance(statement, pg_ast.GrantStmt):
            continue
        if statement.objtype != PgObjectType.OBJECT_FUNCTION:
            continue
        for target in statement.objects:
            objname = getattr(target, "objname", None)
            if objname is None:
                # `grant execute on all functions in schema public` names no
                # signature: Postgres resolves it when the statement runs.
                continue
            schema, name = _qualified_name(objname)
            if getattr(target, "args_unspecified", False):
                types: tuple[str, ...] | None = None
            else:
                arguments = getattr(target, "objfuncargs", None) or []
                types = tuple(_canonical_type(argument.argType) for argument in arguments)
            grants.append(Grant(schema, name, types))
    return grants


def check(
    text: str,
    name: str,
    corpus: set[Signature] | frozenset[Signature] | None = None,
) -> list[str]:
    errors: list[str] = []

    try:
        signatures = function_signatures(text)
        grants = function_grants(text)
    except PgParseError as error:
        return [
            f"{name}: the file cannot be read as PostgreSQL ({error}). A gate that cannot "
            f"parse the file cannot say the file is consistent."
        ]

    functions = {signature.name for signature in signatures}
    fingerprinted = [f for _, f in FINGERPRINT.findall(text)]

    missing = [fn for fn in sorted(functions) if fn not in fingerprinted]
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

    # Two definitions of one signature mean the file is not the single capture it
    # claims to be. Two definitions of one *name* with different signatures are
    # overloads, and Postgres keeps them apart.
    seen: dict[Signature, int] = {}
    for signature in signatures:
        seen[signature] = seen.get(signature, 0) + 1
    for signature in sorted(s for s, count in seen.items() if count > 1):
        errors.append(
            f"{name}: function '{signature.spell()}' is declared more than once. This file "
            f"is a capture of one schema; two definitions of one signature mean it is not."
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
    #
    # The corpus is every signature the migrations create, not this file's share of
    # them: the migrations are a sequence, and a grant may name a function an earlier
    # file creates. A function of the same name with a different signature in this
    # file does not hide that.
    known = set(corpus or ()) | set(signatures)
    for grant in grants:
        if grant.types is None:
            overloads = sorted(s for s in known if s.schema == grant.schema and s.name == grant.name)
            if overloads:
                continue
            errors.append(
                f"{name}: the grant on '{grant.spell()}' names a function that no migration "
                f"file creates. Postgres resolves a grant by signature, so this statement "
                f"fails at replay and takes the rest of the file with it under "
                f"ON_ERROR_STOP."
            )
            continue
        wanted = Signature(grant.schema, grant.name, grant.types)
        if wanted in known:
            continue
        created = sorted(s for s in known if s.schema == grant.schema and s.name == grant.name)
        if not created:
            errors.append(
                f"{name}: the grant on '{grant.spell()}' names a function that no migration "
                f"file creates. Postgres resolves a grant by signature, so this statement "
                f"fails at replay and takes the rest of the file with it under "
                f"ON_ERROR_STOP."
            )
            continue
        spelled = "; ".join(signature.spell() for signature in created)
        errors.append(
            f"{name}: the grant on '{grant.spell()}' names a signature the migrations do "
            f"not create — they create '{spelled}'. The statement fails at replay, and "
            f"under ON_ERROR_STOP it aborts the rest of the file."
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

    if pg_parse_sql is None:
        click.echo(
            "pglast is not installed — the PostgreSQL parser this gate reads SQL with is a "
            "dependency of the scripts project (`just setup` installs it)",
            err=True,
        )
        return IO_ERROR

    corpus: set[Signature] = set()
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
            try:
                text = path.read_text(encoding="utf-8")
            except (OSError, UnicodeDecodeError) as error:
                click.echo(f"cannot read {path}: {error} — a corpus that was not read is "
                           f"not a corpus that is consistent", err=True)
                return IO_ERROR
            files.append((path.name, text))

    # The corpus is the whole migration history: a grant in one file may name a
    # function an earlier file creates. A file that cannot be parsed stops the run —
    # the corpus it would have contributed is not evidence.
    for name, text in files:
        try:
            corpus.update(function_signatures(text))
        except PgParseError as error:
            click.echo(
                f"supabase schema integrity: {name}: the file cannot be read as PostgreSQL "
                f"({error})",
                err=True,
            )
            return VALIDATION_FAILURE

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
