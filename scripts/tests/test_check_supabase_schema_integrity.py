#!/usr/bin/env python3
"""Tests for check-supabase-schema-integrity.py.

Same reason as every other gate self-test in this directory: a gate that has only ever
reported success is indistinguishable from a gate that cannot fail, and the defect class
this repository keeps hitting is exactly that.

The checks here are on `check()` — the rule — not on the repository. The repository passing
says the migration file is fine; it says nothing about whether the rule can see a problem,
which is the only question that can bite tomorrow.
"""

import importlib.util
import pathlib
import tempfile
import unittest

_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent


def _load():
    path = _ROOT / "scripts" / "check-supabase-schema-integrity.py"
    spec = importlib.util.spec_from_file_location("check_supabase_schema_integrity", path)
    module = importlib.util.module_from_spec(spec)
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
        corpus = {"sync_ghost": {("text",)}}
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


if __name__ == "__main__":
    unittest.main()
