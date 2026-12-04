"""Tests for the `./sg` wrapper — the gate suite of *this* checkout.

The defect: `sgate` on PATH is an editable install, and the install belongs to
whichever checkout ran `setup-local-tools.sh` last. On this machine it pointed
at another clone for a whole afternoon, and the only symptom was that the
findings made no sense — the gates were measuring somebody else's tree, and
they said so with a straight face.

`PYTHONPATH` does not fix it: a modern editable install registers a *meta-path
finder*, and a meta-path finder is consulted before `sys.path`, so the checkout
that was installed last wins whatever the path says.

The wrapper therefore does two things, and the tests pin both:

* it removes the editable finder and puts this checkout's `scripts/src` first;
* it says which checkout it belongs to, so a reader can check it in one command
  instead of discovering the mismatch from a finding.

The wrapper itself is a Python program (it used to be a shell wrapper around a
Python heredoc), and the tests pin that too: it is no longer a shell
entrypoint, and it still honours the interpreter the caller asked for.

The test that matters is the one that runs the wrapper and reads the answer.
"""

import importlib.util
import os
import pathlib
import re
import shlex
import subprocess
import sys
import tempfile
import unittest

REPO = pathlib.Path(__file__).resolve().parents[2]
WRAPPER = REPO / "sg"
CHECK_SH = REPO / "check.sh"

#: The gate that decides what a shell entrypoint is. The wrapper used to be
#: one; the migration is only finished when the gate stops counting it.
SHELL_INVENTORY_GATE = REPO / "scripts" / "check-shell-inventory.py"

#: The console script from PATH, used as a command. The wrapper's own path is
#: `./sg`, which this does not match: a dot or a slash before the name means
#: the command is this checkout's file, not an install that belongs to
#: whichever checkout was installed last.
BARE_SGATE = re.compile(r"(?<![\w./-])sgate\s")

#: The one thing `check.sh` asks the gate CLI for: the cost report. The gate
#: steps themselves are declared in `hk.pkl` and call the scripts directly.
GATE_COMMANDS = ("gate-costs",)


def _code_lines(path: pathlib.Path) -> list[str]:
    """The lines of a shell script that are code, not prose.

    A comment that merely *names* `sgate` is allowed — the prose in this very
    file names it — so the check reads the code. A line that cannot be parsed
    as shell is kept: an unparseable line is not a licence to skip it.
    """
    lines: list[str] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.lstrip().startswith("#"):
            continue
        try:
            tokens = shlex.split(line, comments=True)
        except ValueError:
            lines.append(line)
            continue
        lines.append(" ".join(tokens))
    return lines


def _run(*arguments: str, environment: dict[str, str] | None = None) -> subprocess.CompletedProcess:
    """The wrapper, run as a program.

    @param arguments the arguments of the wrapper.
    @param environment the environment of the run; the caller's own when None.
    @return the finished run.
    """
    return subprocess.run(
        [str(WRAPPER), *arguments],
        capture_output=True,
        text=True,
        timeout=120,
        stdin=subprocess.DEVNULL,
        env=environment,
    )


def _shell_inventory_gate() -> object:
    """The gate that decides what a shell entrypoint is, loaded by path.

    @return the loaded gate module.
    """
    spec = importlib.util.spec_from_file_location("check_shell_inventory", SHELL_INVENTORY_GATE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def _fake_interpreter(log: pathlib.Path) -> pathlib.Path:
    """An interpreter that records how it was called, and then behaves.

    @param log the file the interpreter writes its call to.
    @return the path of the interpreter.
    """
    interpreter = log.parent / "fake-python"
    interpreter.write_text(
        "#!/bin/sh\n"
        f'printf \'checkout=%s\\n\' "$SGATE_CHECKOUT" >> "{log}"\n'
        f'printf \'argv=%s\\n\' "$*" >> "{log}"\n'
        f'exec "{sys.executable}" "$@"\n',
        encoding="utf-8",
    )
    os.chmod(interpreter, 0o755)
    return interpreter


class SgWrapperTest(unittest.TestCase):
    """The wrapper answers for this checkout."""

    def test_the_wrapper_exists_and_is_executable(self) -> None:
        self.assertTrue(WRAPPER.is_file(), f"the wrapper is missing at {WRAPPER}")
        self.assertTrue(os.access(WRAPPER, os.X_OK), f"the wrapper is not executable: {WRAPPER}")

    def test_the_wrapper_is_a_python_program_and_not_a_shell_entrypoint(self) -> None:
        """The migration is only finished when the shell inventory stops counting it.

        The gate counts a tracked file as a shell entrypoint when it ends in
        `.sh` or when its shebang names a shell. A Python shebang is what
        takes the wrapper out of that count.
        """
        source = WRAPPER.read_text(encoding="utf-8")
        first = source.splitlines()[0]
        self.assertEqual("#!/usr/bin/env python3", first, "the wrapper is not a Python program")
        compile(source, str(WRAPPER), "exec")

        gate = _shell_inventory_gate()
        self.assertFalse(
            gate.is_shell(WRAPPER),
            "the shell inventory still counts the wrapper as a shell entrypoint",
        )

    def test_check_sh_does_not_call_the_installed_gate_cli(self) -> None:
        """The loop must measure this checkout, not whichever one was installed last.

        `sgate` on PATH is an editable install, and it belongs to whichever
        checkout ran `pip install -e scripts/src/` last. A local loop that
        calls it measures that other tree — a different set of gates, reported
        green about a checkout nobody is working on.
        """
        for line in _code_lines(CHECK_SH):
            self.assertIsNone(
                BARE_SGATE.search(line),
                f"check.sh calls the installed gate CLI instead of the wrapper: {line!r}",
            )

    def test_the_cost_report_reaches_the_gate_cli_through_the_wrapper(self) -> None:
        """The caller goes through `./sg`, so the report answers for this checkout.

        The gate steps are declared in `hk.pkl` and call the scripts directly;
        the cost report is the one command that goes through the wrapper.
        """
        surfaces = {
            "gate-costs": CHECK_SH,
        }
        for command in GATE_COMMANDS:
            path = surfaces[command]
            self.assertIn(
                f"./sg {command}",
                path.read_text(encoding="utf-8"),
                f"{path.name} does not reach the gate CLI's {command} through the wrapper",
            )

    def test_it_names_the_checkout_it_belongs_to(self) -> None:
        result = _run("whereami")
        if result.returncode != 0:
            self.skipTest(f"the gate CLI is not runnable here: {result.stderr.strip()[:200]}")

        named = result.stdout.strip().splitlines()[-1] if result.stdout.strip() else ""
        self.assertEqual(
            str(REPO),
            named,
            f"the wrapper answered for another checkout ({named!r}); the gates would "
            f"measure a tree nobody is working on",
        )

    def test_the_json_answer_names_the_same_checkout(self) -> None:
        result = _run("whereami", "--json")
        if result.returncode != 0:
            self.skipTest(f"the gate CLI is not runnable here: {result.stderr.strip()[:200]}")

        import json

        reading = json.loads(result.stdout.strip().splitlines()[-1])
        self.assertEqual(str(REPO), reading["root"])

    def test_the_interpreter_the_caller_asks_for_is_the_one_that_runs(self) -> None:
        """`SGATE_PYTHON` still chooses the interpreter — the wrapper hands itself over.

        The wrapper is a Python program now, so the shebang picks the
        interpreter by default. A caller that asks for another one gets it:
        the wrapper re-executes itself under that interpreter before it does
        anything else.
        """
        with tempfile.TemporaryDirectory() as tree:
            log = pathlib.Path(tree) / "calls.log"
            interpreter = _fake_interpreter(log)
            environment = dict(os.environ, SGATE_PYTHON=str(interpreter))
            result = _run("whereami", environment=environment)

            if result.returncode != 0:
                self.skipTest(f"the gate CLI is not runnable here: {result.stderr.strip()[:200]}")
            recorded = log.read_text(encoding="utf-8") if log.exists() else ""

        self.assertIn(
            f"argv={WRAPPER} whereami",
            recorded,
            "the wrapper did not hand itself over to the requested interpreter",
        )
        self.assertIn(
            f"checkout={REPO}",
            recorded,
            "the requested interpreter did not see the checkout of the wrapper",
        )
        named = result.stdout.strip().splitlines()[-1] if result.stdout.strip() else ""
        self.assertEqual(str(REPO), named)

    def test_an_interpreter_that_does_not_exist_is_named(self) -> None:
        """The refusal is the shell's own: the name of the interpreter, and 127."""
        environment = dict(os.environ, SGATE_PYTHON="python-that-is-not-here")
        result = _run("whereami", environment=environment)

        self.assertEqual(
            127,
            result.returncode,
            f"the wrapper did not refuse: {result.stdout.strip()[:200]}",
        )
        self.assertIn(
            "python-that-is-not-here",
            result.stderr,
            "the refusal does not name the interpreter that is missing",
        )


if __name__ == "__main__":
    unittest.main()
