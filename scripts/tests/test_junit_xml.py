#!/usr/bin/env python3
"""Unit tests for traceability.junit_xml.

Run with: python3 -m unittest discover -s scripts/tests

Scope note
----------
``junit_xml.py``'s docstring pointed its reader at ``scripts/tests/test_kiwi_sync.py``
for the safety net. That file was deleted along with the Kiwi TCMS stand, so the
docstring asserted coverage that no longer existed — and the behaviour it described
had drifted into ``test_traceability.py`` instead, where it is reachable but not
obviously located.

This file covers the parser's own contracts directly, and covers the two paths the
``test_traceability.py`` helper structurally cannot reach:

* ``_junit()`` there always emits a bare ``<testsuite>`` root, so the
  ``<testsuites>`` container — the shape **Maestro** actually produces, one suite
  per flow — had no test at all. That is the same shape ``file`` matching and
  ``_FLOW_ROOTS`` joining depend on.
* message truncation and non-numeric ``time`` were unpinned.
"""

from __future__ import annotations

import pathlib
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "src"))

from traceability.junit_xml import (  # noqa: E402
    MESSAGE_LIMIT,
    TestCaseResult,
    iter_result_files,
    parse_junit,
    parse_junit_file,
    parse_junit_file_strict,
)


def _write(directory: pathlib.Path, body: str, name: str = "TEST-x.xml") -> pathlib.Path:
    path = pathlib.Path(directory) / name
    path.write_text(
        '<?xml version="1.0" encoding="UTF-8"?>' + body,
        encoding="utf-8",
    )
    return path


class RootShapeTest(unittest.TestCase):
    """Both root shapes must parse; Maestro uses the container, Gradle the bare suite."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_bare_testsuite_root(self):
        path = _write(
            self.dir, '<testsuite name="s"><testcase classname="C" name="a()"/></testsuite>'
        )
        results = parse_junit_file(path)
        self.assertEqual([r.name for r in results], ["a()"])

    def test_testsuites_container_collects_every_suite(self):
        """The shape Maestro writes: one <testsuite> per flow inside a container."""
        path = _write(
            self.dir,
            """
        <testsuites>
          <testsuite name="flow A">
            <testcase classname="dev.mobile.maestro" name="launch"
                      file="Maestro/flows/smoke/01-launch.yaml"/>
          </testsuite>
          <testsuite name="flow B">
            <testcase classname="dev.mobile.maestro" name="create"
                      file="Maestro/flows/tasks/17-create.yaml"/>
          </testsuite>
        </testsuites>
        """,
        )
        results = parse_junit_file(path)
        self.assertEqual(
            sorted(r.file for r in results),
            ["Maestro/flows/smoke/01-launch.yaml", "Maestro/flows/tasks/17-create.yaml"],
            "the <testsuites> container must yield every suite's cases",
        )

    def test_classname_comes_from_the_case_not_the_suite(self):
        """Gradle writes the Gradle task suffix into <testsuite name>.

        That value matches no FQN in the repository, so taking the class from the
        suite instead of the case silently breaks the join.
        """
        path = _write(
            self.dir,
            '<testsuite name="AgendaDslTest[jvm]">'
            '<testcase classname="com.singularity.todo.X" name="a()"/>'
            "</testsuite>",
        )
        self.assertEqual(parse_junit_file(path)[0].classname, "com.singularity.todo.X")


class PrecedenceTest(unittest.TestCase):
    """failure > error > skipped > passed. Not arbitrary; see _classify."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_failure_beats_skipped(self):
        path = _write(
            self.dir,
            '<testsuite><testcase classname="C" name="a()">'
            '<skipped/><failure message="boom"/></testcase></testsuite>',
        )
        self.assertEqual(parse_junit_file(path)[0].status, "failed")

    def test_error_beats_skipped(self):
        path = _write(
            self.dir,
            '<testsuite><testcase classname="C" name="a()">'
            '<skipped/><error message="infra"/></testcase></testsuite>',
        )
        self.assertEqual(parse_junit_file(path)[0].status, "error")

    def test_no_child_is_passed(self):
        path = _write(self.dir, '<testsuite><testcase classname="C" name="a()"/></testsuite>')
        self.assertEqual(parse_junit_file(path)[0].status, "passed")

    def test_error_is_a_failing_outcome(self):
        """`error` is distinct from `failed` but must not read as success."""
        path = _write(
            self.dir,
            '<testsuite><testcase classname="C" name="a()">'
            '<error message="x"/></testcase></testsuite>',
        )
        self.assertTrue(parse_junit_file(path)[0].failed_like)


class MessageAndTimeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_message_is_truncated_to_the_limit(self):
        """The summary line is bounded; the trace beside it is not."""
        long = "E" * (MESSAGE_LIMIT + 500)
        path = _write(
            self.dir,
            f'<testsuite><testcase classname="C" name="a()">'
            f'<failure message="{long}"/></testcase></testsuite>',
        )
        self.assertEqual(len(parse_junit_file(path)[0].message), MESSAGE_LIMIT)

    def test_truncation_does_not_touch_the_stacktrace(self):
        """A long message may be cut; the trace is the evidence and stays whole."""
        long = "E" * (MESSAGE_LIMIT + 500)
        trace = "T" * (MESSAGE_LIMIT * 2)
        path = _write(
            self.dir,
            f'<testsuite><testcase classname="C" name="a()">'
            f'<failure message="{long}">{trace}</failure></testcase></testsuite>',
        )
        result = parse_junit_file(path)[0]
        self.assertEqual(len(result.message), MESSAGE_LIMIT)
        self.assertEqual(result.stacktrace, trace)

    def test_elapsed_time_is_parsed(self):
        path = _write(
            self.dir, '<testsuite><testcase classname="C" name="a()" time="1.5"/></testsuite>'
        )
        self.assertEqual(parse_junit_file(path)[0].time, 1.5)

    def test_non_numeric_time_becomes_zero(self):
        """A malformed duration must not lose the whole result."""
        path = _write(
            self.dir, '<testsuite><testcase classname="C" name="a()" time="n/a"/></testsuite>'
        )
        self.assertEqual(parse_junit_file(path)[0].time, 0.0)

    def test_missing_attributes_default_to_empty(self):
        path = _write(self.dir, "<testsuite><testcase/></testsuite>")
        result = parse_junit_file(path)[0]
        self.assertEqual(result.classname, "")
        self.assertEqual(result.name, "")
        self.assertEqual(result.file, "")
        self.assertEqual(result.timestamp, "")

    def test_testcase_timestamp_is_carried_raw(self):
        """Maestro writes when the flow started; a downloaded file cannot say that."""
        path = _write(
            self.dir,
            '<testsuite><testcase classname="C" name="a()" '
            'timestamp="2026-11-10T09:10:56"/></testsuite>',
        )
        self.assertEqual(parse_junit_file(path)[0].timestamp, "2026-11-10T09:10:56")


class MalformedInputTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_malformed_file_is_skipped_not_raised(self):
        """One bad artefact must not abort a whole sync."""
        path = _write(self.dir, "<testsuite><testcase></testsuite>")
        self.assertEqual(parse_junit_file(path), [])

    def test_one_bad_file_does_not_lose_the_good_ones(self):
        _write(self.dir, "<testsuite><testcase></testsuite>", name="TEST-bad.xml")
        _write(
            self.dir,
            '<testsuite><testcase classname="C" name="good()"/></testsuite>',
            name="TEST-good.xml",
        )
        self.assertEqual([r.name for r in parse_junit([self.dir])], ["good()"])

    def test_missing_file_is_skipped_not_raised_by_tolerant_reader(self):
        """A missing report is reported on stderr, not an empty-but-silent pass."""
        path = self.dir / "TEST-missing.xml"
        self.assertEqual(parse_junit_file(path), [])

    def test_missing_file_raises_from_strict_reader(self):
        """Strict readers must surface a missing report as a source error."""
        path = self.dir / "TEST-missing.xml"
        with self.assertRaises(FileNotFoundError):
            parse_junit_file_strict(path)

    def test_malformed_file_raises_from_strict_reader(self):
        path = _write(self.dir, "<testsuite><testcase></testsuite>")
        with self.assertRaises(ET.ParseError):
            parse_junit_file_strict(path)

    def test_empty_suite_parses_to_empty_list(self):
        path = _write(self.dir, "<testsuite/>")
        self.assertEqual(parse_junit_file(path), [])
        self.assertEqual(parse_junit_file_strict(path), [])


class ResultFileSelectionTest(unittest.TestCase):
    def test_missing_directory_yields_empty(self):
        self.assertEqual(parse_junit([pathlib.Path("/nonexistent-xyz")]), [])
        self.assertEqual(iter_result_files(pathlib.Path("/nonexistent-xyz")), [])

    def test_files_are_sorted_for_a_byte_identical_rebuild(self):
        with tempfile.TemporaryDirectory() as tmp:
            for name in ("TEST-b.xml", "TEST-a.xml", "TEST-c.xml"):
                _write(
                    pathlib.Path(tmp),
                    f'<testsuite><testcase name="{name}"/></testsuite>',
                    name=name,
                )
            self.assertEqual(
                [p.name for p in iter_result_files(pathlib.Path(tmp))],
                ["TEST-a.xml", "TEST-b.xml", "TEST-c.xml"],
            )

    def test_a_flow_named_report_is_selected(self):
        """Maestro names its reports after the flow, not after a test class.

        A glob that only knows Gradle's `TEST-*.xml` naming sees none of
        them, and the Maestro traceability matrix came out empty that way —
        a suite that ran everything and reported nothing.
        """
        with tempfile.TemporaryDirectory() as tmp:
            _write(
                pathlib.Path(tmp),
                '<testsuite><testcase name="flow"/></testsuite>',
                name="agenda-login.xml",
            )
            self.assertEqual(
                [p.name for p in iter_result_files(pathlib.Path(tmp))], ["agenda-login.xml"]
            )

    def test_non_xml_files_are_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            _write(pathlib.Path(tmp), "<testsuite/>", name="other.txt")
            self.assertEqual(iter_result_files(pathlib.Path(tmp)), [])


class DtoTest(unittest.TestCase):
    def test_result_is_immutable_and_comparable(self):
        """Frozen so a projection step cannot mutate another caller's view."""
        r = TestCaseResult(classname="C", name="n", status="passed")
        with self.assertRaises(Exception):
            r.status = "failed"


class SuiteAndRawStatusTest(unittest.TestCase):
    """The fields the gates that judge a suite (not just a case) need.

    They used to parse the XML themselves; these pin what the shared reader
    must carry for them to keep their behaviour.
    """

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = pathlib.Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_raw_status_is_carried(self):
        """Some reporters say FAILED in the attribute and put no child element."""
        path = _write(
            self.dir, '<testsuite><testcase classname="C" name="a()" status="FAILED"/></testsuite>'
        )
        self.assertEqual(parse_junit_file(path)[0].raw_status, "FAILED")

    def test_class_attribute_is_a_classname_fallback(self):
        path = _write(self.dir, '<testsuite><testcase class="com.x.C" name="a()"/></testsuite>')
        self.assertEqual(parse_junit_file(path)[0].classname, "com.x.C")

    def test_raw_reader_returns_the_root_and_keeps_suite_attributes(self):
        from traceability.junit_xml import parse_junit_file_raw

        path = _write(self.dir, '<testsuite name="S" tests="3" skipped="1"/>')
        root = parse_junit_file_raw(path)
        self.assertEqual(
            (root.tag, root.get("tests"), root.get("skipped")), ("testsuite", "3", "1")
        )

    def test_raw_reader_raises_on_malformed_input(self):
        from traceability.junit_xml import parse_junit_file_raw

        path = _write(self.dir, "<testsuite><testcase></testsuite>")
        with self.assertRaises(ET.ParseError):
            parse_junit_file_raw(path)

    def test_raw_reader_raises_on_a_missing_file(self):
        from traceability.junit_xml import parse_junit_file_raw

        with self.assertRaises(FileNotFoundError):
            parse_junit_file_raw(self.dir / "absent.xml")

    def test_the_three_readers_differ_only_in_their_failure_contract(self):
        """Tolerant skips, strict and raw raise, raw keeps the document."""
        from traceability.junit_xml import parse_junit_file_raw

        good = _write(
            self.dir,
            '<testsuite name="S"><testcase classname="C" name="a()"/></testsuite>',
            name="TEST-good.xml",
        )
        bad = _write(self.dir, "<testsuite><testcase></testsuite>", name="TEST-bad.xml")
        self.assertEqual([r.name for r in parse_junit_file(good)], ["a()"])
        self.assertEqual([r.name for r in parse_junit_file_strict(good)], ["a()"])
        self.assertEqual(parse_junit_file_raw(good).get("name"), "S")
        self.assertEqual(parse_junit_file(bad), [])
        with self.assertRaises(ET.ParseError):
            parse_junit_file_strict(bad)
        with self.assertRaises(ET.ParseError):
            parse_junit_file_raw(bad)

    def test_a_nested_testsuite_is_read_recursively(self):
        """A suite may nest; the migrated gates used to walk the whole tree."""
        path = _write(
            self.dir,
            """
        <testsuites>
          <testsuite name="outer">
            <testcase classname="A" name="x"/>
            <testsuite name="inner"><testcase classname="B" name="y"/></testsuite>
          </testsuite>
        </testsuites>
        """,
        )
        self.assertEqual(sorted(r.name for r in parse_junit_file(path)), ["x", "y"])

    def test_document_order_survives_a_nested_suite_between_direct_cases(self):
        """A nested suite between two direct cases must not reorder them.

        ``maestro-qualify-flows.py`` judges the FIRST failing case, so the
        order of the results is part of the reader's contract, not a detail.
        """
        path = _write(
            self.dir,
            """
        <testsuite name="outer">
          <testcase name="first"/>
          <testsuite name="inner"><testcase name="second"/></testsuite>
          <testcase name="third"/>
        </testsuite>
        """,
        )
        self.assertEqual([r.name for r in parse_junit_file(path)], ["first", "second", "third"])

    def test_document_order_survives_several_levels_of_nesting(self):
        path = _write(
            self.dir,
            """
        <testsuites>
          <testsuite name="l1">
            <testcase name="a"/>
            <testsuite name="l2">
              <testcase name="b"/>
              <testsuite name="l3">
                <testcase name="c"/>
              </testsuite>
              <testcase name="d"/>
            </testsuite>
            <testcase name="e"/>
          </testsuite>
        </testsuites>
        """,
        )
        self.assertEqual([r.name for r in parse_junit_file(path)], ["a", "b", "c", "d", "e"])

    def test_a_testcase_under_an_arbitrary_wrapper_is_not_a_testcase(self):
        path = _write(
            self.dir,
            '<testsuite name="S"><wrapper>'
            '<testcase name="hidden"/></wrapper>'
            '<testcase name="visible"/></testsuite>',
        )
        self.assertEqual([r.name for r in parse_junit_file(path)], ["visible"])

    def test_every_testcase_is_returned_exactly_once(self):
        path = _write(
            self.dir,
            """
        <testsuite name="outer">
          <testcase name="first"/>
          <testsuite name="inner"><testcase name="second"/></testsuite>
          <testcase name="third"/>
        </testsuite>
        """,
        )
        names = [r.name for r in parse_junit_file(path)]
        self.assertEqual(len(names), len(set(names)), names)
        self.assertEqual(sorted(names), ["first", "second", "third"])

    def test_empty_suites_are_handled(self):
        path = _write(
            self.dir,
            '<testsuites><testsuite name="empty">'
            '<testsuite name="also-empty"/></testsuite>'
            '<testsuite name="with-one"><testcase name="a"/></testsuite>'
            "</testsuites>",
        )
        self.assertEqual([r.name for r in parse_junit_file(path)], ["a"])

    def test_file_and_text_readers_agree_on_nested_suites(self):
        document = """
        <testsuite name="outer">
          <testcase name="first" classname="A"/>
          <testsuite name="inner"><testcase name="second" classname="B"/></testsuite>
          <testcase name="third" classname="C"/>
        </testsuite>
        """
        from traceability.junit_xml import parse_junit_text

        path = _write(self.dir, document)
        self.assertEqual(parse_junit_file(path), parse_junit_text(document))

    def test_the_first_failing_case_is_the_first_in_document_order(self):
        """The reader is what maestro-qualify-flows.py asks for the first failure."""
        path = _write(
            self.dir,
            """
        <testsuite name="outer">
          <testcase name="passes"/>
          <testsuite name="inner">
            <testcase name="inner-fails"><failure message="inner"/></testcase>
          </testsuite>
          <testcase name="outer-fails"><failure message="outer"/></testcase>
        </testsuite>
        """,
        )
        failing = [r.name for r in parse_junit_file(path) if r.failed_like]
        self.assertEqual(failing, ["inner-fails", "outer-fails"])

    def test_an_unexpected_root_is_not_an_empty_report(self):
        """Valid XML that is not JUnit must be refused, not read as zero tests.

        The tolerant reader skips it (that is its contract), the strict one
        raises, and the raw one hands the document back unvalidated because
        its callers inspect the root tag themselves.
        """
        from traceability.junit_xml import parse_junit_file_raw

        path = _write(self.dir, "<report><testcase name='not junit'/></report>")
        self.assertEqual(parse_junit_file(path), [])
        with self.assertRaises(ET.ParseError):
            parse_junit_file_strict(path)
        self.assertEqual(parse_junit_file_raw(path).tag, "report")

    def test_the_in_memory_reader_matches_the_strict_file_reader(self):
        document = (
            '<testsuite name="S"><testcase classname="C" name="a()" time="1.5">'
            '<failure message="boom">trace</failure></testcase></testsuite>'
        )
        from traceability.junit_xml import parse_junit_text

        expected = parse_junit_file_strict(_write(self.dir, document))
        self.assertEqual(parse_junit_text(document), expected)
        with self.assertRaises(ET.ParseError):
            parse_junit_text("<testsuite><testcase></testsuite>")


if __name__ == "__main__":
    unittest.main()
