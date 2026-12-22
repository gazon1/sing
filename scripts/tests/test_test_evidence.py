#!/usr/bin/env python3
"""Unit tests for the test-evidence index.

Run with: python3 -m unittest discover -s scripts/tests

Scope
-----
The index is the one place that says *what failed* and *where its evidence is*.
Three issues asked for it (#2664, #2666, #2669), and each of them asked for
one of the properties pinned below:

* **#2664** — a failing test carries a *direct path* to its diagnostics
  bundle, and the association is deterministic: a directory named after the
  class, so two concurrent tests cannot cross-link.
* **#2666** — a report that exists but cannot be read is *incomplete
  evidence*, not an empty successful run.
* **#2669** — a task that never ran is distinguishable from a task that ran
  and selected nothing, and the summary calls out what is missing.

And the outcome model, which is the reason the script exists at all: a task
that was **cancelled** or **timed out** is not a run whose tests failed, and
the report must not present it as one.
"""

from __future__ import annotations

import json
import os
import pathlib
import subprocess
import sys
import tempfile
import unittest

# Make the in-checkout package importable before any installed copy.
# The path is removed after import: modules are already cached in sys.modules,
# and leaving the checkout path in sys.path would leak into other tests.
SCRIPTS_SRC = pathlib.Path(__file__).resolve().parent.parent / "src"
_sys_path_added = str(SCRIPTS_SRC) not in sys.path
if _sys_path_added:
    sys.path.insert(0, str(SCRIPTS_SRC))
try:
    from evidence import reporter as mod  # noqa: E402
    from evidence.reporter import (  # noqa: E402
        Evidence,
        collect,
        profile_expectations,
        render_index,
        render_manifest,
    )
finally:
    if _sys_path_added:
        try:
            sys.path.remove(str(SCRIPTS_SRC))
        except ValueError:
            pass

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "test-evidence.py"

SUITE = (
    '<testsuite name="{cls}" tests="1">'
    '<testcase classname="{cls}" name="{case}"{file}>{body}</testcase>'
    "</testsuite>"
)


def _xml(body: str, cls: str = "com.example.Suite", case: str = "test", file: str = "") -> str:
    return '<?xml version="1.0" encoding="UTF-8"?>' + SUITE.format(
        cls=cls, case=case, file=file, body=body
    )


FAILURE = '<failure message="assertion failed">stack trace here</failure>'
ERROR = '<error message="java.lang.OutOfMemoryError">oom trace</error>'


class TreeTestCase(unittest.TestCase):
    """A throwaway repository root the script can read."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def write(self, relative: str, body: str) -> pathlib.Path:
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(body, encoding="utf-8")
        return path

    def collect(self, expect=None, task_outcome="unknown", globs=None):
        return mod.collect(
            self.root,
            globs or ["**/build/test-results/**/*.xml"],
            expect or [],
            task_outcome,
        )


class TestcaseOutcomeTest(TreeTestCase):
    """The reader's outcomes, in the index's vocabulary."""

    def test_a_failure_is_a_failure(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect()
        self.assertEqual([f.outcome for f in evidence.failures], ["failed"])

    def test_an_error_is_an_error_not_a_failure(self):
        # An OOM, a timeout or a crashed fixture is an `error`. Reading it as
        # a plain failure loses the distinction between "the code is wrong" and
        # "the run's infrastructure broke".
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(ERROR))
        evidence = self.collect()
        self.assertEqual([f.outcome for f in evidence.failures], ["error"])

    def test_a_retry_pass_is_flaky_not_passed(self):
        body = "<flakyFailure message='first attempt failed'>trace</flakyFailure>"
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(body))
        evidence = self.collect()
        self.assertEqual(evidence.failures, [])
        report = evidence.reports[0]
        self.assertEqual(report.counts.get("flaky"), 1)


class DiagnosticsAssociationTest(TreeTestCase):
    """#2664 — the direct path from a failing test to its bundle.

    Without a marker in the failure, the only thing the reader has is the
    shape of the tree, and the shape is a proof only when it leaves no room
    for a second reading. Several invocation directories under one class
    directory are exactly that room: the age of a directory says which run
    wrote last, not which run this failure belongs to.
    """

    def test_the_bundle_of_the_failing_class_is_named(self):
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-1/tree.txt", "tree")
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/attempt-1"],
        )

    def test_the_latest_attempt_wins(self):
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-1/tree.txt", "one")
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-2/tree.txt", "two")
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/attempt-2"],
        )

    def test_the_latest_attempt_is_the_highest_number(self):
        # `attempt-10` is LATER than `attempt-2`, and a string comparison
        # says the opposite — the reporter would link a failed test to the
        # bundle of a run nine attempts older.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-2/tree.txt", "two")
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-10/tree.txt", "ten")
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/attempt-10"],
        )

    def test_a_directory_that_is_not_an_attempt_is_not_guessed_at(self):
        # `attempt-x` is not an attempt the reporter can order, so it is
        # ignored: the numbered bundle is the one it can speak about.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-1/tree.txt", "one")
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-x/tree.txt", "x")
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/attempt-1"],
        )

    def test_another_class_bundle_is_not_borrowed(self):
        # The association is by class, so a bundle that belongs to a different
        # test is never attached to this one.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/OtherTest/attempt-1/tree.txt", "tree")
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_a_nested_test_falls_back_to_its_outer_class(self):
        self.write(
            "shared/build/test-results/jvmTest/TEST-x.xml",
            _xml(FAILURE, cls="com.example.OuterTest$Inner"),
        )
        self.write("shared/build/diagnostics/OuterTest/coroutines.txt", "dump")
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["shared/build/diagnostics/OuterTest"],
        )

    def test_the_invocation_scoped_bundle_is_named(self):
        # #3431 — the attempt directory belongs to an invocation, so it sits
        # one level below the class directory.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/9f2c/attempt-1/tree.txt", "tree")
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/9f2c/attempt-1"],
        )

    def test_the_highest_attempt_of_one_invocation_wins(self):
        # One invocation, two attempts: the last attempt of the run is the one
        # the report talks about. The attempts of one invocation are ordered
        # by their number, and that order is a fact about the run.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/only/attempt-1/tree.txt", "one")
        self.write("desktopApp/build/diagnostics/MenuBarTest/only/attempt-2/tree.txt", "two")
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/only/attempt-2"],
        )

    def test_several_invocations_are_not_resolved(self):
        # Two invocations of one class: two methods of one class that failed
        # in the same run leave exactly this. Nothing in the tree says which
        # of them this failure belongs to, so nothing is attached.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/old/attempt-1/tree.txt", "old")
        self.write("desktopApp/build/diagnostics/MenuBarTest/new/attempt-1/tree.txt", "new")
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_the_age_of_an_invocation_does_not_resolve_it(self):
        # The newer invocation is not the answer either: the age of a
        # directory says which run wrote last, not which run this failure
        # belongs to. A wrong link is worse than no link.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        old = self.write("desktopApp/build/diagnostics/MenuBarTest/old/attempt-1/tree.txt", "old")
        new = self.write("desktopApp/build/diagnostics/MenuBarTest/new/attempt-1/tree.txt", "new")
        os.utime(old.parent.parent, (1000, 1000))
        os.utime(new.parent.parent, (2000, 2000))
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_several_invocations_are_not_resolved_whatever_the_attempt_numbers_are(self):
        # The old run failed twice and the new one once. The attempt number
        # belongs to the attempt, not to the run, and neither of them says
        # which run the failure came from.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        old = self.write("desktopApp/build/diagnostics/MenuBarTest/old/attempt-2/tree.txt", "old")
        new = self.write("desktopApp/build/diagnostics/MenuBarTest/new/attempt-1/tree.txt", "new")
        os.utime(old.parent.parent, (1000, 1000))
        os.utime(new.parent.parent, (2000, 2000))
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_a_legacy_attempt_beside_an_invocation_is_not_resolved(self):
        # The legacy layout (the attempt directory directly under the class
        # directory) is still read — a report can travel from a run of either
        # layout — but a legacy attempt beside an invocation is a second
        # candidate, and two candidates are not a proof.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-2/tree.txt", "legacy")
        self.write("desktopApp/build/diagnostics/MenuBarTest/new/attempt-1/tree.txt", "new")
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_the_legacy_layout_with_one_candidate_still_works(self):
        # The layout before #3431 on its own: one candidate, and the reader
        # says it.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _xml(FAILURE, cls="com.example.MenuBarTest"),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-2/tree.txt", "legacy")
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/attempt-2"],
        )


def _marked_xml(cases, cls: str = "com.example.MenuBarTest") -> str:
    """A JUnit XML whose failures name their own diagnostics bundle.

    The desktop harness adds a suppressed exception `<diagnostics: ...>` to the
    failing exception, and Gradle prints suppressed exceptions into the stack
    trace of the report — so the report carries the exact path of the bundle.

    A testcase names one bundle, so `path` is one path; a list of paths names
    several, which is what a failure with two markers looks like.
    """
    body = "".join(
        '<testcase classname="{cls}" name="{name}">'
        '<failure message="assertion failed">java.lang.AssertionError: boom{markers}\n'
        "</failure></testcase>".format(cls=cls, name=name, markers=_marker_text(path))
        for name, path in cases
    )
    return (
        '<?xml version="1.0" encoding="UTF-8"?>'
        f'<testsuite name="suite" tests="{len(cases)}">{body}</testsuite>'
    )


def _marker_text(path) -> str:
    """The marker text of one failure: one path, or several."""
    paths = [path] if isinstance(path, str) else list(path)
    return "".join(
        "\n\tSuppressed: java.lang.Exception: &lt;diagnostics: {p}&gt;".format(p=one)
        for one in paths
    )


class DiagnosticsMarkerTest(TreeTestCase):
    """#3476 — a failure names its own bundle, and the reader believes it.

    Every harness invocation owns a directory of its own
    (`<Class>/<invocationId>/attempt-N/`), so two methods of one class that
    fail in the same run leave two directories under one class directory. The
    class directory alone cannot say which of them belongs to which failure,
    and the marker the failure carries can: it names the exact attempt
    directory.
    """

    def test_two_failures_of_one_class_keep_their_own_bundle(self):
        first = self.write("desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1/tree.txt", "a")
        second = self.write("desktopApp/build/diagnostics/MenuBarTest/bbb/attempt-1/tree.txt", "b")
        # The second invocation is the newer one — the layout lookup alone
        # would give its bundle to BOTH failures.
        os.utime(first.parent.parent, (1000, 1000))
        os.utime(second.parent.parent, (2000, 2000))
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml(
                [
                    ("testCreate", str(first.parent)),
                    ("testDelete", str(second.parent)),
                ]
            ),
        )
        evidence = self.collect()
        by_name = {failure.name: failure.diagnostics for failure in evidence.failures}
        self.assertEqual(
            by_name["testCreate"], ["desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1"]
        )
        self.assertEqual(
            by_name["testDelete"], ["desktopApp/build/diagnostics/MenuBarTest/bbb/attempt-1"]
        )

    def test_the_order_of_the_testcases_does_not_matter(self):
        first = self.write("desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1/tree.txt", "a")
        second = self.write("desktopApp/build/diagnostics/MenuBarTest/bbb/attempt-1/tree.txt", "b")
        os.utime(first.parent.parent, (1000, 1000))
        os.utime(second.parent.parent, (2000, 2000))
        cases = [("testCreate", str(first.parent)), ("testDelete", str(second.parent))]
        results = []
        for order in (cases, list(reversed(cases))):
            self.write("desktopApp/build/test-results/test/TEST-x.xml", _marked_xml(order))
            evidence = self.collect()
            results.append({failure.name: failure.diagnostics for failure in evidence.failures})
        self.assertEqual(results[0], results[1])

    def test_parallel_invocations_of_one_class_do_not_mix(self):
        # Two invocations of one class, one after the other, and the older one
        # is the one whose failure the report talks about. The age of a run
        # says nothing about which failure it belongs to.
        older = self.write("desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1/tree.txt", "a")
        newer = self.write("desktopApp/build/diagnostics/MenuBarTest/bbb/attempt-1/tree.txt", "b")
        os.utime(older.parent.parent, (1000, 1000))
        os.utime(newer.parent.parent, (2000, 2000))
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", str(older.parent))]),
        )
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1"],
        )

    def test_a_relative_marker_is_read_against_the_repository_root(self):
        # A report that travels between machines carries a path whose prefix
        # belongs to somebody else's checkout; the part below `build/` is the
        # part that means something here.
        self.write("desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1/tree.txt", "a")
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", "desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1")]),
        )
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1"],
        )

    def test_a_marker_of_the_legacy_layout_is_read(self):
        # The layout before #3431 named the attempt directory directly under
        # the class directory; the marker names it either way.
        self.write("desktopApp/build/diagnostics/MenuBarTest/attempt-1/tree.txt", "a")
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", "desktopApp/build/diagnostics/MenuBarTest/attempt-1")]),
        )
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/attempt-1"],
        )

    def test_a_marker_whose_bundle_is_missing_attaches_nothing(self):
        # The bundle of that run was not uploaded. The failure has said where
        # its bundle is, so every other directory is somebody else's — and
        # the only other directory here is exactly that.
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml(
                [("testCreate", "desktopApp/build/diagnostics/MenuBarTest/gone/attempt-1")]
            ),
        )
        self.write("desktopApp/build/diagnostics/MenuBarTest/new/attempt-1/tree.txt", "new")
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_a_marker_of_another_class_is_rejected(self):
        # The marker of another class's bundle is not a link to it.
        self.write("desktopApp/build/diagnostics/OtherTest/aaa/attempt-1/tree.txt", "other")
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", "desktopApp/build/diagnostics/OtherTest/aaa/attempt-1")]),
        )
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_a_marker_of_another_module_is_rejected(self):
        # The bundle of another module is not this report's bundle.
        self.write("shared/build/diagnostics/MenuBarTest/aaa/attempt-1/tree.txt", "other")
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", "shared/build/diagnostics/MenuBarTest/aaa/attempt-1")]),
        )
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_two_markers_of_the_same_bundle_name_one_bundle(self):
        # The same bundle named twice is still one bundle: the failure owns
        # it, and the reader attaches it once.
        bundle = self.write("desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1/tree.txt", "a")
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", [str(bundle.parent), str(bundle.parent)])]),
        )
        evidence = self.collect()
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1"],
        )

    def test_two_different_markers_attach_nothing(self):
        # Two bundles are named, and the reader does not know which one of
        # them is this failure's. It does not pick one and does not attach
        # both: the link is missing, not guessed.
        first = self.write("desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1/tree.txt", "a")
        second = self.write("desktopApp/build/diagnostics/MenuBarTest/bbb/attempt-1/tree.txt", "b")
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", [str(first.parent), str(second.parent)])]),
        )
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_a_marker_of_the_invocation_directory_is_rejected(self):
        # The invocation directory holds several attempts and is not a
        # bundle: only an attempt directory is one.
        invocation = self.write(
            "desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1/tree.txt", "a"
        )
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", str(invocation.parent.parent))]),
        )
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_a_marker_of_a_directory_inside_an_attempt_is_rejected(self):
        # A directory below the attempt directory is a part of the bundle,
        # not the bundle: the reader attaches the attempt itself.
        inside = self.write(
            "desktopApp/build/diagnostics/MenuBarTest/aaa/attempt-1/nested/tree.txt", "a"
        )
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", str(inside.parent))]),
        )
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])

    def test_a_marker_outside_the_class_directory_is_rejected(self):
        # A directory that merely has a `diagnostics` component in its path is
        # not a bundle: the bundle lives under `build/diagnostics/<Class>`.
        self.write("desktopApp/build/diagnostics/elsewhere/aaa/attempt-1/tree.txt", "other")
        self.write(
            "desktopApp/build/test-results/test/TEST-x.xml",
            _marked_xml([("testCreate", "desktopApp/build/diagnostics/elsewhere/aaa/attempt-1")]),
        )
        evidence = self.collect()
        self.assertEqual(evidence.failures[0].diagnostics, [])


class TaskOutcomeTest(TreeTestCase):
    """#2663 — the task outcome and the testcase outcomes are separate."""

    def test_a_cancelled_task_is_not_rendered_as_a_failed_run(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(task_outcome="cancelled")
        index = mod.render_index(evidence)
        self.assertIn("The run did not finish (`cancelled`)", index)
        self.assertIn("they are not the verdict", index)

    def test_a_timed_out_task_is_not_rendered_as_a_failed_run(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(task_outcome="timed_out")
        self.assertIn("The run did not finish (`timed_out`)", mod.render_index(evidence))

    def test_a_failed_task_renders_the_failing_testcases(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(task_outcome="failed")
        index = mod.render_index(evidence)
        self.assertIn("## Failing testcases (1)", index)
        self.assertNotIn("The run did not finish", index)

    def test_the_task_outcome_vocabulary_is_closed(self):
        # The vocabulary is the contract with the callers: a caller that passes
        # an outcome nobody defined would produce a report nobody can read.
        self.assertEqual(
            set(mod.TASK_OUTCOMES),
            {"passed", "failed", "skipped", "not_run", "cancelled", "timed_out", "unknown"},
        )
        self.assertEqual(
            set(mod.TESTCASE_OUTCOMES),
            {"passed", "failed", "error", "skipped", "flaky", "unknown"},
        )


class IncompleteEvidenceTest(TreeTestCase):
    """#2666/#2669 — missing, unreadable and empty are three different things."""

    def test_a_missing_report_is_not_run(self):
        evidence = self.collect(expect=["desktopApp:test"])
        self.assertEqual(evidence.missing_tasks, ["desktopApp:test"])
        self.assertTrue(evidence.incomplete)
        self.assertIn("no report", mod.render_index(evidence))

    def test_an_empty_report_is_not_missing(self):
        # The task ran and selected nothing. That is a successful empty report,
        # and it is NOT the same thing as a task that never ran.
        self.write(
            "desktopApp/build/test-results/test/TEST-empty.xml",
            '<?xml version="1.0"?><testsuite name="e" tests="0"/>',
        )
        evidence = self.collect(expect=["desktopApp:test"])
        self.assertEqual(evidence.missing_tasks, [])
        self.assertFalse(evidence.incomplete)
        self.assertIn("0 testcases", mod.render_index(evidence))

    def test_an_unreadable_report_is_incomplete_evidence(self):
        self.write("shared/build/test-results/jvmTest/TEST-broken.xml", "<testsuite")
        evidence = self.collect()
        self.assertTrue(evidence.incomplete)
        self.assertEqual(len(evidence.unreadable), 1)
        self.assertIn("unreadable", mod.render_index(evidence))

    def test_an_unreadable_report_is_not_an_empty_one(self):
        # The reader is strict on purpose: a malformed report must not read as
        # a task that ran and found nothing.
        self.write("shared/build/test-results/jvmTest/TEST-broken.xml", "<testsuite")
        evidence = self.collect(expect=["shared:jvmTest"])
        self.assertTrue(evidence.reports[0].counts == {})

    def test_an_unreadable_report_is_not_a_missing_one(self):
        # The report EXISTS — the task wrote it. What failed is the reader.
        # Calling it a missing report would say twice that the task wrote
        # nothing, and the second statement would be false.
        self.write("shared/build/test-results/jvmTest/TEST-broken.xml", "<testsuite")
        evidence = self.collect(expect=["shared:jvmTest"])
        self.assertEqual(evidence.missing_tasks, [])
        self.assertEqual(len(evidence.unreadable), 1)
        self.assertTrue(evidence.incomplete)

    def test_a_complete_run_says_so(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(expect=["shared:jvmTest"])
        self.assertFalse(evidence.incomplete)
        self.assertIn(
            "None: every expected task produced a readable report.", mod.render_index(evidence)
        )


class ReportIdentityTest(TreeTestCase):
    """The report's own name, read off its path."""

    def test_a_gradle_report_names_its_task(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        self.write("core-domain/build/test-results/jvmTest/TEST-b.xml", _xml(FAILURE))
        evidence = self.collect()
        self.assertEqual(
            sorted(report.task for report in evidence.reports),
            ["core-domain:jvmTest", "shared:jvmTest"],
        )

    def test_an_instrumented_report_names_its_task(self):
        self.write(
            "androidApp/build/outputs/androidTest-results/connected/debug/TEST-a.xml",
            _xml(FAILURE),
        )
        evidence = self.collect(globs=["**/androidTest-results/**/*.xml"])
        self.assertEqual(evidence.reports[0].task, "androidApp:connectedDebugAndroidTest")

    def test_a_maestro_report_names_the_maestro_task(self):
        self.write(
            "build/maestro-results/01-launch-today.xml",
            _xml(FAILURE, file=' file="Maestro/flows/smoke/01-launch-today.yaml"'),
        )
        evidence = self.collect(globs=["build/maestro-results/*.xml"])
        self.assertEqual(evidence.reports[0].task, "maestro:flows")
        self.assertEqual(evidence.reports[0].module, "maestro")

    def test_a_maestro_failure_finds_its_own_artifact_directory(self):
        # The Maestro tier writes the flow's screenshots and logcat next to the
        # flow's own JUnit file, under the flow's name.
        self.write("build/maestro-results/01-launch-today.xml", _xml(FAILURE))
        self.write("build/maestro-results/01-launch-today/01-launch-today_screen.png", "png")
        evidence = self.collect(globs=["build/maestro-results/*.xml"])
        self.assertEqual(
            evidence.failures[0].diagnostics,
            ["build/maestro-results/01-launch-today"],
        )

    def test_a_nested_module_names_its_whole_path(self):
        # `tools/unwritten-properties` is a Gradle project INSIDE another
        # directory. Taking the first segment of the path would call it
        # `tools` — a module no profile declares, so its reports would look
        # like a task nobody ran. The identity is written the way the profile
        # vocabulary writes it: with colons.
        self.write("tools/unwritten-properties/build/test-results/test/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect()
        self.assertEqual(evidence.reports[0].task, "tools:unwritten-properties:test")
        self.assertEqual(evidence.reports[0].module, "tools:unwritten-properties")

    def test_the_nested_module_is_the_one_the_profile_declares(self):
        # The profile says `tools:unwritten-properties:test`, so the report of
        # that task has to answer to the same name — otherwise the reporter
        # calls a report it is holding missing.
        self.write("tools/unwritten-properties/build/test-results/test/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(expect=["tools:unwritten-properties:test"])
        self.assertEqual(evidence.missing_tasks, [])


class ProfileAndMetadataTest(TreeTestCase):
    """#2663/#2669 — the profile names the run, the metadata describes it."""

    def run_main(self, *args: str) -> dict:
        code = mod.main(["--root", str(self.root), "--out-dir", "build/evidence", *args])
        self.assertEqual(code, 0)
        manifest = self.root / "build" / "evidence" / "manifest.json"
        return json.loads(manifest.read_text(encoding="utf-8"))

    def test_profile_mode_rejects_manual_expect_override(self):
        # The profile is the declared source of expectations. Mixing a manual
        # --expect with --profile would create a second definition that can
        # drift (the exact defect #2762 closes for the CLI contract).
        with self.assertRaises(SystemExit) as raised:
            mod.main(
                [
                    "--root",
                    str(self.root),
                    "--out-dir",
                    "build/evidence",
                    "--profile",
                    "fast",
                    "--expect",
                    "shared:jvmTest",
                ]
            )
        self.assertEqual(raised.exception.code, 2)

    def test_profile_mode_rejects_manual_glob_override(self):
        # --glob is also a manual override of the profile's declared report
        # locations; mixing it with --profile is rejected for the same reason.
        with self.assertRaises(SystemExit) as raised:
            mod.main(
                [
                    "--root",
                    str(self.root),
                    "--out-dir",
                    "build/evidence",
                    "--profile",
                    "fast",
                    "--glob",
                    "**/build/test-results/**/*.xml",
                ]
            )
        self.assertEqual(raised.exception.code, 2)

    def test_manual_mode_still_accepts_expect_and_glob(self):
        # Local/manual mode remains available: explicit --expect/--glob without
        # --profile is the escape hatch for ad-hoc local runs.
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        manifest = self.run_main(
            "--glob",
            "**/build/test-results/**/*.xml",
            "--expect",
            "shared:jvmTest",
            "--task-outcome",
            "failed",
        )
        self.assertEqual(manifest["missing_tasks"], [])
        self.assertEqual(manifest["profile"], "")
        self.assertEqual(len(manifest["reports"]), 1)

    def test_the_profile_alone_declares_what_the_run_owes(self):
        manifest = self.run_main("--profile", "fast", "--task-outcome", "passed")
        self.assertEqual(manifest["missing_tasks"], mod.profile_expectations("fast"))

    def test_the_manifest_explains_the_tasks_it_does_not_report(self):
        # A task of the profile that is absent from the reports is not missing
        # evidence — its report arrives later, or the population selected no
        # test of it. The artifact says which, so it explains itself away from
        # the repository's configuration file.
        manifest = self.run_main("--profile", "fast", "--task-outcome", "passed")
        self.assertEqual(manifest["expected_tasks"], mod.profile_expectations("fast"))
        self.assertEqual(manifest["deferred_tasks"], list(mod.wg.profile_deferred("fast")))
        self.assertEqual(manifest["conditional_tasks"], list(mod.wg.profile_conditional("fast")))
        # The three lists are disjoint: a task is in exactly one of them.
        lists = [
            set(manifest["expected_tasks"]),
            set(manifest["deferred_tasks"]),
            set(manifest["conditional_tasks"]),
        ]
        self.assertEqual(lists[0] & lists[1], set())
        self.assertEqual(lists[0] & lists[2], set())
        self.assertEqual(lists[1] & lists[2], set())

    def test_the_index_names_the_tasks_of_the_profile(self):
        code = mod.main(
            ["--root", str(self.root), "--out-dir", "build/evidence", "--profile", "fast"]
        )
        self.assertEqual(code, 0)
        index = (self.root / "build" / "evidence" / "index.md").read_text(encoding="utf-8")
        self.assertIn("## The tasks of the profile", index)
        self.assertIn("deferred:", index)
        self.assertIn("conditional:", index)

    def test_the_population_comes_from_the_profile(self):
        manifest = self.run_main("--profile", "fast", "--task-outcome", "passed")
        self.assertEqual(manifest["population"], "fast")

    def test_the_device_profile_finds_the_instrumented_reports(self):
        # The device tier writes its reports under `androidTest-results`, and
        # a reporter asked for `device` that looked in the JVM place would
        # report a run that has no reports in it.
        self.write(
            "androidApp/build/outputs/androidTest-results/connected/debug/TEST-a.xml",
            _xml(FAILURE),
        )
        manifest = self.run_main("--profile", "device", "--task-outcome", "failed")
        self.assertEqual(manifest["missing_tasks"], [])
        self.assertEqual(
            sorted(report["task"] for report in manifest["reports"]),
            ["androidApp:connectedDebugAndroidTest"],
        )

    def test_the_e2e_profile_finds_the_maestro_reports(self):
        self.write("build/maestro-results/01-launch-today.xml", _xml(FAILURE))
        manifest = self.run_main("--profile", "e2e", "--task-outcome", "failed")
        self.assertEqual(manifest["missing_tasks"], [])
        self.assertEqual(
            sorted(report["task"] for report in manifest["reports"]),
            ["maestro:flows"],
        )

    def test_the_all_profile_finds_the_reports_of_every_tier(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        self.write(
            "androidApp/build/outputs/androidTest-results/connected/debug/TEST-b.xml",
            _xml(FAILURE),
        )
        self.write("build/maestro-results/01-launch-today.xml", _xml(FAILURE))
        manifest = self.run_main("--profile", "all", "--task-outcome", "failed")
        # The union of the three globs, and each tier's report found by its
        # own name — the point of the profile saying where its reports live.
        self.assertEqual(
            sorted(report["task"] for report in manifest["reports"]),
            ["androidApp:connectedDebugAndroidTest", "maestro:flows", "shared:jvmTest"],
        )

    def test_a_metadata_file_describes_the_environment(self):
        # The platform runner already knows the device, the API level and the
        # APK; the workflow passes its file on rather than retyping it.
        self.write(
            "build/android-ui-results/environment.json",
            json.dumps(
                {
                    "kind": "emulator",
                    "device": "Pixel 6",
                    "api": "36",
                    "apk": "app-debug.apk",
                    "commit": "abc1234",
                }
            ),
        )
        manifest = self.run_main(
            "--profile",
            "device",
            "--metadata-file",
            "build/android-ui-results/environment.json",
        )
        self.assertEqual(manifest["metadata"]["device"], "Pixel 6")
        self.assertEqual(manifest["metadata"]["api"], "36")
        self.assertEqual(manifest["metadata"]["commit"], "abc1234")

    def test_an_unreadable_metadata_file_leaves_the_run_described(self):
        # A missing metadata file must not cost the report: the report is
        # about the evidence, and the environment is a fact about the machine.
        self.write("build/android-ui-results/environment.json", "{not json")
        manifest = self.run_main(
            "--profile",
            "device",
            "--metadata-file",
            "build/android-ui-results/environment.json",
        )
        self.assertNotIn("device", manifest["metadata"])


class ManifestTest(TreeTestCase):
    """The manifest is the machine-readable half of the same answer."""

    def test_the_manifest_carries_the_run_identity(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(task_outcome="failed")
        evidence.population = "fast"
        evidence.commit = "abc1234"
        evidence.run_id = "42"
        manifest = mod.render_manifest(evidence)
        self.assertEqual(manifest["population"], "fast")
        self.assertEqual(manifest["commit"], "abc1234")
        self.assertEqual(manifest["run_id"], "42")
        self.assertEqual(manifest["task_outcome"], "failed")
        self.assertEqual(len(manifest["failures"]), 1)
        # It has to survive a round trip: the point of a manifest is that
        # something else reads it.
        self.assertEqual(json.loads(json.dumps(manifest)), manifest)

    def test_the_manifest_paths_are_relative_to_the_repository(self):
        # A manifest that spells out `/home/someone/build/...` is a manifest
        # of one machine, and the evidence is meant to travel between them.
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(task_outcome="failed")
        manifest = mod.render_manifest(evidence)
        self.assertEqual(
            manifest["reports"][0]["path"],
            "shared/build/test-results/jvmTest/TEST-a.xml",
        )


class MarkdownTest(TreeTestCase):
    """The index is read by a person; the report content is not written by us."""

    def test_a_pipe_in_a_test_name_does_not_break_the_table(self):
        body = '<failure message="a | b">trace</failure>'
        self.write(
            "shared/build/test-results/jvmTest/TEST-a.xml",
            _xml(body, cls="com.example.Suite", case="test | pipe"),
        )
        index = mod.render_index(self.collect(task_outcome="failed"))
        rows = [
            line
            for line in index.splitlines()
            if line.startswith("| ") and "com.example.Suite" in line
        ]
        self.assertTrue(rows)
        for row in rows:
            # A row of the failure table has five columns and six pipes; an
            # unescaped pipe in the name would make it seven.
            self.assertEqual(row.count("|") - row.count("\\|"), 6)

    def test_a_backtick_in_a_test_name_does_not_close_the_code_span(self):
        self.write(
            "shared/build/test-results/jvmTest/TEST-a.xml",
            _xml(FAILURE, cls="com.example.Suite", case="test `code`"),
        )
        index = mod.render_index(self.collect(task_outcome="failed"))
        # The fence is doubled, so the backtick in the name stays inside the
        # span instead of ending it.
        self.assertIn("``com.example.Suite.test `code`", index)


if __name__ == "__main__":
    unittest.main()


class WrapperCliTest(TreeTestCase):
    """The standalone script remains a working compatibility wrapper."""

    def test_wrapper_script_runs_via_python(self):
        # The entry point stays usable as `python3 scripts/test-evidence.py ...`
        # for existing workflows and local usage.
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        result = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--root",
                str(self.root),
                "--out-dir",
                "build/evidence",
                "--profile",
                "fast",
                "--task-outcome",
                "failed",
            ],
            capture_output=True,
            text=True,
            check=False,
            timeout=30,
        )
        self.assertEqual(result.returncode, 0, msg=result.stderr)
        manifest = json.loads(
            (self.root / "build" / "evidence" / "manifest.json").read_text(encoding="utf-8")
        )
        self.assertEqual(manifest["task_outcome"], "failed")
        self.assertEqual(manifest["profile"], "fast")
        self.assertEqual(len(manifest["failures"]), 1)
        self.assertEqual(manifest["failures"][0]["outcome"], "failed")

    def test_wrapper_rejects_profile_with_manual_override(self):
        result = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--root",
                str(self.root),
                "--out-dir",
                "build/evidence",
                "--profile",
                "fast",
                "--expect",
                "shared:jvmTest",
            ],
            capture_output=True,
            text=True,
            check=False,
            timeout=30,
        )
        # argparse usage error: the profile/manual-override conflict is rejected.
        self.assertEqual(result.returncode, 2, msg=result.stderr + result.stdout)
        self.assertIn("cannot be combined", result.stderr + result.stdout)
        self.assertIn("--expect", result.stderr + result.stdout)

    def test_wrapper_runs_from_another_working_directory(self):
        # The CLI is invoked by workflows/scripts from varying working dirs.
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        elsewhere = self.root / "elsewhere"
        elsewhere.mkdir()
        result = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--root",
                str(self.root),
                "--out-dir",
                "build/evidence",
                "--profile",
                "fast",
                "--task-outcome",
                "failed",
            ],
            cwd=elsewhere,
            capture_output=True,
            text=True,
            check=False,
            timeout=30,
        )
        self.assertEqual(result.returncode, 0, msg=result.stderr + result.stdout)
        manifest = json.loads(
            (self.root / "build" / "evidence" / "manifest.json").read_text(encoding="utf-8")
        )
        self.assertEqual(manifest["profile"], "fast")
        self.assertEqual(len(manifest["reports"]), 1)


class ManifestSchemaContractTest(TreeTestCase):
    """#2762 — manifest schema is explicit/controlled, not accidental."""

    def test_manifest_has_only_the_controlled_top_level_keys(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(task_outcome="failed")
        evidence.population = "fast"
        evidence.profile = "fast"
        evidence.commit = "abc1234"
        evidence.run_id = "42"
        manifest = mod.render_manifest(evidence)
        self.assertEqual(
            set(manifest.keys()),
            {
                "task_outcome",
                "population",
                "profile",
                "commit",
                "run_id",
                "metadata",
                "reports",
                "failures",
                "missing_tasks",
                "unreadable",
                "expected_tasks",
                "deferred_tasks",
                "conditional_tasks",
                "incomplete",
            },
        )

    def test_report_entry_has_only_controlled_keys(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        manifest = mod.render_manifest(self.collect(task_outcome="failed"))
        self.assertEqual(
            set(manifest["reports"][0].keys()),
            {"path", "module", "task", "readable", "reason", "counts"},
        )

    def test_failure_entry_has_only_controlled_keys(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        manifest = mod.render_manifest(self.collect(task_outcome="failed"))
        self.assertEqual(
            set(manifest["failures"][0].keys()),
            {"classname", "name", "outcome", "message", "report", "diagnostics"},
        )

    def test_unreadable_entry_has_only_controlled_keys(self):
        self.write("shared/build/test-results/jvmTest/TEST-broken.xml", "<testsuite")
        manifest = mod.render_manifest(self.collect())
        self.assertEqual(set(manifest["unreadable"][0].keys()), {"path", "reason"})

    def test_relative_path_conversion_preserved_for_reports_and_failures(self):
        self.write("shared/build/test-results/jvmTest/TEST-a.xml", _xml(FAILURE))
        evidence = self.collect(task_outcome="failed")
        manifest = mod.render_manifest(evidence)
        # Report path is relative.
        self.assertEqual(
            manifest["reports"][0]["path"],
            "shared/build/test-results/jvmTest/TEST-a.xml",
        )
        # Failure report path is relative.
        self.assertEqual(
            manifest["failures"][0]["report"],
            "shared/build/test-results/jvmTest/TEST-a.xml",
        )
        # No absolute paths leak.
        for report in manifest["reports"]:
            self.assertFalse(os.path.isabs(report["path"]), report["path"])
        for failure in manifest["failures"]:
            self.assertFalse(os.path.isabs(failure["report"]), failure["report"])
