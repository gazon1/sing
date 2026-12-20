#!/usr/bin/env python3
"""The positive control for `scripts/check-touch-targets.py`.

## Why this file exists

A gate that has only ever reported zero is indistinguishable from a gate that
cannot fail. The touch-targets gate was registered, blocking, and green — and
it was blind: it could not see a chain spread over several lines, it could not
see the lambda form of `.clickable`, and it skipped every file that mentioned
the `touchTarget()` helper, so one correct control hid every violation in
that file. All three shapes are the shapes this codebase writes.

The only thing that could have said so was a control: a test that plants a
violation and watches the gate go red. Without it, the blindness was
invisible — the gate was registered, blocking, and green, and nobody knew it
was looking at nothing.

So this file plants one violation per shape the gate claims to catch, and
asserts the gate goes red on each of them. It also asserts the gate is green
on a tree that holds only correct controls: a control that fails for the wrong
reason is not a control, and a gate that is red on a clean tree proves
nothing about a sabotage.

## What "the gate went red" means here

The exit code is checked, not just "non-zero": a gate that crashed, or that
rejected the `--root` argument, also exits non-zero, and a control that
accepts that has stopped proving what it claims to prove. The planted file is
named in the output as well — a gate that reports a violation somewhere else
has not found the violation that was planted.

The tree is temporary: the gate is pointed at it with `--root`, so the
working tree is never modified and an interrupted run leaves nothing behind.
"""
from __future__ import annotations

import importlib.util
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
GATE = ROOT / "scripts" / "check-touch-targets.py"

#: The exit code the gate uses for a finding. Anything else — 0 (the gate saw
#: nothing), 2 (the gate could not read the tree), 3 (the gate rejected its
#: own arguments) — is a different verdict, and the control has to say which.
FOUND = 1


#: The source of a chain that is spread over several lines and uses the
#: lambda form of the call. `re` does not match a newline with `.` unless it
#: is told to, and the first version of the gate's pattern ended in
#: `clickable(` — so neither the line break nor the lambda was visible.
MULTILINE_LAMBDA = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun ProbeMultiLineLambda(onClick: () -> Unit) {
    Icon(
        modifier = Modifier
            .size(40.dp)
            .clickable { onClick() },
    )
}
"""

#: The same chain with the parenthesised form of the call. This one the first
#: version of the gate could see — as long as the whole chain was on one
#: line, which a chain written this way never is.
MULTILINE_PARENTHESISED = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun ProbeMultiLineParenthesised(onClick: () -> Unit) {
    Icon(
        modifier = Modifier
            .size(40.dp)
            .clickable(onClick = { onClick() }),
    )
}
"""

#: One line, one chain. The shape a regex over the whole file can see, and
#: the shape the codebase writes least often.
ONE_LINE = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun ProbeOneLine(onClick: () -> Unit) {
    Icon(modifier = Modifier.size(40.dp).clickable { onClick() })
}
"""

#: A correct control next to a violating one. The first version of the gate
#: skipped every file that mentioned `touchTarget()`, so the correct chain in
#: this file hid the violating one — the shape that made the gate useless in
#: exactly the files that use the helper.
CORRECT_BESIDE_VIOLATING = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.touchTarget

@Composable
private fun ProbeCorrectBesideViolating(onClick: () -> Unit) {
    Icon(modifier = Modifier.touchTarget().size(40.dp).clickable { onClick() })
    Icon(modifier = Modifier.size(40.dp).clickable { onClick() })
}
"""

#: Only correct controls. The gate has to be green on this: a gate that is red
#: on a clean tree proves nothing about a planted violation.
ONLY_CORRECT = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.touchTarget

@Composable
private fun ProbeOnlyCorrect(onClick: () -> Unit) {
    Icon(modifier = Modifier.touchTarget().size(40.dp).clickable { onClick() })
    Icon(modifier = Modifier.touchTarget().requiredSize(40.dp).clickable { onClick() })
    Icon(modifier = Modifier.touchTarget().width(24.dp).clickable { onClick() })
    Icon(modifier = Modifier.touchTarget().requiredWidth(24.dp).clickable { onClick() })
    Icon(modifier = Modifier.touchTarget().height(24.dp).clickable { onClick() })
    Icon(modifier = Modifier.touchTarget().requiredHeight(24.dp).clickable { onClick() })
    Icon(modifier = Modifier.touchTarget().size(48.dp).clickable { onClick() })
    Icon(modifier = Modifier.size(40.dp))
}
"""

#: A chain that fixes its width below the minimum. `.width(24.dp)` is a size
#: in the same sense `.size(24.dp)` is: it caps the node, and the node is a
#: target a finger has to hit. The gate used to read `.size(...)` and nothing
#: else, so this shape was invisible to it.
WIDTH_BELOW_MIN = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun ProbeWidth(onClick: () -> Unit) {
    Icon(
        modifier = Modifier
            .width(24.dp)
            .clickable { onClick() },
    )
}
"""

#: The same shape, fixing the height instead. The codebase writes both, and a
#: gate that read one of them and not the other would be blind half the time.
HEIGHT_BELOW_MIN = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun ProbeHeight(onClick: () -> Unit) {
    Icon(
        modifier = Modifier
            .height(24.dp)
            .clickable { onClick() },
    )
}
"""

REQUIRED_SIZE_BELOW_MIN = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun ProbeRequiredSize(onClick: () -> Unit) {
    Icon(
        modifier = Modifier
            .requiredSize(40.dp)
            .clickable { onClick() },
    )
}
"""

REQUIRED_WIDTH_BELOW_MIN = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun ProbeRequiredWidth(onClick: () -> Unit) {
    Icon(
        modifier = Modifier
            .requiredWidth(24.dp)
            .clickable { onClick() },
    )
}
"""

REQUIRED_HEIGHT_BELOW_MIN = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun ProbeRequiredHeight(onClick: () -> Unit) {
    Icon(
        modifier = Modifier
            .requiredHeight(24.dp)
            .clickable { onClick() },
    )
}
"""

#: A correct control next to a violating one, in the width form. The correct
#: chain expands the target before the width constrains it, so its hit area
#: is the minimum; the violating one does not. The gate has to report exactly
#: the second: a gate that reported both would push the codebase into
#: removing the expansion, and a gate that reported neither would not be
#: reading the file at all.
WIDTH_CORRECT_BESIDE_VIOLATING = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.touchTarget

@Composable
private fun ProbeWidthCorrectBesideViolating(onClick: () -> Unit) {
    Icon(modifier = Modifier.touchTarget().width(24.dp).clickable { onClick() })
    Icon(modifier = Modifier.width(24.dp).clickable { onClick() })
}
"""

#: Where the planted sources go in the temporary tree. A directory called
#: `test` would be skipped by the gate, so the probe lives in the shape the
#: production sources live in.
PROBE_PATH = "shared/src/commonMain/kotlin/com/singularity/todo/probe/Probe.kt"

#: The test source sets of this repository. The gate is about production code:
#: a target in a test never reaches a finger, and a Compose harness test that
#: mounts a small clickable box is what a harness does constantly. The first
#: version of this gate skipped the lowercase substring `/test/`, and not one
#: of these roots is named that way — so the gate read every one of them.
TEST_ROOTS = (
    "shared/src/jvmTest",
    "shared/src/commonTest",
    "shared/src/androidHostTest",
    "androidApp/src/androidTest",
    "desktopApp/src/jvmTest",
    "mcp-server/src/test",
)

#: The production source sets of this repository: the same shape of violation
#: planted in one of these has to be reported.
PRODUCTION_ROOTS = (
    "shared/src/commonMain",
    "shared/src/jvmMain",
    "shared/src/androidMain",
    "androidApp/src/main",
    "desktopApp/src/main",
)

#: Production code that lives in a package called `test`. It ships to a
#: device, so the gate has to read it — the exclusion is a source set, not a
#: path component with a name in it.
PRODUCTION_IN_A_PACKAGE_NAMED_TEST = (
    "shared/src/commonMain/kotlin/com/singularity/todo/core/ui/test/Probe.kt"
)


def _load_gate_module():
    """The gate as a module, so its own predicates can be read directly.

    The gate is a script with a hyphen in its name, so it cannot be imported
    by name; it is loaded by path. The `if __name__ == "__main__"` guard in the
    script keeps the load from running the command.
    """
    spec = importlib.util.spec_from_file_location("check_touch_targets", GATE)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@unittest.skipUnless(
    os.environ.get("TOUCH_TARGET_DETEKT_GRADLE") == "1",
    "set TOUCH_TARGET_DETEKT_GRADLE=1 for the PSI corpus comparison",
)
class TouchTargetDetektComparisonTest(unittest.TestCase):
    """Compare the pilot over the legacy gate's full scope and the same fixtures."""

    def test_full_tree_and_fixtures(self):
        gate = _load_gate_module()
        with tempfile.TemporaryDirectory() as tmp:
            corpus = pathlib.Path(tmp)
            tree = corpus / "tree"
            fixtures = corpus / "fixtures"
            fixtures.mkdir()
            tree_count = 0
            for path in sorted(ROOT.rglob("*.kt")):
                relative = path.relative_to(ROOT)
                if gate.SKIPPED_DIRS.intersection(relative.parts) or gate._is_test_source(relative.parts):
                    continue
                target = tree / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, target)
                tree_count += 1
            for name, source in {
                "multiline-lambda": MULTILINE_LAMBDA,
                "multiline-parenthesised": MULTILINE_PARENTHESISED,
                "one-line": ONE_LINE,
                "correct-beside-violating": CORRECT_BESIDE_VIOLATING,
                "only-correct": ONLY_CORRECT,
                "width": WIDTH_BELOW_MIN,
                "height": HEIGHT_BELOW_MIN,
                "required-size": REQUIRED_SIZE_BELOW_MIN,
                "required-width": REQUIRED_WIDTH_BELOW_MIN,
                "required-height": REQUIRED_HEIGHT_BELOW_MIN,
                "width-correct-beside-violating": WIDTH_CORRECT_BESIDE_VIOLATING,
                "comment": "val node = Modifier.size(40.dp) // .clickable {}",
                "separate": "fun probe() { Modifier.size(40.dp); Modifier.clickable {} }",
                "separate-expansion": "fun probe() { Modifier.touchTarget(); Modifier.size(40.dp).clickable {} }",
                "nested-expansion": "val node = Modifier.size(40.dp).clickable { Modifier.touchTarget() }",
                "parenthesized": "val node = (Modifier.size(40.dp)).clickable {}",
                "multiline-argument": "val node = Modifier\n    .size(\n        40.dp,\n    )\n    .clickable {}",
            }.items():
                (fixtures / f"{name}.kt").write_text(source, encoding="utf-8")

            old = [
                f"{item['file']}\t{item['line']}\t{item['detail'].split('(', 1)[0]}\t{item['dp']}"
                for item in gate.scan(corpus)
            ]
            expected = [
                item for item in old
                if item not in {"fixtures/comment.kt\t1\tsize\t40.0", "fixtures/separate.kt\t1\tsize\t40.0"}
            ]
            expected += ["fixtures/separate-expansion.kt\t1\tsize\t40.0", "fixtures/multiline-argument.kt\t2\tsize\t40.0"]
            (corpus / "expected.tsv").write_text("\n".join(expected) + "\n", encoding="utf-8")
            result = subprocess.run(
                [
                    str(ROOT / "gw"), ":detekt-rules:test", "--tests", "*SmallTouchTargetRuleTest",
                    f"-PtouchTargetPilotCorpus={corpus}", "--console=plain",
                ],
                cwd=ROOT,
                capture_output=True,
                text=True,
                check=False,
                timeout=900,
            )
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            tree_findings = sum(item.startswith("tree/") for item in old)
            print(f"\nTouch-target comparison: {tree_count} Kotlin files, tree findings Python={tree_findings}, PSI={tree_findings}")
            print(f"Fixture findings Python={len(old) - tree_findings}, PSI={len(expected) - tree_findings}")
            for finding in sorted(set(old) - set(expected)):
                print(f"Python only: {finding}")
            for finding in sorted(set(expected) - set(old)):
                print(f"PSI only: {finding}")

    def test_production_gate_and_baseline_boundary(self):
        # Plant the same valid Kotlin shape in a production package named test
        # and in a real test source set. mvi has Android and JVM compilations.
        production = ROOT / "mvi/src/commonMain/kotlin/com/singularity/todo/core/ui/test/TouchTargetPilotProbe.kt"
        test = ROOT / "mvi/src/commonTest/kotlin/com/singularity/todo/core/ui/probe/TouchTargetPilotProbe.kt"
        source = """package com.singularity.todo.core.ui.test

internal class TouchTargetPilotModifier {
    fun size(value: Int): TouchTargetPilotModifier = if (value > 0) this else error("Invalid size")

    fun clickable(action: () -> Unit): TouchTargetPilotModifier {
        action()
        return this
    }
}

private val Int.dp: Int get() = this

internal fun pilotProbe(action: () -> Unit): TouchTargetPilotModifier =
    TouchTargetPilotModifier().size(40.dp).clickable(action)
"""
        self.assertFalse(production.exists())
        self.assertFalse(test.exists())
        try:
            for path, content in ((production, source), (test, source.replace("ui.test", "ui.probe"))):
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content, encoding="utf-8")
            self._gradle(":mvi:detekt")
            reports = ROOT / "mvi/build/reports/detekt"
            for report in ("detekt", "mainAndroid", "mainJvm", "testJvm"):
                files = ET.parse(reports / f"{report}.xml").findall("file")
                findings = [
                    (file.attrib["name"], error.attrib["severity"])
                    for file in files for error in file.findall("error")
                    if error.attrib["source"] == "detekt.SmallTouchTarget"
                ]
                expected = [] if report == "testJvm" else [(production.relative_to(ROOT).as_posix(), "info")]
                self.assertEqual(expected, findings, report)

            # Info findings are included by Detekt's default baseline writer.
            # The pilot-only overlay must exclude just that rule, preserving a
            # known finding from another existing rule in both baseline passes.
            with production.open("a", encoding="utf-8") as stream:
                stream.write("\ninternal fun pilotBlocking() = kotlinx.coroutines.runBlocking { Unit }\n")
            self._gradle(":mvi:detektBaseline", ":mvi:detektBaselineMainJvm")
            base = ROOT / "mvi/build/detekt-baselines/mvi"
            for path in (base / "light/detektBaseline.xml", base / "typed/detektBaselineMainJvm.xml"):
                entries = [element.text or "" for element in ET.parse(path).iter("ID")]
                self.assertTrue(any(entry.startswith("NoRunBlocking:TouchTargetPilotProbe.kt:") for entry in entries), path)
                self.assertFalse(any(entry.startswith("SmallTouchTarget:") for entry in entries), path)
        finally:
            production.unlink(missing_ok=True)
            test.unlink(missing_ok=True)

    def _gradle(self, *tasks):
        result = subprocess.run(
            [str(ROOT / "gw"), *tasks, "--configuration-cache", "--console=plain"],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
            timeout=900,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


class TouchTargetsPositiveControlTest(unittest.TestCase):
    """One test per shape the gate claims to catch."""

    def _run_gate(self, source: str) -> subprocess.CompletedProcess[str]:
        """Point the gate at a temporary tree holding `source`, and run it."""
        with tempfile.TemporaryDirectory() as tmp:
            tree = pathlib.Path(tmp)
            probe = tree / PROBE_PATH
            probe.parent.mkdir(parents=True, exist_ok=True)
            probe.write_text(source, encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(GATE), "--root", str(tree)],
                cwd=ROOT,
                capture_output=True,
                text=True,
                check=False,
                timeout=120,
            )

    def _assert_reported(self, source: str) -> None:
        """The gate must report the planted violation, and name the file."""
        result = self._run_gate(source)
        self.assertEqual(
            result.returncode,
            FOUND,
            f"the gate must exit {FOUND} on a planted violation; it exited "
            f"{result.returncode}.\nstdout:\n{result.stdout}\nstderr:\n{result.stderr}",
        )
        self.assertIn(
            "Probe.kt",
            result.stdout,
            "the report must name the file the violation was planted in — a gate "
            "that found something else has not found the planted violation",
        )

    def test_a_clean_tree_is_green(self):
        """The baseline: a tree with only correct controls passes.

        Without this, a control that failed for an unrelated reason — a broken
        gate, a tree the gate cannot read — would look like a control that
        works.
        """
        result = self._run_gate(ONLY_CORRECT)
        self.assertEqual(
            result.returncode,
            0,
            f"the gate must be green on a tree of correct controls; it exited "
            f"{result.returncode}.\nstdout:\n{result.stdout}\nstderr:\n{result.stderr}",
        )

    def test_a_multiline_chain_with_the_lambda_form_is_reported(self):
        self._assert_reported(MULTILINE_LAMBDA)

    def test_a_multiline_chain_with_the_parenthesised_form_is_reported(self):
        self._assert_reported(MULTILINE_PARENTHESISED)

    def test_a_one_line_chain_is_reported(self):
        self._assert_reported(ONE_LINE)

    def test_a_correct_control_does_not_hide_a_violation(self):
        """The shape that made the first version of the gate useless.

        The file holds a correct chain and a violating one. A gate that skips
        a file because it mentions the helper reports this file as clean.
        """
        self._assert_reported(CORRECT_BESIDE_VIOLATING)

    def test_the_correct_chain_next_to_the_violation_is_not_reported(self):
        """Only the violating chain is a finding.

        The correct chain expands the target before the size constrains it, so
        its hit area is the minimum. A gate that reported it would push the
        codebase into removing the expansion, which is the opposite of what
        the rule asks for.
        """
        result = self._run_gate(CORRECT_BESIDE_VIOLATING)
        self.assertEqual(result.returncode, FOUND)
        # One file, one violation: the correct chain is not among them.
        self.assertEqual(
            result.stdout.count("Probe.kt"),
            1,
            f"exactly one chain in the file is a violation:\n{result.stdout}",
        )

    def test_a_width_below_the_minimum_is_reported(self):
        """`.width(24.dp)` is a size, and the gate reads it as one.

        A control that fixes its width is as small as a control that fixes
        both dimensions. The gate used to read only `.size(...)`, so this
        shape was invisible to it.
        """
        self._assert_reported(WIDTH_BELOW_MIN)

    def test_a_height_below_the_minimum_is_reported(self):
        """The same shape, fixing the height instead."""
        self._assert_reported(HEIGHT_BELOW_MIN)

    def test_a_required_size_below_the_minimum_is_reported(self):
        """`requiredSize` caps the target just as hard as `size`."""
        self._assert_reported(REQUIRED_SIZE_BELOW_MIN)

    def test_a_required_width_below_the_minimum_is_reported(self):
        """`requiredWidth` is the width form, with the same hit-area cap."""
        self._assert_reported(REQUIRED_WIDTH_BELOW_MIN)

    def test_a_required_height_below_the_minimum_is_reported(self):
        """`requiredHeight` is the height form, with the same hit-area cap."""
        self._assert_reported(REQUIRED_HEIGHT_BELOW_MIN)

    def test_every_supported_size_modifier_has_the_same_threshold(self):
        """Below 48 is a finding; 48 and above are not, for all six modifiers."""
        for modifier in ('size', 'width', 'height', 'requiredSize', 'requiredWidth', 'requiredHeight'):
            for dp, expected in ((40, FOUND), (48, 0), (52, 0)):
                with self.subTest(modifier=modifier, dp=dp):
                    source = f'''\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.{modifier}
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun Probe(onClick: () -> Unit) {{
    Icon(modifier = Modifier.{modifier}({dp}.dp).clickable {{ onClick() }})
}}
'''
                    result = self._run_gate(source)
                    self.assertEqual(expected, result.returncode, result.stdout + result.stderr)

    def test_the_expansion_must_be_outermost_for_the_whole_chain(self):
        """An expansion after the first size leaves that size capping the target."""
        source = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.touchTarget

@Composable
private fun Probe(onClick: () -> Unit) {
    Icon(modifier = Modifier.size(40.dp).touchTarget().clickable { onClick() })
}
"""
        self._assert_reported(source)

    def test_several_size_constraints_are_checked_independently(self):
        """A chain may carry more than one cap; each one is a separate witness."""
        source = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
private fun Probe(onClick: () -> Unit) {
    Icon(modifier = Modifier.width(24.dp).height(32.dp).clickable { onClick() })
}
"""
        result = self._run_gate(source)
        self.assertEqual(FOUND, result.returncode, result.stdout + result.stderr)
        self.assertEqual(2, result.stdout.count('Probe.kt'), result.stdout)

    def test_an_outermost_expansion_covers_every_later_constraint(self):
        source = """\
package com.singularity.todo.probe

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.touchTarget

@Composable
private fun Probe(onClick: () -> Unit) {
    Icon(modifier = Modifier.touchTarget().width(24.dp).height(32.dp).clickable { onClick() })
}
"""
        result = self._run_gate(source)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_the_expansion_before_a_width_is_not_reported(self):
        """The expansion before the size is what the rule asks for.

        The file holds the expanded chain and the violating one, and the gate
        has to report exactly the violating one. A gate that reported the
        expanded chain as well would push the codebase into removing the
        expansion, which is the opposite of what the rule asks; a gate that
        reported neither would not be reading the file at all.
        """
        result = self._run_gate(WIDTH_CORRECT_BESIDE_VIOLATING)
        self.assertEqual(
            result.returncode,
            FOUND,
            f"the gate must report the violating width chain; it exited "
            f"{result.returncode}.\nstdout:\n{result.stdout}"
            f"\nstderr:\n{result.stderr}",
        )
        self.assertEqual(
            result.stdout.count("Probe.kt"),
            1,
            f"exactly one chain in the file is a violation:\n{result.stdout}",
        )


class TestSourceSetScopeTest(unittest.TestCase):
    """The scope of the gate: the production sources, and only those.

    The scope is a half of the gate, and the half that used to be wrong. The
    gate skipped the lowercase substring `/test/`, and none of the repository's
    test roots is named that way — the roots are `jvmTest`, `commonTest`,
    `androidHostTest` and `androidTest`. So the gate read every test source of
    every module, and the first harness test that mounted a 40dp box — which
    is what a harness does constantly — turned a blocking gate red for a
    non-defect.

    A filter that is not proved is a filter that can rot: the next reader
    cannot tell whether the exclusion works or is merely claimed. So each
    root is planted with the violation and watched.
    """

    def _run_gate_over(self, files: dict[str, str]) -> subprocess.CompletedProcess[str]:
        """Point the gate at a temporary tree holding `files`, and run it."""
        with tempfile.TemporaryDirectory() as tmp:
            tree = pathlib.Path(tmp)
            for relative, source in files.items():
                probe = tree / relative
                probe.parent.mkdir(parents=True, exist_ok=True)
                probe.write_text(source, encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(GATE), "--root", str(tree)],
                cwd=ROOT,
                capture_output=True,
                text=True,
                check=False,
                timeout=120,
            )

    def test_a_violation_in_a_test_source_set_is_not_reported(self):
        """A harness test is not a defect.

        One violation per test root of the repository, all of them the shape a
        harness composes. The gate has to stay green.
        """
        files = {
            f"{root}/kotlin/com/singularity/todo/probe/Probe.kt": MULTILINE_LAMBDA
            for root in TEST_ROOTS
        }
        result = self._run_gate_over(files)
        self.assertEqual(
            result.returncode,
            0,
            f"the gate must not read the test source sets; it exited "
            f"{result.returncode}.\nstdout:\n{result.stdout}\nstderr:\n{result.stderr}",
        )

    def test_a_violation_in_a_production_source_set_is_reported(self):
        """The other half of the same scope: production code is still read."""
        for root in PRODUCTION_ROOTS:
            with self.subTest(root=root):
                result = self._run_gate_over(
                    {f"{root}/kotlin/com/singularity/todo/probe/Probe.kt": MULTILINE_LAMBDA}
                )
                self.assertEqual(
                    result.returncode,
                    FOUND,
                    f"the gate must read {root}; it exited {result.returncode}."
                    f"\nstdout:\n{result.stdout}\nstderr:\n{result.stderr}",
                )
                self.assertIn("Probe.kt", result.stdout)

    def test_production_code_in_a_package_named_test_is_reported(self):
        """The exclusion is a source set, not a name in the path.

        `shared/src/commonMain/kotlin/.../test/` is production code in a
        package that happens to be called `test`. A filter that skipped it on
        the strength of its name would have the same blindness as the
        `/test/` substring it replaced.
        """
        result = self._run_gate_over({PRODUCTION_IN_A_PACKAGE_NAMED_TEST: MULTILINE_LAMBDA})
        self.assertEqual(
            result.returncode,
            FOUND,
            f"production code is production code whatever its package is called; "
            f"the gate exited {result.returncode}.\nstdout:\n{result.stdout}"
            f"\nstderr:\n{result.stderr}",
        )
        self.assertIn("Probe.kt", result.stdout)

    def test_the_test_roots_of_the_repository_are_the_test_source_sets(self):
        """The roots above are the ones the gate has to skip.

        Read from the gate itself, so the list above and the gate cannot drift
        apart: a root that the gate stopped skipping would be a root the
        previous test would have caught, but a root that the gate started
        skipping by accident would not be caught by anything else.
        """
        gate = _load_gate_module()
        for root in TEST_ROOTS:
            with self.subTest(root=root):
                self.assertTrue(
                    gate._is_test_source(pathlib.PurePosixPath(root).parts),
                    f"{root} is a test source set and must not be read",
                )
        for root in PRODUCTION_ROOTS:
            with self.subTest(root=root):
                self.assertFalse(
                    gate._is_test_source(pathlib.PurePosixPath(root).parts),
                    f"{root} is a production source set and must be read",
                )


if __name__ == "__main__":
    unittest.main()
