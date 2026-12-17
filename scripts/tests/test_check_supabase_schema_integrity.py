#!/usr/bin/env python3
"""Tests for check-supabase-schema-integrity.py.

Same reason as every other gate self-test in this directory: a gate that has only ever
reported success is indistinguishable from a gate that cannot fail, and the defect class
this repository keeps hitting is exactly that.

The checks here are on `check()` — the rule — not on the repository. The repository passing
says the migration file is fine; it says nothing about whether the rule can see a problem,
which is the only question that can bite tomorrow.
"""

import contextlib
import importlib.util
import io
import pathlib
import sys
import tempfile
import unittest

_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent


def _load():
    path = _ROOT / "scripts" / "check-supabase-schema-integrity.py"
    spec = importlib.util.spec_from_file_location("check_supabase_schema_integrity", path)
    module = importlib.util.module_from_spec(spec)
    # The module has to be in `sys.modules` before it runs: a dataclass looks its own
    # module up there while it is being created.
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


gate = _load()

ONE_FUNCTION = """
-- Fingerprint
--
--   0123456789abcdef0123456789abcdef  sync_health()
--
create or replace function public.sync_health()
returns integer language sql as $$ select 1 $$;

create table if not exists sync_tasks (
    id uuid primary key
);

create policy sync_tasks_owner_policy on sync_tasks
    using (owner_id = auth.uid());
"""


def migration(*statements: str, names: tuple[str, ...] = ("f",)) -> str:
    """A migration file with a fingerprint line for every function it defines."""
    header = "\n".join(f"--   0123456789abcdef0123456789abcdef  {name}(any)" for name in names)
    body = "\n".join(statements)
    return f"\n-- Fingerprint\n--\n{header}\n--\n{body}\n"


class FingerprintAgreementTest(unittest.TestCase):
    def test_a_consistent_file_reports_nothing(self):
        self.assertEqual([], gate.check(ONE_FUNCTION, "m.sql"))

    def test_a_function_without_a_fingerprint_is_reported(self):
        # The dominant failure: somebody adds a function and forgets the header, which
        # leaves the file asserting less than it does.
        broken = ONE_FUNCTION + (
            "\ncreate or replace function public.sync_newcomer(p_type text)\n"
            "returns text as $$ select p_type $$ language sql;\n"
        )
        errors = gate.check(broken, "m.sql")
        self.assertTrue(any("sync_newcomer" in e for e in errors), errors)

    def test_a_fingerprint_without_a_function_is_reported(self):
        # The other direction, which is easy to forget when only the "new thing fails"
        # case is covered: a deleted function leaves its claim behind, and the header then
        # asserts something the capture does not contain.
        stale = ONE_FUNCTION.replace(
            "--   0123456789abcdef0123456789abcdef  sync_health()",
            "--   0123456789abcdef0123456789abcdef  sync_health()\n"
            "--   fedcba9876543210fedcba9876543210  sync_removed()",
        )
        errors = gate.check(stale, "m.sql")
        self.assertTrue(any("sync_removed" in e for e in errors), errors)

    def test_a_duplicate_function_is_reported(self):
        twice = ONE_FUNCTION + (
            "\ncreate or replace function public.sync_health()\n"
            "returns integer language sql as $$ select 2 $$;\n"
        )
        errors = gate.check(twice, "m.sql")
        self.assertTrue(any("more than once" in e for e in errors), errors)

    def test_an_overload_is_not_a_duplicate(self):
        # Postgres keeps two functions of one name apart by their argument types, so two
        # definitions of one *name* are not a file that claims to be one capture. Only two
        # definitions of one *signature* are.
        overloaded = migration(
            "create or replace function public.f(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "create or replace function public.f(p_value integer) returns integer "
            "language sql as $$ select p_value $$;",
        )
        self.assertEqual([], gate.check(overloaded, "m.sql"))

    def test_a_duplicate_index_is_reported(self):
        # Postgres index names are global and the second creation silently replaces the
        # first, so this one fails quietly at replay time and not at all in review.
        body = ONE_FUNCTION + (
            "\ncreate index if not exists sync_tasks_idx on sync_tasks (id);\n"
            "create index if not exists sync_tasks_idx on sync_tasks (owner_id);\n"
        )
        errors = gate.check(body, "m.sql")
        self.assertTrue(any("sync_tasks_idx" in e for e in errors), errors)


class PolicyTargetTest(unittest.TestCase):
    def test_a_policy_on_an_undefined_table_is_reported(self):
        broken = ONE_FUNCTION + (
            "\ncreate policy sync_notes_owner_policy on sync_notes using (true);\n"
        )
        errors = gate.check(broken, "m.sql")
        self.assertTrue(any("sync_notes" in e for e in errors), errors)

    def test_a_policy_on_a_defined_table_is_accepted(self):
        self.assertEqual([], gate.check(ONE_FUNCTION, "m.sql"))


class GrantSignatureTest(unittest.TestCase):
    """A grant is resolved by signature, so a grant on a signature nobody creates fails.

    The failure it caused: `2026-10-07-sync_schema.sql` granted EXECUTE on
    `sync_events_since(bigint, integer)` while the file creates the function with a third
    defaulted argument. The statement failed at replay, and under `ON_ERROR_STOP` it
    aborted the rest of the file — including the `sync_field_allowlist` seed, without
    which the server refuses every write. Nothing in the file said so, and the gate that
    reads the file did not look.
    """

    ONE_FUNCTION_WITH_A_GRANT = """
-- Fingerprint
--
--   0123456789abcdef0123456789abcdef  sync_events_since(p_since_lsn bigint, p_limit integer, p_profile text)
--
create or replace function public.sync_events_since(p_since_lsn bigint, p_limit integer, p_profile text default '')
returns jsonb language sql as $$ select '[]'::jsonb $$;

grant execute on function public.sync_events_since(bigint, integer, text) to authenticated;
"""

    def test_a_grant_on_the_created_signature_is_accepted(self):
        self.assertEqual([], gate.check(self.ONE_FUNCTION_WITH_A_GRANT, "m.sql"))

    def test_a_grant_on_a_signature_the_file_does_not_create_is_reported(self):
        broken = self.ONE_FUNCTION_WITH_A_GRANT.replace(
            "grant execute on function public.sync_events_since(bigint, integer, text)",
            "grant execute on function public.sync_events_since(bigint, integer)",
        )
        errors = gate.check(broken, "m.sql")
        self.assertTrue(any("sync_events_since(bigint, integer)" in e for e in errors), errors)

    def test_a_grant_on_a_function_nobody_creates_is_reported(self):
        # The other half: the function is not in the file at all. The statement cannot
        # resolve, and a grant that cannot resolve is not a permission — it is a claim.
        broken = self.ONE_FUNCTION_WITH_A_GRANT + (
            "\ngrant execute on function public.sync_ghost(text) to authenticated;\n"
        )
        errors = gate.check(broken, "m.sql")
        self.assertTrue(any("sync_ghost" in e for e in errors), errors)

    def test_a_granted_function_may_be_created_in_another_file(self):
        # The migrations are a sequence, so a grant may name a function another file
        # creates. The corpus is what the directory holds; a grant resolved against it is
        # fine, and a gate that reported it would train everyone to ignore the gate.
        corpus = {gate.Signature("public", "sync_ghost", ("pg_catalog.text",))}
        granted = "\ngrant execute on function public.sync_ghost(text) to authenticated;\n"
        errors = gate.check(ONE_FUNCTION + granted, "m.sql", corpus)
        self.assertEqual([], errors)

    def test_a_default_argument_does_not_change_the_signature(self):
        # The parameter is named, typed and defaulted. The grant names the type only, and
        # the two have to be read as the same signature — a rule that dropped the default
        # would report a grant that resolves.
        granted = """
-- Fingerprint
--
--   0123456789abcdef0123456789abcdef  sync_paged(p_since_lsn bigint, p_profile text)
--
create or replace function public.sync_paged(p_since_lsn bigint, p_profile text default '')
returns jsonb language sql as $$ select '[]'::jsonb $$;

grant execute on function public.sync_paged(bigint, text) to authenticated;
"""
        errors = gate.check(granted, "m.sql")
        self.assertEqual([], errors)

    def test_a_grant_quoted_in_a_comment_is_not_a_grant(self):
        # A comment that quotes a grant would make the grant look real, and a rule that
        # read it would report a file that is fine.
        commented = ONE_FUNCTION + (
            "\n-- grant execute on function public.sync_ghost(text) to authenticated;\n"
        )
        errors = gate.check(commented, "m.sql")
        self.assertFalse(any("sync_ghost" in e for e in errors), errors)

    def test_a_revocation_is_checked_like_a_grant(self):
        # A revocation resolves by signature exactly like a grant: it names a function
        # that has to exist for the statement to run.
        revoked = ONE_FUNCTION + (
            "\nrevoke all on function public.sync_ghost(text) from public, anon;\n"
        )
        errors = gate.check(revoked, "m.sql")
        self.assertTrue(any("sync_ghost" in e for e in errors), errors)

    def test_a_grant_that_names_no_signature_covers_every_overload(self):
        # `grant execute on function public.f` names the function, not a signature, and
        # Postgres resolves it to every overload of that name.
        granted = migration(
            "create or replace function public.f(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_grant_that_names_no_signature_and_no_function_is_reported(self):
        granted = migration(
            "create or replace function public.f(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.sync_ghost to authenticated;",
        )
        errors = gate.check(granted, "m.sql")
        self.assertTrue(any("sync_ghost" in e for e in errors), errors)


class SqlLexicalIsolationTest(unittest.TestCase):
    """A string, a comment and a dollar-quoted body are not SQL commands.

    The reader has to know the difference, because a migration is allowed to talk about
    SQL inside a function body — a function that documents the statement it replaces, a
    test fixture, a log line. A reader that cannot tell a command from a quotation
    reports a file that is fine, or passes a file that is not.
    """

    def test_a_body_that_mentions_a_declaration_is_not_a_declaration(self):
        text = migration(
            "create or replace function public.f() returns text language sql as $$\n"
            "create function public.sync_ghost(text)\n"
            "$$;",
            names=("f",),
        )
        self.assertEqual([], gate.check(text, "m.sql"))

    def test_a_body_that_mentions_a_grant_is_not_a_grant(self):
        text = migration(
            "create or replace function public.f() returns text language sql as $$\n"
            "grant execute on function public.sync_ghost(text) to authenticated;\n"
            "$$;",
            names=("f",),
        )
        self.assertEqual([], gate.check(text, "m.sql"))

    def test_a_string_that_mentions_a_grant_is_not_a_grant(self):
        text = migration(
            "create or replace function public.f() returns text language sql as $$\n"
            "    select 'grant execute on function public.sync_ghost(text) to authenticated;';\n"
            "$$;",
            names=("f",),
        )
        self.assertEqual([], gate.check(text, "m.sql"))

    def test_a_doubled_quote_does_not_turn_the_rest_of_the_file_into_a_string(self):
        # `''` is an escaped quote inside a string, not the end of one. A reader that
        # toggles on every quote loses track of where the string ends and reads the rest
        # of the file as string content — including a commented-out grant, which then
        # looks like a real statement.
        text = migration(
            "create or replace function public.f() returns text language sql as $$\n"
            "    select 'it''s a value -- not a comment';\n"
            "$$;",
            "-- grant execute on function public.sync_ghost(text) to authenticated;",
            names=("f",),
        )
        self.assertEqual([], gate.check(text, "m.sql"))

    def test_a_block_comment_inside_a_string_does_not_hide_the_rest_of_the_file(self):
        # The reader that treats `/*` inside a string as a comment swallows everything
        # after it, and a grant that follows the string goes unread — a file with a grant
        # on a function nobody creates passes.
        text = migration(
            "create or replace function public.f() returns text language sql as $$\n"
            "    select 'it''s a value /* not a comment */';\n"
            "$$;",
            "grant execute on function public.sync_ghost(text) to authenticated;",
            names=("f",),
        )
        errors = gate.check(text, "m.sql")
        self.assertTrue(any("sync_ghost" in e for e in errors), errors)

    def test_a_nested_block_comment_is_one_comment(self):
        # PostgreSQL counts the nesting of block comments, so the grant inside this one
        # is commented out.
        text = migration(
            "/* outer /* inner */ grant execute on function public.sync_ghost(text) "
            "to authenticated; */",
            "create or replace function public.f() returns text language sql as $$ "
            "select 'x' $$;",
            names=("f",),
        )
        self.assertEqual([], gate.check(text, "m.sql"))

    def test_a_dollar_quoted_body_ends_where_it_ends(self):
        # The body is closed, and what follows it is a statement again.
        text = migration(
            "create or replace function public.f() returns text language sql as $$\n"
            "    select 'x'\n"
            "$$;",
            "grant execute on function public.sync_ghost(text) to authenticated;",
            names=("f",),
        )
        errors = gate.check(text, "m.sql")
        self.assertTrue(any("sync_ghost" in e for e in errors), errors)

    def test_a_tagged_dollar_quote_is_a_body(self):
        text = migration(
            "create or replace function public.f() returns text language sql as $body$\n"
            "create function public.sync_ghost(text)\n"
            "$body$;",
            names=("f",),
        )
        self.assertEqual([], gate.check(text, "m.sql"))


class ArgumentIdentityTest(unittest.TestCase):
    """Postgres identifies a function by its input argument types.

    Everything else — the parameter's name, its mode, its default, a type modifier — is
    not part of the identity. A reader that guesses the shape of an argument from the
    words it can see reports grants that resolve.
    """

    def _granted(self, definition: str, grant: str) -> str:
        return migration(definition, grant)

    def test_a_multi_word_type_is_one_type(self):
        granted = self._granted(
            "create or replace function public.f(p_at timestamp with time zone) "
            "returns timestamptz language sql as $$ select now() $$;",
            "grant execute on function public.f(timestamp with time zone) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_an_unnamed_multi_word_type_is_one_type(self):
        # The type is the whole argument: there is no name in front of it to tell one
        # word of the type from another. A reader that guesses where the name ends
        # reads the type as `with time zone` and reports a grant that resolves.
        granted = self._granted(
            "create or replace function public.f(timestamp with time zone) returns timestamptz "
            "language sql as $$ select now() $$;",
            "grant execute on function public.f(timestamp with time zone) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_an_unnamed_double_precision_is_one_type(self):
        granted = self._granted(
            "create or replace function public.f(double precision) returns double precision "
            "language sql as $$ select 1 $$;",
            "grant execute on function public.f(double precision) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_double_precision_is_one_type(self):
        granted = self._granted(
            "create or replace function public.f(p_value double precision) returns double "
            "precision language sql as $$ select 1 $$;",
            "grant execute on function public.f(double precision) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_an_unnamed_argument_is_a_type(self):
        granted = self._granted(
            "create or replace function public.f(text, integer) returns text "
            "language sql as $$ select 'x' $$;",
            "grant execute on function public.f(text, integer) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_named_argument_does_not_change_the_identity(self):
        granted = self._granted(
            "create or replace function public.f(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f(text) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_an_out_argument_is_not_part_of_the_identity(self):
        granted = self._granted(
            "create or replace function public.f(in p_value text, out p_count integer) "
            "returns integer language sql as $$ select 1 $$;",
            "grant execute on function public.f(text) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_an_out_argument_is_not_part_of_the_identity_either_way(self):
        # The grant that names the output parameter as an input does not resolve.
        granted = self._granted(
            "create or replace function public.f(in p_value text, out p_count integer) "
            "returns integer language sql as $$ select 1 $$;",
            "grant execute on function public.f(text, integer) to authenticated;",
        )
        errors = gate.check(granted, "m.sql")
        self.assertTrue(errors, errors)

    def test_an_inout_argument_is_an_input(self):
        granted = self._granted(
            "create or replace function public.f(inout p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f(text) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_variadic_argument_is_an_input(self):
        granted = self._granted(
            "create or replace function public.f(variadic p_values text[]) returns text "
            "language sql as $$ select 'x' $$;",
            "grant execute on function public.f(text[]) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_default_does_not_change_the_identity(self):
        granted = self._granted(
            "create or replace function public.f(p_value text default 'x') returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f(text) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_default_with_a_comma_does_not_split_the_arguments(self):
        granted = self._granted(
            "create or replace function public.f(p_value integer default array[1,2]) "
            "returns integer language sql as $$ select p_value $$;",
            "grant execute on function public.f(integer) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_default_with_a_nested_expression_does_not_split_the_arguments(self):
        granted = self._granted(
            "create or replace function public.f(p_value integer default coalesce(1,2)) "
            "returns integer language sql as $$ select p_value $$;",
            "grant execute on function public.f(integer) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_an_array_argument_is_one_type(self):
        granted = self._granted(
            "create or replace function public.f(p_values text[]) returns text "
            "language sql as $$ select 'x' $$;",
            "grant execute on function public.f(text[]) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_schema_qualified_type_is_not_a_public_type(self):
        granted = self._granted(
            "create or replace function public.f(p_value other.mytype) returns text "
            "language sql as $$ select 'x' $$;",
            "grant execute on function public.f(public.mytype) to authenticated;",
        )
        errors = gate.check(granted, "m.sql")
        self.assertTrue(errors, errors)

    def test_a_type_modifier_is_not_part_of_the_identity(self):
        # Postgres stores the modifier beside the type, not inside the identity: the two
        # spellings name one function.
        granted = self._granted(
            "create or replace function public.f(p_value numeric(10,2)) returns numeric "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f(numeric) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_type_alias_names_the_same_type(self):
        granted = self._granted(
            "create or replace function public.f(p_value int8) returns bigint "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f(bigint) to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))

    def test_a_function_with_no_arguments_has_an_empty_signature(self):
        granted = self._granted(
            "create or replace function public.f() returns integer language sql as $$ select 1 $$;",
            "grant execute on function public.f() to authenticated;",
        )
        self.assertEqual([], gate.check(granted, "m.sql"))


class CorpusMatchingTest(unittest.TestCase):
    """The corpus is every migration, not this file's share of it."""

    def test_a_same_named_function_in_this_file_does_not_hide_another_file(self):
        # The migrations are a sequence. This file defines one `sync_events_since` and
        # grants another one, which an earlier file creates. The file's own definition is
        # not the only candidate: a reader that stops at the first match of the name
        # reports a grant that resolves.
        text = migration(
            "create or replace function public.sync_events_since(p_profile text) returns jsonb "
            "language sql as $$ select '[]'::jsonb $$;",
            "grant execute on function public.sync_events_since(bigint, integer, text) "
            "to authenticated;",
            names=("sync_events_since",),
        )
        corpus = {gate.Signature("public", "sync_events_since", (
            "pg_catalog.int8",
            "pg_catalog.int4",
            "pg_catalog.text",
        ))}
        self.assertEqual([], gate.check(text, "m.sql", corpus))

    def test_a_function_in_another_schema_is_not_the_same_function(self):
        # `other.sync_x` and `public.sync_x` are two functions. A reader that matches by
        # name alone lets a grant on a function nobody creates pass.
        text = migration(
            "create or replace function other.sync_x(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.sync_x(text) to authenticated;",
            names=("sync_x",),
        )
        errors = gate.check(text, "m.sql")
        self.assertTrue(any("sync_x" in e for e in errors), errors)

    def test_a_grant_on_a_function_of_another_schema_resolves_there(self):
        text = migration(
            "create or replace function other.sync_x(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function other.sync_x(text) to authenticated;",
            names=("sync_x",),
        )
        self.assertEqual([], gate.check(text, "m.sql"))

    def test_an_overload_in_another_file_resolves(self):
        text = migration(
            "create or replace function public.f(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f(integer) to authenticated;",
        )
        corpus = {gate.Signature("public", "f", ("pg_catalog.int4",))}
        self.assertEqual([], gate.check(text, "m.sql", corpus))

    def test_a_grant_on_a_signature_nobody_creates_is_reported(self):
        text = migration(
            "create or replace function public.f(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f(integer) to authenticated;",
        )
        errors = gate.check(text, "m.sql")
        self.assertTrue(any("public.f(integer)" in e for e in errors), errors)


class LoudFailureTest(unittest.TestCase):
    """A gate that cannot read what it reads about has no evidence.

    The failure this guards: a reader that skips what it does not understand reports
    success. Every one of these cases has to end in a non-zero exit code.
    """

    def test_a_file_that_cannot_be_parsed_is_reported(self):
        broken = "create or replace function public.f( returns integer language sql as $$ x $$;\n"
        errors = gate.check(broken, "m.sql")
        self.assertTrue(errors, errors)

    def test_a_directory_with_a_file_that_cannot_be_parsed_is_a_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "broken.sql"
            path.write_text(
                "create or replace function public.f( returns integer language sql as $$ x $$;\n",
                encoding="utf-8",
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_file_that_cannot_be_read_is_not_a_clean_corpus(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / "binary.sql"
            path.write_bytes(b"\xff\xfe not utf-8 \x00\x01")
            self.assertEqual(gate.IO_ERROR, gate.main_for([directory]))

    def test_a_grant_on_a_function_with_a_broken_body_is_not_skipped(self):
        # The body is not the subject of the rule, but a file the parser cannot read is
        # a file whose grants cannot be checked.
        broken = (
            "create or replace function public.f() returns integer language sql as $$ "
            "select from $$;\n"
            "grant execute on function public.sync_ghost(text) to authenticated;\n"
        )
        errors = gate.check(broken, "m.sql")
        self.assertTrue(errors, errors)


class EmptySubjectTest(unittest.TestCase):
    """The risk is not a bad file, it is a gate with nothing to look at."""

    def test_a_file_with_no_functions_is_consistent(self):
        # Tables and policies only: there is nothing for a fingerprint to disagree with,
        # so this must not be reported. A rule that complained here would train everyone to
        # ignore it.
        tables_only = """
create table if not exists sync_tasks (id uuid primary key);
create policy sync_tasks_owner_policy on sync_tasks using (true);
"""
        self.assertEqual([], gate.check(tables_only, "m.sql"))

    def test_a_missing_directory_is_a_failure_not_a_pass(self):
        # The shape that actually matters: the path moves, or the glob stops matching, and
        # a gate that scans nothing reports success forever.
        #
        # IO_ERROR, not VALIDATION_FAILURE. "Scanned nothing" means the corpus was
        # not read — the path moved — which is a different failure from "the corpus
        # was read and what it says is wrong". This test asserted the validation
        # code, which was true before the gate grew the distinction and has been
        # wrong since; asserting the named constant states the contract instead of
        # a number that can drift silently.
        self.assertEqual(gate.IO_ERROR, gate.main_for(["/nonexistent/migrations"]))

    def test_an_empty_directory_is_a_failure_not_a_pass(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertEqual(gate.IO_ERROR, gate.main_for([d]))

    def test_a_corpus_that_was_read_and_disagrees_is_a_validation_failure(self):
        """The other half of the distinction above.

        Asserting only IO_ERROR would pass if the gate returned 2 for everything.
        The two exit codes mean different things to whatever reads this gate's
        output, so a corpus that *was* scanned has to keep reporting 1.
        """
        with tempfile.TemporaryDirectory() as d:
            path = pathlib.Path(d) / "bad.sql"
            path.write_text(
                "create or replace function public.f() returns int as $$ select 1 $$ language sql;\n",
                encoding="utf-8",
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([d]))


class MigrationOrderTest(unittest.TestCase):
    """The migrations are applied in order, and a statement sees only what came before.

    The order is the whole point: a grant is resolved by signature, and a signature
    exists only once the statement that creates it has run. A reader that resolves a
    grant against the whole history passes a file that fails on a fresh deploy — the
    grant executes before the function exists.
    """

    CREATE_F = (
        "create or replace function public.f(p_value text) returns text "
        "language sql as $$ select p_value $$;"
    )

    def _write(self, directory: str, *entries: tuple[str, tuple[str, ...], list[str]]) -> None:
        """Write migration files in the order they are applied.

        Each entry is a filename, the functions the file creates (so the file's
        fingerprint header agrees with it) and the statements of the file.
        """
        for filename, functions, statements in entries:
            header = "\n".join(
                f"--   0123456789abcdef0123456789abcdef  {name}(x)" for name in functions
            )
            path = pathlib.Path(directory) / filename
            path.write_text(
                f"-- Fingerprint\n--\n{header}\n--\n" + "\n".join(statements) + "\n",
                encoding="utf-8",
            )

    def test_a_grant_on_a_function_an_earlier_migration_creates_is_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                ("002-grant.sql", (), ["grant execute on function public.f(text) to authenticated;"]),
            )
            self.assertEqual(gate.CLEAN, gate.main_for([directory]))

    def test_a_grant_on_a_function_a_later_migration_creates_is_reported(self):
        # The order the other way round: the grant runs before the function exists, so
        # the statement fails on a fresh deploy. A reader that resolves grants against
        # the whole history calls this file fine.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-grant.sql", (), ["grant execute on function public.f(text) to authenticated;"]),
                ("002-create.sql", ("f",), [self.CREATE_F]),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_grant_on_a_function_a_later_migration_creates_says_so(self):
        # The finding has to point at the migration that creates it, or the reader has
        # to go looking for it.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-grant.sql", (), ["grant execute on function public.f(text) to authenticated;"]),
                ("002-create.sql", ("f",), [self.CREATE_F]),
            )
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                gate.main_for([directory])
            self.assertIn("a later migration creates", stderr.getvalue())

    def test_a_grant_above_the_creation_it_names_is_reported(self):
        # The same rule inside one file: the statements run in the order they are
        # written, and a grant above the creation does not see it.
        text = migration(
            "grant execute on function public.f(text) to authenticated;",
            "create or replace function public.f(p_value text) returns text "
            "language sql as $$ select p_value $$;",
        )
        errors = gate.check(text, "m.sql")
        self.assertTrue(
            any("does not exist when the statement runs" in error for error in errors), errors
        )

    def test_a_grant_below_the_creation_it_names_is_accepted(self):
        text = migration(
            "create or replace function public.f(p_value text) returns text "
            "language sql as $$ select p_value $$;",
            "grant execute on function public.f(text) to authenticated;",
        )
        self.assertEqual([], gate.check(text, "m.sql"))

    def test_a_grant_after_a_drop_is_reported(self):
        # The function existed, and the migration dropped it. A grant after the drop
        # names a function that is not there any more.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                ("002-drop.sql", (), ["drop function public.f(text);"]),
                ("003-grant.sql", (), ["grant execute on function public.f(text) to authenticated;"]),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_grant_after_the_function_is_created_again_is_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                ("002-drop.sql", (), ["drop function public.f(text);"]),
                ("003-create.sql", ("f",), [self.CREATE_F]),
                ("004-grant.sql", (), ["grant execute on function public.f(text) to authenticated;"]),
            )
            self.assertEqual(gate.CLEAN, gate.main_for([directory]))

    def test_a_drop_of_a_function_that_does_not_exist_is_reported(self):
        # Postgres fails the statement, and under ON_ERROR_STOP it takes the rest of the
        # file with it. `if exists` is the way to say the drop is optional.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-drop.sql", (), ["drop function public.f(text);"]),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_drop_with_if_exists_is_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-drop.sql", (), ["drop function if exists public.f(text);"]),
            )
            self.assertEqual(gate.CLEAN, gate.main_for([directory]))

    def test_several_overloads_can_be_dropped_at_once(self):
        # `drop function f(a, b), f(c)` removes both, and a grant that names one of them
        # afterwards no longer resolves.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                (
                    "001-create.sql",
                    ("f", "g"),
                    [
                        "create or replace function public.f(p_value text) returns text "
                        "language sql as $$ select p_value $$;",
                        "create or replace function public.g(p_value text) returns text "
                        "language sql as $$ select p_value $$;",
                    ],
                ),
                ("002-drop.sql", (), ["drop function public.f(text), public.g(text);"]),
                ("003-grant.sql", (), ["grant execute on function public.f(text) to authenticated;"]),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_grant_without_a_signature_resolves_against_the_overloads_that_exist(self):
        # `grant execute on function public.f` names the function, and Postgres resolves
        # it to the overloads that exist at that moment.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                ("002-grant.sql", (), ["grant execute on function public.f to authenticated;"]),
            )
            self.assertEqual(gate.CLEAN, gate.main_for([directory]))

    def test_a_grant_without_a_signature_does_not_resolve_against_a_later_overload(self):
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-grant.sql", (), ["grant execute on function public.f to authenticated;"]),
                ("002-create.sql", ("f",), [self.CREATE_F]),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_plain_create_of_an_existing_function_is_reported(self):
        # `create function` of a function that exists fails at replay; only
        # `create or replace` updates one.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                (
                    "002-create.sql",
                    ("f",),
                    [
                        "create function public.f(p_value text) returns text "
                        "language sql as $$ select p_value $$;"
                    ],
                ),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_create_or_replace_of_an_existing_function_is_accepted(self):
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                ("002-replace.sql", ("f",), [self.CREATE_F]),
            )
            self.assertEqual(gate.CLEAN, gate.main_for([directory]))

    def test_a_function_created_inside_a_plpgsql_block_is_reported(self):
        # The block is a string to the grammar, so the gate cannot know what it does to
        # the set of functions. A gate that resolves grants against a state it cannot
        # know is a gate that reports success where it has no evidence.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                (
                    "001-block.sql",
                    (),
                    [
                        "do $do$ begin create function public.f(p_value text) returns text "
                        "language sql as $body$ select p_value $body$; end $do$;"
                    ],
                ),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_renamed_function_is_reported(self):
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                ("002-rename.sql", (), ["alter function public.f(text) rename to g;"]),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_grant_after_the_function_moved_to_another_schema_is_reported(self):
        # `alter function ... set schema` moves the function: it is no longer in the
        # schema the grant names, so the grant fails at replay. A model that ignores the
        # move still holds the old signature and calls the file fine.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                (
                    "002-move.sql",
                    (),
                    ["alter function public.f(text) set schema another_schema;"],
                ),
                (
                    "003-grant.sql",
                    (),
                    ["grant execute on function public.f(text) to authenticated;"],
                ),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_grant_on_the_function_in_its_new_schema_is_accepted(self):
        # The same move, and the grant that names where the function now is: that is a
        # statement that runs.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                (
                    "002-move.sql",
                    (),
                    ["alter function public.f(text) set schema another_schema;"],
                ),
                (
                    "003-grant.sql",
                    (),
                    ["grant execute on function another_schema.f(text) to authenticated;"],
                ),
            )
            self.assertEqual(gate.CLEAN, gate.main_for([directory]))

    def test_a_move_without_a_signature_moves_the_only_overload(self):
        # `alter function public.f set schema s` names no signature: Postgres moves
        # the function when the name is not overloaded, and a grant on the old schema
        # finds nothing after the move.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                (
                    "002-move.sql",
                    (),
                    ["alter function public.f set schema another_schema;"],
                ),
                (
                    "003-grant.sql",
                    (),
                    ["grant execute on function public.f(text) to authenticated;"],
                ),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_move_without_a_signature_of_an_overloaded_name_is_reported(self):
        # The same statement, but the name carries two overloads: Postgres refuses it
        # (`function name "public.f" is not unique`) and the statement fails at replay.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                (
                    "001-create.sql",
                    ("f",),
                    [
                        self.CREATE_F,
                        "create or replace function public.f(p_count integer) returns integer "
                        "language sql as $$ select p_count $$;",
                    ],
                ),
                (
                    "002-move.sql",
                    (),
                    ["alter function public.f set schema another_schema;"],
                ),
                (
                    "003-grant.sql",
                    (),
                    ["grant execute on function public.f(integer) to authenticated;"],
                ),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_move_of_a_function_that_does_not_exist_is_reported(self):
        # The statement names a function nobody created: it fails at replay, and a gate
        # that ignores it cannot say so.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                (
                    "001-move.sql",
                    (),
                    ["alter function public.f(text) set schema another_schema;"],
                ),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))

    def test_a_move_that_names_another_signature_is_reported(self):
        # The move names a signature that does not exist: the overload it names is not
        # the one that moves.
        with tempfile.TemporaryDirectory() as directory:
            self._write(
                directory,
                ("001-create.sql", ("f",), [self.CREATE_F]),
                (
                    "002-move.sql",
                    (),
                    ["alter function public.f(integer) set schema another_schema;"],
                ),
            )
            self.assertEqual(gate.VALIDATION_FAILURE, gate.main_for([directory]))


if __name__ == "__main__":
    unittest.main()
