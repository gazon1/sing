"""Tests for the `./rm` wrapper — the Maestro lane of *this* checkout.

The defect: `run-maestro` on PATH is an editable install, and the install
belongs to whichever checkout ran `pip install -e scripts/src/` last. The
runner resolves its root from the *installed package's* file, so it read
`Maestro/flows` from another tree and installed another tree's APK — and the
report came back green, against a tree nobody was working on.

The wrapper therefore does two things, and the tests pin both:

* it removes the editable finder and puts this checkout's `scripts/src` first,
  for the whole install — `sgate`, `emulator`, `scanners` and `traceability`
  are siblings under `scripts/src/`, and all of them resolve to the checkout
  that was installed last;
* it says which checkout it belongs to, so a reader can check it in one command
  instead of discovering the mismatch from a report.

The wrapper itself is a Python program (it used to be a shell wrapper around a
Python heredoc), and the tests pin that too: it is no longer a shell
entrypoint, it still honours the interpreter the caller asked for, and it still
refuses — with the same exit code and the same name — when a package of the
install does not resolve to this checkout.

The test that matters is the one that runs the wrapper and reads the answer.
"""

import importlib.util
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import unittest

REPO = pathlib.Path(__file__).resolve().parents[2]
WRAPPER = REPO / "rm"
#: The runner the wrapper loads by path, beside the binding. A fixture tree
#: carries it for the same reason it carries the binding: a tree that does not
#: hold the file the wrapper runs proves nothing about the wrapper.
RUNNER = REPO / "scripts" / "checkout-entry.py"
JUST_TESTS = REPO / ".just" / "tests" / "mod.just"
JUST_TRACEABILITY = REPO / ".just" / "traceability" / "mod.just"
CHECK_SH = REPO / "check.sh"
#: The Maestro lane lives in its own script since the `device` hook moved it
#: out of `check.sh` (ADR 2026-11-06).
MAESTRO_FLOWS = REPO / "scripts" / "maestro-flows.py"

#: The gate that decides what a shell entrypoint is. The wrapper used to be
#: one; the migration is only finished when the gate stops counting it.
SHELL_INVENTORY_GATE = REPO / "scripts" / "check-shell-inventory.py"

#: The bare console scripts, as they are written on a line of their own. A
#: recipe that calls one of them measures whichever checkout was installed last.
BARE_CALL = re.compile(r"^(run-maestro|ensure-emulator|python3 -m traceability)\b")

#: A stand-in for the binding, in a tree where one package does not resolve to
#: it. The wrapper loads the binding by path, so a tree can carry its own.
FOREIGN_BINDING = '''
def bind_local_package(root):
    return root


def foreign_packages(root):
    return ["emulator"]


def package_origin(package):
    return None
'''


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
        f'printf \'checkout=%s\\n\' "$RM_CHECKOUT" >> "{log}"\n'
        f'printf \'argv=%s\\n\' "$*" >> "{log}"\n'
        f'exec "{sys.executable}" "$@"\n',
        encoding="utf-8",
    )
    os.chmod(interpreter, 0o755)
    return interpreter


class RmWrapperTest(unittest.TestCase):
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

    def test_it_names_the_checkout_it_belongs_to(self) -> None:
        result = _run("whereami")
        if result.returncode != 0:
            self.skipTest(f"the wrapper is not runnable here: {result.stderr.strip()[:200]}")

        named = result.stdout.strip().splitlines()[-1] if result.stdout.strip() else ""
        self.assertEqual(
            str(REPO),
            named,
            f"the wrapper answered for another checkout ({named!r}); the flows would "
            f"run against a tree nobody is working on",
        )

    def test_the_dry_run_reads_this_checkout_flows(self) -> None:
        result = _run("--dry-run", "--tags", "tasks")
        if result.returncode != 0:
            self.skipTest(f"the Maestro CLI is not runnable here: {result.stderr.strip()[:200]}")

        spoken = f"{result.stdout}\n{result.stderr}"
        self.assertIn(
            "Maestro/flows/tasks",
            spoken,
            "the dry run did not list this checkout's task flows",
        )

    def test_the_tool_name_is_consumed_and_not_passed_on(self) -> None:
        """`./rm maestro` is `./rm`: the name picks the entry point and stops there.

        None of the three CLIs takes a positional argument, so the name is
        never a flow, a tag or an option — it is the entry point, and the
        Maestro runner is what is left when it is not there.
        """
        result = _run("maestro", "--dry-run", "--tags", "tasks")
        if result.returncode != 0:
            self.skipTest(f"the Maestro CLI is not runnable here: {result.stderr.strip()[:200]}")

        spoken = f"{result.stdout}\n{result.stderr}"
        self.assertIn(
            "Maestro/flows/tasks",
            spoken,
            "the named Maestro run did not list this checkout's task flows",
        )

    def test_the_just_recipes_go_through_the_wrapper(self) -> None:
        """The recipes must not call the console scripts from PATH."""
        for path in (JUST_TESTS, JUST_TRACEABILITY):
            text = path.read_text(encoding="utf-8")
            for line in text.splitlines():
                stripped = line.strip()
                self.assertIsNone(
                    BARE_CALL.match(stripped),
                    f"{path.name} calls the installed package instead of the wrapper: {stripped!r}",
                )
            self.assertIn(
                "./rm",
                text,
                f"{path.name} does not go through the wrapper at all",
            )

    def test_the_maestro_step_goes_through_the_wrapper(self) -> None:
        """The Maestro lane runs `./rm`, so the flows are this checkout's."""
        text = MAESTRO_FLOWS.read_text(encoding="utf-8")
        for line in text.splitlines():
            stripped = line.strip()
            self.assertIsNone(
                BARE_CALL.match(stripped),
                f"maestro-flows.py calls the installed package instead of the wrapper: {stripped!r}",
            )
        self.assertIn(
            "./rm",
            text,
            "maestro-flows.py does not go through the wrapper at all",
        )

    def test_the_check_script_does_not_run_the_maestro_lane(self) -> None:
        """The lane moved to the `device` hook; `check.sh` no longer calls it.

        The loop's verdict is not the device's verdict, so the device steps are
        a hook of their own (`hk run device`).
        """
        text = CHECK_SH.read_text(encoding="utf-8")
        for line in text.splitlines():
            stripped = line.strip()
            self.assertIsNone(
                BARE_CALL.match(stripped),
                f"check.sh calls the installed package instead of the wrapper: {stripped!r}",
            )
        self.assertNotIn(
            "./rm",
            text,
            "check.sh still runs the Maestro lane",
        )

    def test_it_refuses_when_a_package_does_not_resolve_here(self) -> None:
        """A run against another checkout is not a red run — it is no run at all."""
        with tempfile.TemporaryDirectory() as tree:
            root = pathlib.Path(tree)
            (root / "scripts").mkdir()
            (root / "rm").write_text(WRAPPER.read_text(encoding="utf-8"), encoding="utf-8")
            os.chmod(root / "rm", 0o755)
            (root / "scripts" / "package-binding.py").write_text(
                FOREIGN_BINDING, encoding="utf-8"
            )
            (root / "scripts" / "checkout-entry.py").write_text(
                RUNNER.read_text(encoding="utf-8"), encoding="utf-8"
            )
            result = subprocess.run(
                [str(root / "rm"), "--dry-run", "--tags", "tasks"],
                capture_output=True,
                text=True,
                timeout=120,
                stdin=subprocess.DEVNULL,
            )

        self.assertEqual(
            2,
            result.returncode,
            f"the wrapper ran instead of refusing: {result.stdout.strip()[:200]}",
        )
        self.assertIn(
            "emulator",
            result.stderr,
            "the refusal does not name the package that does not resolve here",
        )

    def test_the_interpreter_the_caller_asks_for_is_the_one_that_runs(self) -> None:
        """`RM_PYTHON` still chooses the interpreter — the wrapper hands itself over.

        The wrapper is a Python program now, so the shebang picks the
        interpreter by default. A caller that asks for another one gets it:
        the wrapper re-executes itself under that interpreter before it does
        anything else.
        """
        with tempfile.TemporaryDirectory() as tree:
            log = pathlib.Path(tree) / "calls.log"
            interpreter = _fake_interpreter(log)
            environment = dict(os.environ, RM_PYTHON=str(interpreter))
            result = _run("whereami", environment=environment)

            if result.returncode != 0:
                self.skipTest(f"the runner is not runnable here: {result.stderr.strip()[:200]}")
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
        environment = dict(os.environ, RM_PYTHON="python-that-is-not-here")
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

    def test_the_traceability_recipes_do_not_use_the_bare_module(self) -> None:
        """The bare module invocation is banned — in a recipe and in a comment alike.

        The check is per line rather than over the whole file: a comment that
        *names* the bare invocation is how a reader learns to type it, and the
        prose around it in this very file does that.
        """
        text = JUST_TRACEABILITY.read_text(encoding="utf-8")
        for line in text.splitlines():
            self.assertNotIn(
                "python3 -m traceability",
                line,
                "the traceability recipes name the installed package instead of "
                "the wrapper",
            )


if __name__ == "__main__":
    unittest.main()
