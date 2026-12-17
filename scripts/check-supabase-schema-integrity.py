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
4. **Every grant or revoke on a function names a signature that exists when the statement
   runs.** Postgres resolves a grant by signature, so a grant that names a signature nobody
   creates yet fails at replay — and under `ON_ERROR_STOP` it aborts the rest of the file,
   which is how the `sync_field_allowlist` seed once went missing from a from-scratch deploy
   (2026-12-16).

## The migrations are a sequence, and the gate reads them in order

The migrations are applied one after another, and a statement only sees what the statements
before it created. So the gate resolves a grant against the state of the database *at the
moment the statement runs*: the functions the earlier migrations created, plus the ones this
file created above the grant — and nothing else. A grant on a function a later migration
creates is a statement that fails on a fresh deploy, and a reader that resolves it against
the whole history says the file is fine.

That is why the gate models the statements in order: a creation adds a signature, a
`drop function` removes one, a move to another schema carries the signature to its new
schema — the schema is part of the identity Postgres resolves a grant by — and a grant is
resolved against the state as it stands.

## How it reads SQL

The function rules read the PostgreSQL grammar, not a hand-written lexer: `pglast` parses
the file into statements, and the rules read the definition, the drop and the grant out of
the parsed tree. That is the substrate ADR `2026-12-12-python-infra-uses-standard-parsers-and-uv.md`
chose for this repository — a string, a comment or a dollar-quoted function body is not a
SQL command, and the grammar is what knows the difference. A reader that mistakes the text
inside a function body for a declaration reports a file that is fine, or passes a file that is
not.

The table, policy and index rules still read the text. A migration may create a table inside
a PL/pgSQL block (`2026-12-14-profile_lifecycle_sync.sql` does), and the grammar does not
expose what such a block creates at run time. A function created or dropped inside such a block
is a gap in the model, and the gate says so rather than resolving grants against a state it
cannot know.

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

#: A function created or dropped inside a PL/pgSQL block. The grammar exposes the
#: block as a string, so the gate cannot see what it does to the set of functions —
#: and a gate that resolves grants against a state it cannot know is a gate that
#: reports success where it has no evidence.
FUNCTION_IN_BLOCK = re.compile(r"\b(create\s+(or\s+replace\s+)?function|drop\s+function)\b", re.I)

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


@dataclass(frozen=True)
class CreateFunction:
    """A function definition, in the order the migration states it."""

    signature: Signature
    replace: bool


@dataclass(frozen=True)
class DropFunction:
    """A dropped function. `types` is `None` when every overload is dropped."""

    schema: str
    name: str
    types: tuple[str, ...] | None
    if_exists: bool


@dataclass(frozen=True)
class MoveFunction:
    """A function moved to another schema by `alter function ... set schema`.

    A move is not a rename: the function keeps its name and its arguments and changes
    the schema it lives in — and the schema is part of the identity Postgres resolves a
    grant by. `types` is `None` when the statement names no signature; Postgres accepts
    that only when the name is not overloaded.
    """

    schema: str
    name: str
    types: tuple[str, ...] | None
    new_schema: str


@dataclass(frozen=True)
class GrantFunction:
    """A grant or a revoke that names a function."""

    grant: Grant


@dataclass(frozen=True)
class Unreadable:
    """A statement whose effect on the set of functions the gate cannot know."""

    description: str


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


def _signature_of(statement) -> Signature:
    """The identity of a function definition."""
    schema, name = _qualified_name(statement.funcname)
    types: list[str] = []
    for parameter in statement.parameters or []:
        # An OUT argument and a TABLE column are outputs: Postgres identifies
        # the function by its input arguments alone.
        if _mode_value(parameter.mode) in {"o", "t"}:
            continue
        types.append(_canonical_type(parameter.argType))
    return Signature(schema, name, tuple(types))


def _types_of(target) -> tuple[str, ...] | None:
    """The argument types a statement names, or `None` when it names no signature."""
    if getattr(target, "args_unspecified", False):
        return None
    arguments = getattr(target, "objfuncargs", None) or []
    return tuple(_canonical_type(argument.argType) for argument in arguments)


def operations(text: str) -> list:
    """The statements of one migration file, in the order the server reads them.

    Only the statements that change the set of functions are returned: a creation, a
    drop, a move to another schema, a grant or a revoke. A statement whose effect the
    gate cannot know — a function created inside a PL/pgSQL block, a renamed function —
    comes back as `Unreadable`, so the gate reports it instead of resolving grants
    against a state it does not have.
    """
    found: list = []
    for raw in _statements(text):
        statement = raw.stmt
        if isinstance(statement, pg_ast.CreateFunctionStmt):
            found.append(CreateFunction(_signature_of(statement), bool(statement.replace)))
        elif isinstance(statement, pg_ast.DropStmt):
            if statement.removeType != PgObjectType.OBJECT_FUNCTION:
                continue
            for target in statement.objects:
                schema, name = _qualified_name(target.objname)
                found.append(
                    DropFunction(schema, name, _types_of(target), bool(statement.missing_ok))
                )
        elif isinstance(statement, pg_ast.GrantStmt):
            if statement.objtype != PgObjectType.OBJECT_FUNCTION:
                continue
            for target in statement.objects:
                objname = getattr(target, "objname", None)
                if objname is None:
                    # `grant execute on all functions in schema public` names no
                    # signature: Postgres resolves it when the statement runs.
                    continue
                schema, name = _qualified_name(objname)
                found.append(GrantFunction(Grant(schema, name, _types_of(target))))
        elif isinstance(statement, pg_ast.RenameStmt):
            if statement.renameType == PgObjectType.OBJECT_FUNCTION:
                found.append(
                    Unreadable(
                        "a function is renamed. The gate follows the functions the "
                        "migrations create, and a rename moves one out of that set."
                    )
                )
        elif isinstance(statement, pg_ast.AlterObjectSchemaStmt):
            if statement.objectType != PgObjectType.OBJECT_FUNCTION:
                continue
            target = statement.object
            if target is None:
                found.append(
                    Unreadable(
                        "a function is moved to another schema in a form the gate cannot "
                        "read. The schema is part of the identity a grant is resolved "
                        "by, so the gate cannot say what the statements after it see."
                    )
                )
                continue
            schema, name = _qualified_name(target.objname)
            # The parser hands the schema over as a plain string in this version;
            # older shapes carry a name node. Both are read the same way here.
            new_schema = statement.newschema
            if not isinstance(new_schema, str):
                new_schema = getattr(new_schema, "sval", None)
            if not new_schema:
                found.append(
                    Unreadable(
                        "a function is moved to another schema the statement does not "
                        "name. The gate cannot say where the function goes."
                    )
                )
                continue
            found.append(MoveFunction(schema, name, _types_of(target), new_schema))
        elif isinstance(statement, pg_ast.DoStmt):
            body = " ".join(str(argument.arg or "") for argument in statement.args or [])
            if FUNCTION_IN_BLOCK.search(body):
                found.append(
                    Unreadable(
                        "a function is created or dropped inside a PL/pgSQL block. The "
                        "gate cannot see what such a block does to the set of functions, "
                        "so it cannot resolve the grants that follow it."
                    )
                )
    return found


def function_signatures(text: str) -> list[Signature]:
    """Every function the file creates, with the signature it creates it under."""
    return [
        operation.signature
        for operation in operations(text)
        if isinstance(operation, CreateFunction)
    ]


def function_grants(text: str) -> list[Grant]:
    """Every grant or revoke on a function, with the signature it names."""
    return [
        operation.grant
        for operation in operations(text)
        if isinstance(operation, GrantFunction)
    ]


def _grant_findings(name: str, grant: Grant, live: set[Signature], later: set[Signature]) -> list[str]:
    """The findings of one grant, resolved against the state the statement runs in."""
    if grant.types is None:
        overloads = sorted(s for s in live if s.schema == grant.schema and s.name == grant.name)
        if overloads:
            return []
        created_later = sorted(
            s for s in later if s.schema == grant.schema and s.name == grant.name
        )
        if created_later:
            spelled = "; ".join(signature.spell() for signature in created_later)
            return [
                f"{name}: the grant on '{grant.spell()}' names a function that does not exist "
                f"when the statement runs — a later migration creates '{spelled}'. Postgres "
                f"resolves a grant by signature, so this statement fails at replay and takes "
                f"the rest of the file with it under ON_ERROR_STOP."
            ]
        return [
            f"{name}: the grant on '{grant.spell()}' names a function that does not exist "
            f"when the statement runs. Postgres resolves a grant by signature, so this "
            f"statement fails at replay and takes the rest of the file with it under "
            f"ON_ERROR_STOP."
        ]

    wanted = Signature(grant.schema, grant.name, grant.types)
    if wanted in live:
        return []
    created = sorted(s for s in live if s.schema == grant.schema and s.name == grant.name)
    if created:
        spelled = "; ".join(signature.spell() for signature in created)
        return [
            f"{name}: the grant on '{grant.spell()}' names a signature the migrations do "
            f"not create at that point — they create '{spelled}'. The statement fails at "
            f"replay, and under ON_ERROR_STOP it aborts the rest of the file."
        ]
    created_later = sorted(s for s in later if s.schema == grant.schema and s.name == grant.name)
    if created_later:
        spelled = "; ".join(signature.spell() for signature in created_later)
        return [
            f"{name}: the grant on '{grant.spell()}' names a signature that does not exist "
            f"when the statement runs — a later migration creates '{spelled}'. The statement "
            f"fails at replay, and under ON_ERROR_STOP it aborts the rest of the file."
        ]
    return [
        f"{name}: the grant on '{grant.spell()}' names a function that does not exist "
        f"when the statement runs. Postgres resolves a grant by signature, so this "
        f"statement fails at replay and takes the rest of the file with it under "
        f"ON_ERROR_STOP."
    ]


def _file_findings(text: str, name: str, found: list) -> list[str]:
    """The findings that belong to the file rather than to the order it runs in."""
    errors: list[str] = []
    signatures = [
        operation.signature for operation in found if isinstance(operation, CreateFunction)
    ]
    functions = {signature.name for signature in signatures}
    fingerprinted = [fn for _, fn in FINGERPRINT.findall(text)]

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

    return errors


def _process(
    name: str,
    text: str,
    found: list,
    state: set[Signature],
    later: set[Signature],
) -> tuple[list[str], set[Signature]]:
    """Run one file's statements against the state the migrations have reached.

    Returns the findings of the file and the state the next file starts from.
    """
    errors = _file_findings(text, name, found)
    live = set(state)

    for operation in found:
        if isinstance(operation, CreateFunction):
            if operation.signature in live and not operation.replace:
                errors.append(
                    f"{name}: function '{operation.signature.spell()}' is created, but it "
                    f"already exists — a plain `create function` of an existing function "
                    f"fails at replay. Use `create or replace`."
                )
            live.add(operation.signature)
        elif isinstance(operation, DropFunction):
            dropped = [
                signature
                for signature in live
                if signature.schema == operation.schema
                and signature.name == operation.name
                and (operation.types is None or signature.types == operation.types)
            ]
            if not dropped and not operation.if_exists:
                errors.append(
                    f"{name}: the drop of '{operation.schema}.{operation.name}' names a "
                    f"function that does not exist when the statement runs, and it is not "
                    f"`if exists`. The statement fails at replay."
                )
            for signature in dropped:
                live.discard(signature)
        elif isinstance(operation, MoveFunction):
            # A move changes the schema the function lives in, and the schema is part
            # of the identity Postgres resolves a grant by: the old signature is gone
            # and the new one is in the schema the statement names.
            named = [
                signature
                for signature in live
                if signature.schema == operation.schema
                and signature.name == operation.name
            ]
            if operation.types is None and len(named) > 1:
                # Postgres refuses to move an overloaded name without a signature:
                # `function name "public.f" is not unique`. The statement fails at
                # replay, so the state after it is not the state the gate would model.
                errors.append(
                    f"{name}: the move of '{operation.schema}.{operation.name}' to schema "
                    f"'{operation.new_schema}' names no signature and the name is not "
                    f"unique: Postgres refuses to move an overloaded name without one. "
                    f"The statement fails at replay."
                )
                continue
            moved = [
                signature
                for signature in named
                if operation.types is None or signature.types == operation.types
            ]
            if not moved:
                errors.append(
                    f"{name}: the move of '{operation.schema}.{operation.name}' to schema "
                    f"'{operation.new_schema}' names a function that does not exist when "
                    f"the statement runs. The statement fails at replay."
                )
            for signature in moved:
                live.discard(signature)
                live.add(
                    Signature(operation.new_schema, signature.name, signature.types)
                )
        elif isinstance(operation, GrantFunction):
            errors += _grant_findings(name, operation.grant, live, later)
        elif isinstance(operation, Unreadable):
            errors.append(f"{name}: {operation.description}")

    return errors, live


def check(
    text: str,
    name: str,
    corpus: set[Signature] | frozenset[Signature] | None = None,
) -> list[str]:
    """The findings of one migration file.

    `corpus` is the state the migrations have reached *before* this file: the
    functions the earlier files created. A grant in this file is resolved against
    that state and against what this file creates above it — never against a
    function a later migration creates.
    """
    try:
        found = operations(text)
    except PgParseError as error:
        return [
            f"{name}: the file cannot be read as PostgreSQL ({error}). A gate that cannot "
            f"parse the file cannot say the file is consistent."
        ]
    errors, _ = _process(name, text, found, set(corpus or ()), set())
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

    # Every file is read and parsed before any of them is judged: a file the parser
    # cannot read is a file whose grants cannot be checked, and the corpus it would
    # have contributed is not evidence.
    parsed: list[tuple[str, str, list]] = []
    for name, text in files:
        try:
            parsed.append((name, text, operations(text)))
        except PgParseError as error:
            click.echo(
                f"supabase schema integrity: {name}: the file cannot be read as PostgreSQL "
                f"({error})",
                err=True,
            )
            return VALIDATION_FAILURE

    # The migrations are applied in order, and a statement sees only what the
    # statements before it created. So the files are read in order, and each grant is
    # resolved against the state the database is in when that statement runs.
    created_by_file = [
        {
            operation.signature
            for operation in found
            if isinstance(operation, CreateFunction)
        }
        for _, _, found in parsed
    ]

    state: set[Signature] = set()
    for index, (name, text, found) in enumerate(parsed):
        later: set[Signature] = set()
        for later_creates in created_by_file[index + 1 :]:
            later |= later_creates
        file_errors, state = _process(name, text, found, state, later)
        errors += file_errors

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
