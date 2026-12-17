#!/usr/bin/env python3
"""check-supabase-migration-conflicts.py — the declarations PostgreSQL accepts twice.

## Why this exists (2026-12-17)

The migration corpus is applied to a real PostgreSQL now, and the gate that used
to read the corpus with its own model of PostgreSQL is gone. That is the right
shape: PostgreSQL checks its own SQL, and a server that accepted the migrations
has accepted them.

It left a gap, and the gap is exactly what a server cannot report. Two
declarations are accepted by PostgreSQL **without an error**:

1. `create index if not exists` on a name that already exists is a silent
   no-op. The second declaration of an index name in the corpus is therefore
   invisible — the server keeps the first index and says nothing about the
   second one, which may well have had another definition.
2. `create or replace function` replaces the definition of a function that
   already exists. Two declarations of one signature inside one file are
   invisible as well: the second one wins.

Both are conflicts this repository does not want, and both are cheap to find
before the corpus reaches a server. So the corpus is read again — but only for
these two invariants, and with PostgreSQL's own parser rather than with a
second model of PostgreSQL.

## What is checked

1. **One index name, once in the corpus.** The name of an index is unique per
   schema in PostgreSQL, so a name declared twice is a conflict. A declaration
   that follows a `drop index` of the same name is not: that is how a
   migration redefines an index on purpose, and the drop is in the corpus too.
2. **One function signature, once in a file.** Within one migration file a
   function is declared once. Across files it may be declared again — that is
   how a migration evolves a function — so the rule is per file, and the
   signature is the whole identity: the schema, the name and the input types.
   Two overloads are two functions, and `out` parameters are not part of it.

## How the corpus is read

With `pglast` — the PostgreSQL parser, already a dependency of this tooling
for the sync allowlist gate. The statements are read from the parsed tree, so
a name inside a string, a comment or a dollar-quoted body is not a
declaration, and the types are the ones PostgreSQL itself resolved.

What the reader cannot see is reported, never passed over: the body of a
`do $$ ... $$` block is a program the parser hands over as text, so a
declaration inside one is not read. The corpus has one such block and it
declares no index and no function; the gate says so on every run rather than
leaving the reader to guess.

## What this script does NOT check

It does not check that the migrations apply — the integration suite applies
them to a real PostgreSQL, and that is the check that matters. It does not
read the fingerprints of the functions, the policies, the grants or the
tables: the integration suite reads those out of the live catalog, where the
truth is, and a second reader of them here would be a second source of truth.

Usage:
    python3 scripts/check-supabase-migration-conflicts.py
    python3 scripts/check-supabase-migration-conflicts.py --json
    python3 scripts/check-supabase-migration-conflicts.py --dir <path>

Exit codes:
    0 — the corpus declares every index name and every function signature once
    1 — a conflict was found
    2 — the corpus could not be read or parsed, so it was not checked
"""

from __future__ import annotations

import json
import pathlib
import sys

import click
from pglast import ast, parse_sql
from pglast.enums import FunctionParameterMode, ObjectType
from pglast.parser import ParseError

_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run  # noqa: E402

CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_DIR = ROOT / "infra" / "supabase" / "migrations"

#: The types PostgreSQL spells in more than one way. `int8` and `bigint` are
#: one type, and a function that takes one is the function that takes the
#: other: without this map the reader would call two declarations of one
#: function two functions, and the rule would miss the conflict it is for.
TYPE_ALIASES = {
    "bool": "boolean",
    "bpchar": "character",
    "float4": "real",
    "float8": "double precision",
    "int2": "smallint",
    "int4": "integer",
    "int8": "bigint",
    "timestamptz": "timestamp with time zone",
    "timetz": "time with time zone",
    "varbit": "bit varying",
    "varchar": "character varying",
}


def _canonical_type(type_name: ast.TypeName) -> str:
    """The type as PostgreSQL names it, in one spelling.

    The alias map and the type modifier are both part of the identity: a
    function that takes `numeric` and one that takes `numeric(10,2)` are two
    functions, and `int[]` is not `int`.
    """
    names = [str(part.sval) for part in type_name.names]
    if not names:
        return "?"
    if len(names) == 2 and names[0] == "pg_catalog":
        name = TYPE_ALIASES.get(names[1], names[1])
    elif len(names) == 1:
        # The parser keeps the spelling the file used for the types it knows
        # by their internal name, so `int8` and `bigint` arrive in two shapes
        # and are one type.
        name = TYPE_ALIASES.get(names[0], names[0])
    else:
        name = ".".join(names)
    modifiers = [_type_modifier(modifier) for modifier in type_name.typmods or []]
    if modifiers:
        name = f"{name}({', '.join(modifiers)})"
    for bound in type_name.arrayBounds or []:
        name = f"{name}[]"
    return name


def _type_modifier(modifier: object) -> str:
    """One type modifier — `numeric(10,2)` holds two of them — as text."""
    value = getattr(modifier, "val", None)
    if value is not None:
        ival = getattr(value, "ival", None)
        if ival is not None:
            return str(ival)
        return str(value.sval)
    ival = getattr(modifier, "ival", None)
    return str(ival) if ival is not None else str(modifier)


def _input_types(statement: ast.CreateFunctionStmt) -> list[str]:
    """The input types of a function, in order.

    `out` parameters are not inputs: PostgreSQL does not identify a function
    by them, and a function that only differs in them is the same function.
    `inout` and `variadic` are inputs.
    """
    types: list[str] = []
    for parameter in statement.parameters or []:
        mode = parameter.mode
        if mode == FunctionParameterMode.FUNC_PARAM_OUT:
            continue
        if mode == FunctionParameterMode.FUNC_PARAM_TABLE:
            continue
        types.append(_canonical_type(parameter.argType))
    return types


def _function_signature(statement: ast.CreateFunctionStmt) -> str:
    """The signature that identifies a function: schema, name, input types."""
    parts = [str(part.sval) for part in statement.funcname]
    schema = parts[0] if len(parts) > 1 else "public"
    name = parts[-1]
    types = ", ".join(_input_types(statement))
    return f"{schema}.{name}({types})"


def _index_key(statement: ast.IndexStmt) -> tuple[str, str] | None:
    """The (schema, name) of an index, or None when the name is the server's.

    `create index on t (a)` leaves the name to the server, which picks one;
    there is no name to compare, so there is nothing to report.
    """
    if not statement.idxname:
        return None
    schema = statement.relation.schemaname or "public"
    return schema, statement.idxname


def _dropped_index_names(statement: ast.DropStmt) -> list[tuple[str, str]]:
    """The indexes a `drop index` removes."""
    if statement.removeType != ObjectType.OBJECT_INDEX:
        return []
    names: list[tuple[str, str]] = []
    for entry in statement.objects:
        parts = [str(part.sval) for part in entry]
        if not parts:
            continue
        schema = parts[0] if len(parts) > 1 else "public"
        names.append((schema, parts[-1]))
    return names


def _statements_of(text: str) -> list[ast.Node]:
    """The statements of a migration file, in the order they run."""
    statements: list[ast.Node] = []
    for raw in parse_sql(text):
        statements.append(raw.stmt)
    return statements


class Corpus:
    """What the corpus says, and what the reader could not see."""

    def __init__(self, findings: list[str], blind_spots: list[str]) -> None:
        self.findings = findings
        self.blind_spots = blind_spots


def check_corpus(files: list[pathlib.Path]) -> Corpus:
    """The conflicts the corpus declares, in the order the files apply."""
    findings: list[str] = []
    blind_spots: list[str] = []
    # The index names that are in force, and where they were declared.
    indexes: dict[tuple[str, str], str] = {}
    # The functions each file declares: the signature and the file it is in.
    for path in files:
        declared_here: dict[str, str] = {}
        for statement in _statements_of(path.read_text(encoding="utf-8")):
            if isinstance(statement, ast.DoStmt):
                blind_spots.append(
                    f"{path.name}: a do block holds a program the reader cannot see into — "
                    f"a declaration inside it is not read"
                )
                continue
            if isinstance(statement, ast.DropStmt):
                for key in _dropped_index_names(statement):
                    indexes.pop(key, None)
                continue
            if isinstance(statement, ast.IndexStmt):
                key = _index_key(statement)
                if key is None:
                    continue
                if key in indexes:
                    findings.append(
                        f"{path.name}: index '{key[1]}' is created more than once in the "
                        f"migrations — {indexes[key]} creates it, and this file creates it "
                        f"again. PostgreSQL names an index once per schema, so the second "
                        f"creation is either an error or a silent no-op."
                    )
                    continue
                indexes[key] = path.name
                continue
            if isinstance(statement, ast.CreateFunctionStmt):
                signature = _function_signature(statement)
                if signature in declared_here:
                    findings.append(
                        f"{path.name}: function '{signature}' is declared more than once in "
                        f"this file. The second declaration replaces the first one without "
                        f"an error, so the file does not say which of the two it means."
                    )
                    continue
                declared_here[signature] = path.name
    return Corpus(findings, blind_spots)


def migration_files(directory: pathlib.Path) -> list[pathlib.Path]:
    """The migration files, in the order they are applied."""
    return sorted(directory.glob("*.sql"))


def check_directory(directory: pathlib.Path, quiet: bool = False) -> tuple[int, Corpus]:
    """The verdict for a directory of migrations, and what the reader saw."""
    files = migration_files(directory)
    if not files:
        click.echo(f"::error::no migration files under {directory} — nothing was checked", err=True)
        return IO_ERROR, Corpus([], [])
    try:
        corpus = check_corpus(files)
    except ParseError as error:
        click.echo(f"::error::a migration file does not parse: {error}", err=True)
        return IO_ERROR, Corpus([], [])
    except OSError as error:
        click.echo(f"::error::a migration file could not be read: {error}", err=True)
        return IO_ERROR, Corpus([], [])
    except UnicodeDecodeError as error:
        click.echo(f"::error::a migration file is not text: {error}", err=True)
        return IO_ERROR, Corpus([], [])
    if corpus.findings:
        click.echo(f"migration conflicts: {len(corpus.findings)} conflict(s)", err=True)
        for finding in corpus.findings:
            click.echo(f"  {finding}", err=True)
        return VALIDATION_FAILURE, corpus
    if not quiet:
        click.echo(f"migration conflicts: {len(files)} migration(s), every name declared once")
        for spot in corpus.blind_spots:
            click.echo(f"  not read: {spot}")
    return CLEAN, corpus


def main_for(directory: pathlib.Path) -> int:
    """The verdict for a directory of migrations. Zero when they agree."""
    verdict, _ = check_directory(directory)
    return verdict


@click.command()
@click.option("--dir", "directory", default=str(DEFAULT_DIR), help="The migration directory.")
@click.option("--json", "emit_json", is_flag=True, help="Emit the verdict as JSON.")
@click.option("--quiet", is_flag=True, help="Print the findings only.")
@click.pass_context
def cli(ctx: click.Context, directory: str, emit_json: bool, quiet: bool) -> None:
    """Report the declarations PostgreSQL accepts twice."""
    verdict, corpus = check_directory(pathlib.Path(directory), quiet=quiet)
    if emit_json:
        click.echo(
            json.dumps(
                {
                    "passed": verdict == CLEAN,
                    "blocking_errors": corpus.findings,
                    "violations": [{"rule": "migration-conflict", "message": f} for f in corpus.findings],
                },
                ensure_ascii=False,
            )
        )
    raise ctx.exit(verdict)


if __name__ == "__main__":
    raise SystemExit(run(cli))
