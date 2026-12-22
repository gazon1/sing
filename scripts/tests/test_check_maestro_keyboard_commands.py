"""Tests for check-maestro-keyboard-commands.py.

The gate exists because a `hideKeyboard` with nothing to hide is a BACK
keypress, and the editors are dialogs: BACK dismisses them, and the draft that
was in the editor is gone. Measured on a real phone (2026-10-28):
`tasks/17-create-daily-recurring` failed with `Element not found: Id matching
regex: task_editor_save`, and the hierarchy showed the agenda.

The properties the tests hold:

  - a `hideKeyboard` after a text input is fine — that is what it is for;
  - a second `hideKeyboard` is a finding — the keyboard is already hidden;
  - a `hideKeyboard` with no text input before it is a finding — there was
    never anything to hide;
  - the gate's own tree is clean, so a green gate means the tree is clean and
    not that the gate is looking in the wrong place.
"""

import importlib.util
import pathlib
import tempfile
import unittest

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "check-maestro-keyboard-commands.py"
spec = importlib.util.spec_from_file_location("check_maestro_keyboard_commands", MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

HEADER = "appId: com.singularity.todo\nname: probe\n---\n"


def flow(*commands: str) -> str:
    """A flow file with the given command lines."""
    return HEADER + "".join(f"- {command}\n" for command in commands)


def typing_commands(helpers: pathlib.Path):
    """The keyboard-raising commands the helper files hold.

    The guard reads the files under the helper directory and stops there: it
    does not follow a `runFlow` from one helper to another, and it does not
    read a helper that lives outside the directory. The boundary is the point
    of this function, not an accident of it.
    """
    return [
        (path, name)
        for path in sorted(helpers.rglob("*.yaml"))
        for name, _ in mod._commands(path)
        if name in mod.TEXT_INPUT_COMMANDS
    ]


class HideKeyboardRuleTest(unittest.TestCase):
    def _findings(self, body: str):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            path = root / "probe.yaml"
            path.write_text(body, encoding="utf-8")
            return mod.check_flow(path, root)

    def test_a_hide_keyboard_after_a_text_input_is_fine(self):
        findings = self._findings(flow('inputText: "hello"', "hideKeyboard"))
        self.assertEqual([], findings, "the keyboard is up after typing, so hiding it is the point")

    def test_a_second_hide_keyboard_is_a_finding(self):
        findings = self._findings(flow('inputText: "hello"', "hideKeyboard", "hideKeyboard"))
        self.assertEqual(1, len(findings), "the second hideKeyboard has nothing left to hide")

    def test_a_new_input_raises_the_keyboard_again(self):
        """The rule is one dismissal per input, not one dismissal per flow."""
        findings = self._findings(
            flow('inputText: "hello"', "hideKeyboard", 'inputText: "again"', "hideKeyboard"),
        )
        self.assertEqual(
            [],
            findings,
            "the second input raises the keyboard again, so the second dismissal has something to hide",
        )

    def test_a_new_erase_raises_the_keyboard_again(self):
        findings = self._findings(
            flow('inputText: "hello"', "hideKeyboard", "eraseText", "hideKeyboard"),
        )
        self.assertEqual(
            [],
            findings,
            "erasing raises the keyboard again, so the dismissal has something to hide",
        )

    def test_a_finding_names_the_dismissal_that_has_nothing_to_hide(self):
        findings = self._findings(flow('inputText: "hello"', "hideKeyboard", "hideKeyboard"))
        self.assertEqual(
            6, findings[0].line, "the finding points at the second dismissal, not at the first"
        )

    def test_a_hide_keyboard_without_a_text_input_is_a_finding(self):
        findings = self._findings(flow("tapOn:\n    id: tasks_fab", "hideKeyboard"))
        self.assertEqual(1, len(findings), "no text was typed into, so no keyboard was raised")

    def test_erase_text_also_raises_the_keyboard(self):
        findings = self._findings(flow("eraseText", "hideKeyboard"))
        self.assertEqual([], findings, "erasing is typing: the field was focused")

    def test_a_flow_without_a_hide_keyboard_has_no_findings(self):
        findings = self._findings(flow('inputText: "hello"', "tapOn:\n    id: task_editor_save"))
        self.assertEqual([], findings)

    def test_a_helper_flow_is_read_on_its_own(self):
        findings = self._findings(flow("runFlow: ../../helpers/launch-clean.yaml"))
        self.assertEqual([], findings, "a helper that types nothing raises no keyboard")

    def test_a_helper_flow_that_raises_the_keyboard_is_not_resolved(self):
        """The gate does not pretend to know what a helper flow typed."""
        findings = self._findings(flow("runFlow: ../../helpers/type.yaml", "hideKeyboard"))
        self.assertEqual(
            1, len(findings), "the helper is not resolved, so there is nothing to hide"
        )

    def test_prose_that_mentions_hide_keyboard_is_not_a_command(self):
        findings = self._findings(
            HEADER + '# hideKeyboard here is prose, not a step\n- inputText: "hello"\n',
        )
        self.assertEqual([], findings, "a comment is not a command")

    def test_a_word_that_mentions_hide_keyboard_is_not_a_dismissal(self):
        findings = self._findings(flow('tapOn:\n    text: "hideKeyboard"'))
        self.assertEqual([], findings, "the text of a tap is not a command")


class CommandParsingTest(unittest.TestCase):
    def test_a_bare_command_is_read_as_its_own_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "probe.yaml"
            path.write_text(flow("hideKeyboard"), encoding="utf-8")
            self.assertEqual(["hideKeyboard"], [name for name, _ in mod._commands(path)])

    def test_a_mapping_command_is_read_as_its_key(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "probe.yaml"
            path.write_text(flow("tapOn:\n    id: tasks_fab"), encoding="utf-8")
            self.assertEqual(["tapOn"], [name for name, _ in mod._commands(path)])

    def test_a_command_carries_its_own_line(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "probe.yaml"
            path.write_text(flow("tapOn:\n    id: tasks_fab", "hideKeyboard"), encoding="utf-8")
            self.assertEqual(
                [("tapOn", 4), ("hideKeyboard", 6)],
                mod._commands(path),
                "a command knows its own line, so a finding can point at it",
            )


class TheHelperAssumptionTest(unittest.TestCase):
    """The gate does not resolve a helper flow, so no helper may type.

    The gate keeps the keyboard's state across the commands of one flow. A
    helper flow (`runFlow`) is not resolved: a helper that typed into a field
    would raise a keyboard the calling flow cannot see, and the gate would
    report the `hideKeyboard` that follows it as a dismissal with nothing to
    hide. The gate says so instead of pretending to know — and this test is
    what keeps that statement true while the helpers change.
    """

    def test_no_helper_flow_types_into_a_field(self):
        helpers = mod.ROOT / "Maestro" / "helpers"
        offenders = [
            f"{path.relative_to(mod.ROOT)}: {name}" for path, name in typing_commands(helpers)
        ]
        self.assertEqual(
            [],
            offenders,
            "a helper that types raises a keyboard the gate cannot see — the gate\n"
            "would call the hideKeyboard that follows it a dismissal with nothing\n"
            "to hide. Either the gate resolves helper flows, or no helper types.",
        )

    def test_the_guard_reads_the_helper_files_and_stops_there(self):
        """The boundary of the guard, pinned by a test.

        The guard asks every YAML file under the helper directory for a
        keyboard-raising command. It does not follow a `runFlow` out of that
        directory, and it does not follow a chain of helpers: resolving the
        helper graph would need a Maestro interpreter, which this change does
        not build. The limit is safe in the direction that matters — a helper
        the gate cannot read is read as "no keyboard was raised", so the
        dismissal after it is reported and never silently accepted.
        """
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            helpers = root / "helpers"
            helpers.mkdir()
            outside = root / "outside.yaml"
            outside.write_text(flow('inputText: "hello"'), encoding="utf-8")
            (helpers / "caller.yaml").write_text(flow("runFlow: ../outside.yaml"), encoding="utf-8")
            self.assertEqual(
                [],
                typing_commands(helpers),
                "the guard reads the helper files, not the helper graph",
            )
            caller = root / "flow.yaml"
            caller.write_text(flow("runFlow: outside.yaml", "hideKeyboard"), encoding="utf-8")
            findings = mod.check_flow(caller, root)
            self.assertEqual(
                1,
                len(findings),
                "a helper the gate cannot read is read as no keyboard: the dismissal after it is reported",
            )


class RealTreeTest(unittest.TestCase):
    def test_the_repository_flows_are_clean(self):
        """The gate must pass on the tree it guards.

        A gate that fails on the tree it was written for is either broken or
        the tree is wrong — and the first thing to know is which.
        """
        findings = mod.check_flows(mod.DEFAULT_FLOWS_DIR)
        self.assertEqual(
            [],
            [f._asdict() for f in findings],
            "every `hideKeyboard` in the tree must have something to hide",
        )


if __name__ == "__main__":
    unittest.main()
