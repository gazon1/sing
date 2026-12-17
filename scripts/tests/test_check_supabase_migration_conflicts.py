"""Tests for scripts/check-supabase-migration-conflicts.py.

The gate exists for the two declarations PostgreSQL accepts twice: an index
name that is created again, and a function signature that is declared again
inside one file. Both are silent on a live server, so both have to be found
before the corpus gets there.

The tests plant each of them in a temporary corpus and assert that the gate
reports them, and plant the shapes that look like them but are not — an index
that is dropped before it is created again, a function that a later migration
replaces, two overloads, a declaration inside a string — and assert that the
gate is quiet.
"""

import importlib.util
import pathlib
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
MODULE_PATH = ROOT / "scripts" / "check-supabase-migration-conflicts.py"
spec = importlib.util.spec_from_file_location("check_supabase_migration_conflicts", MODULE_PATH)
conflicts = importlib.util.module_from_spec(spec)
sys.modules["check_supabase_migration_conflicts"] = conflicts
spec.loader.exec_module(conflicts)


def _corpus(case: unittest.TestCase, *files: tuple[str, str]) -> list[pathlib.Path]:
    """A temporary corpus of migration files, removed when the case ends."""
    holder = tempfile.TemporaryDirectory(prefix="migrations-")
    case.addCleanup(holder.cleanup)
    directory = pathlib.Path(holder.name)
    written: list[pathlib.Path] = []
    for name, text in files:
        path = directory / name
        path.write_text(text, encoding="utf-8")
        written.append(path)
    return written


class IndexConflictTest(unittest.TestCase):
    """An index name is unique per schema, so it is declared once."""

    def test_the_same_index_name_in_one_file_is_reported(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create table t (a int);\n"
                "create index t_a_idx on t (a);\n"
                "create index if not exists t_a_idx on t (a);\n",
            )
        )
        findings = conflicts.check_corpus(files).findings
        self.assertEqual(1, len(findings), findings)
        self.assertIn("t_a_idx", findings[0])

    def test_the_same_index_name_in_two_files_is_reported(self):
        files = _corpus(self,
            ("2026-01-01-a.sql", "create table t (a int);\ncreate index t_a_idx on t (a);\n"),
            ("2026-01-02-b.sql", "create index if not exists t_a_idx on t (a);\n"),
        )
        findings = conflicts.check_corpus(files).findings
        self.assertEqual(1, len(findings), findings)
        self.assertIn("t_a_idx", findings[0])

    def test_an_index_that_was_dropped_first_may_be_created_again(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create table t (a int);\n"
                "create index t_a_idx on t (a);\n"
                "drop index if exists t_a_idx;\n"
                "create index t_a_idx on t (a, a);\n",
            )
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)

    def test_an_index_of_another_schema_is_another_index(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create table public.t (a int);\n"
                "create table other.t (a int);\n"
                "create index t_a_idx on public.t (a);\n"
                "create index t_a_idx on other.t (a);\n",
            )
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)

    def test_an_index_the_server_names_is_not_a_declaration(self):
        files = _corpus(self,
            ("2026-01-01-a.sql", "create table t (a int);\ncreate index on t (a);\n")
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)


class FunctionConflictTest(unittest.TestCase):
    """One function signature is declared once in one file."""

    def test_the_same_signature_twice_in_one_file_is_reported(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create function public.f(a bigint) returns int language sql as $$ select 1 $$;\n"
                "create or replace function public.f(a bigint) returns int language sql "
                "as $$ select 2 $$;\n",
            )
        )
        findings = conflicts.check_corpus(files).findings
        self.assertEqual(1, len(findings), findings)
        self.assertIn("public.f(bigint)", findings[0])

    def test_the_same_function_in_two_files_is_the_migration_way(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create function public.f(a bigint) returns int language sql as $$ select 1 $$;\n",
            ),
            (
                "2026-01-02-b.sql",
                "create or replace function public.f(a bigint) returns int language sql "
                "as $$ select 2 $$;\n",
            ),
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)

    def test_two_overloads_are_two_functions(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create function public.f(a bigint) returns int language sql as $$ select 1 $$;\n"
                "create function public.f(a text) returns int language sql as $$ select 1 $$;\n",
            )
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)

    def test_an_out_parameter_is_not_part_of_the_identity(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create function public.f(a text) returns int language sql as $$ select 1 $$;\n"
                "create function public.f(a text, out b text) returns int language sql "
                "as $$ select 1 $$;\n",
            )
        )
        findings = conflicts.check_corpus(files).findings
        self.assertEqual(1, len(findings), findings)

    def test_an_inout_parameter_is_part_of_the_identity(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create function public.f(a text, inout b int) returns int language sql "
                "as $$ select 1 $$;\n"
                "create function public.f(a text, inout b int) returns int language sql "
                "as $$ select 2 $$;\n",
            )
        )
        findings = conflicts.check_corpus(files).findings
        self.assertEqual(1, len(findings), findings)
        self.assertIn("public.f(text, integer)", findings[0])

    def test_two_spellings_of_one_type_are_one_function(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create function public.f(a bigint) returns int language sql as $$ select 1 $$;\n"
                "create function public.f(a int8) returns int language sql as $$ select 1 $$;\n",
            )
        )
        findings = conflicts.check_corpus(files).findings
        self.assertEqual(1, len(findings), findings)

    def test_a_function_of_another_schema_is_another_function(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create function public.f(a bigint) returns int language sql as $$ select 1 $$;\n"
                "create function other.f(a bigint) returns int language sql as $$ select 1 $$;\n",
            )
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)


class WhatIsNotADeclarationTest(unittest.TestCase):
    """Text that only LOOKS like a declaration is not one."""

    def test_a_declaration_inside_a_string_is_not_a_declaration(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create table t (a text default 'create index t_a_idx on t (a)');\n",
            )
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)

    def test_a_declaration_inside_a_comment_is_not_a_declaration(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "-- create index t_a_idx on t (a);\n"
                "/* create function public.f(a bigint) returns int */\n",
            )
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)

    def test_a_declaration_inside_a_dollar_quoted_body_is_not_a_declaration(self):
        files = _corpus(self,
            (
                "2026-01-01-a.sql",
                "create function public.f() returns int language plpgsql as $$\n"
                "begin\n"
                "  create index t_a_idx on t (a);\n"
                "  return 1;\n"
                "end;\n"
                "$$;\n",
            )
        )
        self.assertEqual([], conflicts.check_corpus(files).findings)


class TheCorpusOfThisRepositoryTest(unittest.TestCase):
    """The corpus this repository ships has to be clean."""

    def test_the_migrations_declare_every_name_once(self):
        verdict, corpus = conflicts.check_directory(conflicts.DEFAULT_DIR)
        self.assertEqual([], corpus.findings)
        self.assertEqual(conflicts.CLEAN, verdict)


class FailClosedTest(unittest.TestCase):
    """A corpus that could not be read is not a clean corpus."""

    def test_an_empty_directory_is_not_a_clean_corpus(self):
        with tempfile.TemporaryDirectory() as directory:
            verdict, _ = conflicts.check_directory(pathlib.Path(directory))
        self.assertEqual(conflicts.IO_ERROR, verdict)

    def test_a_file_that_does_not_parse_is_not_a_clean_corpus(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "2026-01-01-a.sql"
            path.write_text("create table t (a int\n", encoding="utf-8")
            verdict, _ = conflicts.check_directory(pathlib.Path(directory))
        self.assertEqual(conflicts.IO_ERROR, verdict)

    def test_a_missing_file_is_not_a_clean_corpus(self):
        with tempfile.TemporaryDirectory() as directory:
            verdict, _ = conflicts.check_directory(pathlib.Path(directory) / "nowhere")
        self.assertEqual(conflicts.IO_ERROR, verdict)


if __name__ == "__main__":
    unittest.main()
