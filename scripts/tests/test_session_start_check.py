#!/usr/bin/env python3
"""Tests for session-start-check.py — the report a session starts with.

The check answers two questions about the checkout the reader stands in: how
far behind `origin/main` the branch is, and what the checkout carries that
`origin/main` does not have. Neither question may crash the tool — a
checkout without an `origin` is a checkout somebody has, and a check that
dies on it was not run at all.

So the tests drive the reporting function with fake commands: a fake fetch, a
fake count, a fake checkout-state. Nothing here runs git, touches the
network, or needs an installed `sgate`.

What the tests hold the check to:

  - the report has the shape the reader expects: a header, the divergence, the
    checkout state, a footer;
  - the count is read as a number, and a count that cannot be taken is "?"
    rather than an exception;
  - a branch that is behind gets a warning, and a branch that is not behind
    does not;
  - the tails are tails: the last three lines of the fetch, the last twenty of
    the checkout state;
  - the checkout-state command is this checkout's `sgate`, and it runs with
    this checkout's `scripts/src` on the path.
"""

import importlib.util
import pathlib
import sys
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent

_spec = importlib.util.spec_from_file_location(
    'session_start_check', SCRIPTS / 'session-start-check.py'
)
session_start_check = importlib.util.module_from_spec(_spec)
sys.modules['session_start_check'] = session_start_check
_spec.loader.exec_module(session_start_check)


def fake(script: str) -> list[str]:
    """A command that runs a Python snippet and prints what it prints.

    @param script the source of the snippet.
    @return the command as an argument list.
    """
    return [sys.executable, '-c', script]


def silent() -> list[str]:
    """A command that says nothing and succeeds.

    @return the command as an argument list.
    """
    return fake('pass')


def failing() -> list[str]:
    """A command that fails the way git fails when a ref is not there.

    @return the command as an argument list.
    """
    return fake('raise SystemExit(128)')


def printing(lines: list[str]) -> list[str]:
    """A command that prints the given lines.

    @param lines the lines to print.
    @return the command as an argument list.
    """
    body = ';'.join(f'print({line!r})' for line in lines)
    return fake(body)


class ReportShape(unittest.TestCase):
    """The report the reader sees."""

    def test_the_report_starts_with_the_header_and_ends_with_the_footer(self):
        lines = session_start_check.report(
            fetch_command=silent(),
            divergence_command=printing(['0']),
            checkout_state_command=silent(),
        )

        self.assertEqual(lines[0], '=== session-start-check ===')
        self.assertEqual(lines[-1], '=== done ===')

    def test_the_report_names_the_three_sections(self):
        lines = session_start_check.report(
            fetch_command=silent(),
            divergence_command=printing(['0']),
            checkout_state_command=silent(),
        )

        self.assertIn('--- divergence ---', lines)
        self.assertIn('--- checkout state ---', lines)

    def test_the_divergence_is_reported_as_a_count(self):
        lines = session_start_check.report(
            fetch_command=silent(),
            divergence_command=printing(['7']),
            checkout_state_command=silent(),
        )

        self.assertIn('commits behind origin/main: 7', lines)


class Divergence(unittest.TestCase):
    """How far behind the branch is."""

    def test_a_branch_behind_main_gets_a_warning(self):
        lines = session_start_check.report(
            fetch_command=silent(),
            divergence_command=printing(['3']),
            checkout_state_command=silent(),
        )

        self.assertTrue(
            any('WARNING' in line and '3 commits behind' in line for line in lines),
            lines,
        )

    def test_a_branch_up_to_date_gets_no_warning(self):
        lines = session_start_check.report(
            fetch_command=silent(),
            divergence_command=printing(['0']),
            checkout_state_command=silent(),
        )

        self.assertFalse(any('WARNING' in line for line in lines), lines)

    def test_a_count_that_cannot_be_taken_is_a_question_mark(self):
        lines = session_start_check.report(
            fetch_command=silent(),
            divergence_command=failing(),
            checkout_state_command=silent(),
        )

        self.assertIn('commits behind origin/main: ?', lines)

    def test_an_unknown_divergence_does_not_warn_about_a_number_it_does_not_have(self):
        lines = session_start_check.report(
            fetch_command=silent(),
            divergence_command=failing(),
            checkout_state_command=silent(),
        )

        self.assertFalse(any('WARNING' in line for line in lines), lines)

    def test_a_checkout_without_an_origin_does_not_crash_the_check(self):
        """The whole report, with every command failing, is still a report."""

        lines = session_start_check.report(
            fetch_command=failing(),
            divergence_command=failing(),
            checkout_state_command=failing(),
        )

        self.assertEqual(lines[0], '=== session-start-check ===')
        self.assertEqual(lines[-1], '=== done ===')


class Tails(unittest.TestCase):
    """Only the tail of a long output is worth showing."""

    def test_the_fetch_shows_its_last_three_lines(self):
        lines = session_start_check.report(
            fetch_command=printing(['one', 'two', 'three', 'four', 'five']),
            divergence_command=printing(['0']),
            checkout_state_command=silent(),
        )

        self.assertIn('five', lines)
        self.assertNotIn('one', lines)
        self.assertIn('three', lines)

    def test_the_checkout_state_shows_its_last_twenty_lines(self):
        many = [f'line {index}' for index in range(30)]
        lines = session_start_check.report(
            fetch_command=silent(),
            divergence_command=printing(['0']),
            checkout_state_command=printing(many),
        )

        self.assertIn('line 29', lines)
        self.assertNotIn('line 9', lines)
        self.assertEqual(len([line for line in lines if line.startswith('line ')]), 20)


class CheckoutStateCommand(unittest.TestCase):
    """Which checkout-state command runs, and against which tree."""

    def test_the_command_is_the_sgate_module_of_this_checkout(self):
        command = session_start_check.CHECKOUT_STATE_COMMAND

        self.assertIn('sgate', command)
        self.assertIn('checkout-state', command)

    def test_the_sgate_of_this_checkout_is_on_the_path(self):
        env = session_start_check.checkout_state_env()

        self.assertEqual(
            env['PYTHONPATH'],
            str(session_start_check.ROOT / 'scripts' / 'src'),
        )

    def test_the_fetch_and_the_count_are_git_commands_about_this_checkout(self):
        self.assertEqual(session_start_check.FETCH_COMMAND, ('git', 'fetch', 'origin'))
        self.assertEqual(
            session_start_check.DIVERGENCE_COMMAND,
            ('git', 'rev-list', '--count', 'HEAD..origin/main'),
        )


if __name__ == '__main__':
    unittest.main()
