#!/usr/bin/env python3
"""Tests for sgate.gatekit.scenarios — the semantics of a migration, as data.

The generator turns a scenario file into a Kotlin test, and the Kotlin has to
be the kind of Kotlin this repository accepts: no line over the limit, no
class with more functions than detekt allows, and no code that a reader cannot
follow back to the sentence it came from.

The tests below pin the *shape* of the rendering rather than its exact text —
a generator whose output is checked by an exact-match test fails every time
the formatting is improved, and stops being read.
"""

import pathlib
import sys
import tempfile
import unittest

REPO = pathlib.Path(__file__).resolve().parent.parent.parent
sys.path.insert(0, str(REPO / "scripts" / "src"))

from sgate.gatekit.scenarios import (  # noqa: E402
    MAX_FUNCTIONS_PER_CLASS,
    _chunks,
    Expect,
    RowSeed,
    Scenario,
    ScenarioFile,
    ScenarioFormatError,
    SqlSeed,
    TaskSeed,
    kotlin_convention_findings,
    kotlin_escape,
    load_scenario_file,
    load_scenarios,
    render_scenario_test,
    scenario_file_problems,
    scenario_file_versions,
    sql_value,
)

SCENARIO_YAML = """
from: 31
to: 32
scenarios:
  - name: task_id is backfilled into target_id
    seed:
      - table: ai_proposal
        row:
          id: p1
          user_id: u1
          target_id: null
          created_at: 1
      - sql: "UPDATE ai_proposal SET task_id = 't-1' WHERE id = 'p1'"
      - task: t9
    expect:
      - sql: "SELECT target_id FROM ai_proposal WHERE id = 'p1'"
        equals: t-1
      - sql: "SELECT COUNT(*) FROM ai_proposal"
        equals: 2
"""


#: A scenario that is written to break the Kotlin it is rendered into.
HOSTILE_YAML = (
    "from: 31\n"
    "to: 32\n"
    "scenarios:\n"
    "  - name: 'task with \"quoted\" name and $dollar'\n"
    "    seed:\n"
    "      - task: 't\"1'\n"
    "        columns:\n"
    "          title: 'va\"lue'\n"
    "      - table: tasks\n"
    "        row:\n"
    "          title: a task\n"
    "    expect:\n"
    "      - sql: \"SELECT 'a $value' AS x\"\n"
    "        equals: \"line1\\nline2\\ttab\"\n"
)

#: The escapes Kotlin's string literal understands, and what they hold.
_KOTLIN_HOLDS = {
    "\\\\": "\\",
    '\\"': '"',
    "\\$": "$",
    "\\n": "\n",
    "\\r": "\r",
    "\\t": "\t",
    "\\b": "\b",
}


def _kotlin_string_literals(source: str) -> list[str]:
    """The string literals of a Kotlin source, as they are written.

    A literal that ends its line, or that is never closed, is not a literal —
    it is a broken file — and the scan says so rather than passing it.
    """
    literals: list[str] = []
    index = 0
    in_comment = False
    while index < len(source):
        if in_comment:
            end = source.find("*/", index)
            if end == -1:
                break
            index = end + 2
            in_comment = False
            continue
        pair = source[index : index + 2]
        if pair == "/*":
            in_comment = True
            index += 2
            continue
        if pair == "//":
            end = source.find("\n", index)
            if end == -1:
                break
            index = end + 1
            continue
        if source[index] != '"':
            index += 1
            continue
        index += 1
        start = index
        while index < len(source):
            char = source[index]
            if char == "\\":
                index += 2
                continue
            if char == '"':
                break
            if char == "\n":
                raise AssertionError("a Kotlin string literal ends its line")
            index += 1
        else:
            raise AssertionError("a Kotlin string literal is never closed")
        literals.append(source[start:index])
        index += 1
    return literals


def _unescape(text: str) -> str:
    """The text a Kotlin string literal holds."""
    pieces: list[str] = []
    index = 0
    while index < len(text):
        char = text[index]
        if char != "\\":
            pieces.append(char)
            index += 1
            continue
        index += 1
        code = text[index]
        if code == "u":
            pieces.append(chr(int(text[index + 1 : index + 5], 16)))
            index += 5
            continue
        pieces.append(_KOTLIN_HOLDS.get("\\" + code, "\\" + code))
        index += 1
    return "".join(pieces)


class SqlValueTest(unittest.TestCase):
    """A value written in YAML becomes the literal the database stores."""

    def test_a_string_is_quoted(self):
        self.assertEqual(sql_value("t-1"), "'t-1'")

    def test_a_quote_inside_a_string_is_doubled(self):
        self.assertEqual(sql_value("it's"), "'it''s'")

    def test_a_number_is_written_as_it_is(self):
        self.assertEqual(sql_value(7), "7")

    def test_a_boolean_is_one_or_zero(self):
        self.assertEqual(sql_value(True), "1")
        self.assertEqual(sql_value(False), "0")

    def test_null_is_null(self):
        self.assertEqual(sql_value(None), "NULL")

    def test_anything_else_is_refused(self):
        with self.assertRaises(ValueError):
            sql_value({"a": 1})


class NonFiniteNumberTest(unittest.TestCase):
    """A number that is not finite is not a value a column can hold.

    YAML writes three numbers SQLite cannot store — `.nan`, `.inf` and
    `-.inf`. They are numbers as far as the reader is concerned, so they
    would be planted as `VALUES (nan)` and the statement would fail at the
    database — a failure in the test run instead of a finding in the gate
    that reads the file.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, text: str) -> list[str]:
        self.path.write_text(text, encoding="utf-8")
        return scenario_file_problems(self.path)

    def _row_with(self, value: str) -> list[str]:
        return self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed:\n"
            f"      - table: tasks\n        row:\n          id: t1\n          sort_order: {value}\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )

    def _expect_with(self, value: str) -> list[str]:
        return self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            f"    expect:\n      - sql: \"SELECT 1\"\n        equals: {value}\n"
        )

    def test_a_nan_in_a_row_is_refused(self):
        problems = self._row_with(".nan")
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("scenario 'a claim'", problems[0])
        self.assertIn("not finite", problems[0])

    def test_an_infinity_in_a_row_is_refused(self):
        problems = self._row_with(".inf")
        self.assertTrue(problems)
        self.assertIn("not finite", problems[0])

    def test_a_negative_infinity_in_a_row_is_refused(self):
        problems = self._row_with("-.inf")
        self.assertTrue(problems)
        self.assertIn("not finite", problems[0])

    def test_a_nan_in_an_expectation_is_refused(self):
        problems = self._expect_with(".nan")
        self.assertTrue(problems)
        self.assertIn("scenario 'a claim'", problems[0])
        self.assertIn("not finite", problems[0])

    def test_an_infinity_in_an_expectation_is_refused(self):
        problems = self._expect_with(".inf")
        self.assertTrue(problems)
        self.assertIn("not finite", problems[0])

    def test_a_finite_number_is_still_a_value(self):
        problems = self._row_with("1.5")
        self.assertEqual(problems, [])
        loaded = load_scenario_file(self.path)
        self.assertEqual(loaded.scenarios[0].seed[0].values["sort_order"], 1.5)

    def test_a_whole_number_is_still_a_value(self):
        problems = self._row_with("-2")
        self.assertEqual(problems, [])

    def test_the_literal_of_a_number_that_is_not_finite_is_refused(self):
        with self.assertRaises(ValueError):
            sql_value(float("nan"))
        with self.assertRaises(ValueError):
            sql_value(float("inf"))


class OutOfRangeIntegerTest(unittest.TestCase):
    """An integer SQLite cannot store is not a value a column can hold.

    SQLite stores an integer in a signed 64-bit one. A number outside that
    range is read by the database as a real number, so the value the column
    keeps is not the value the file wrote — and the file was accepted as a
    value, so nothing said so until the test failed.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, lines: list[str]) -> list[str]:
        self.path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        return scenario_file_problems(self.path)

    def _row_with(self, value: str) -> list[str]:
        return self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed:",
                "      - table: tasks",
                "        row:",
                "          id: t1",
                f"          sort_order: {value}",
                "    expect:",
                "      - sql: 'SELECT 1'",
                "        equals: 1",
            ]
        )

    def _expect_with(self, value: str) -> list[str]:
        return self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed: []",
                "    expect:",
                "      - sql: 'SELECT 1'",
                f"        equals: {value}",
            ]
        )

    def test_an_integer_above_the_range_is_refused_in_a_row(self):
        problems = self._row_with("9223372036854775808")
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("scenario 'a claim'", problems[0])
        self.assertIn("cannot store", problems[0])

    def test_an_integer_below_the_range_is_refused_in_a_row(self):
        problems = self._row_with("-9223372036854775809")
        self.assertTrue(problems)
        self.assertIn("cannot store", problems[0])

    def test_an_integer_above_the_range_is_refused_in_an_expectation(self):
        problems = self._expect_with("9223372036854775808")
        self.assertTrue(problems)
        self.assertIn("cannot store", problems[0])

    def test_the_largest_integer_sqlite_stores_is_still_a_value(self):
        self.assertEqual(self._row_with("9223372036854775807"), [])

    def test_the_smallest_integer_sqlite_stores_is_still_a_value(self):
        self.assertEqual(self._row_with("-9223372036854775808"), [])

    def test_the_literal_of_an_integer_sqlite_cannot_store_is_refused(self):
        with self.assertRaises(ValueError):
            sql_value(2**63)
        with self.assertRaises(ValueError):
            sql_value(-(2**63) - 1)


class SqlIdentifierTest(unittest.TestCase):
    """The table and the columns of a row seed are names, not SQL.

    The generator writes them into its statement as they are, so a name that
    is not an identifier is a statement that says something else — and a file
    that means something else is a finding, not a test that fails at the
    database.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, lines: list[str]) -> list[str]:
        self.path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        return scenario_file_problems(self.path)

    def _row_with(self, table: str, column: str) -> list[str]:
        return self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed:",
                f"      - table: {table}",
                "        row:",
                f"          {column}: t1",
                "    expect:",
                "      - sql: 'SELECT 1'",
                "        equals: 1",
            ]
        )

    def test_a_table_with_a_space_in_its_name_is_refused(self):
        problems = self._row_with("my tasks", "id")
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("identifier", problems[0])

    def test_a_table_that_starts_with_a_digit_is_refused(self):
        problems = self._row_with("1tasks", "id")
        self.assertTrue(problems)
        self.assertIn("identifier", problems[0])

    def test_a_column_with_a_space_in_its_name_is_refused(self):
        problems = self._row_with("tasks", "my id")
        self.assertTrue(problems)
        self.assertIn("identifier", problems[0])

    def test_a_column_that_carries_a_quote_is_refused(self):
        problems = self._row_with("tasks", 'id"; DROP TABLE tasks; --')
        self.assertTrue(problems)
        self.assertIn("identifier", problems[0])

    def test_a_name_that_is_an_identifier_is_still_a_name(self):
        self.assertEqual(self._row_with("tasks", "created_at"), [])

    def _task_with(self, column: str) -> list[str]:
        return self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed:",
                "      - task: t1",
                "        columns:",
                f"          {column}: a value",
                "    expect:",
                "      - sql: 'SELECT 1'",
                "        equals: 1",
            ]
        )

    def test_a_task_column_with_a_space_in_its_name_is_refused(self):
        problems = self._task_with("my id")
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("identifier", problems[0])

    def test_a_task_column_that_carries_a_quote_is_refused(self):
        problems = self._task_with('id"; DROP TABLE tasks; --')
        self.assertTrue(problems)
        self.assertIn("identifier", problems[0])

    def test_a_task_column_that_is_an_identifier_is_still_a_name(self):
        self.assertEqual(self._task_with("created_at"), [])


class NulInAStringTest(unittest.TestCase):
    """A string that carries a NUL is not a value SQLite can read.

    SQLite reads a statement as text, and a NUL ends the text it reads: a
    value that carries one is a statement the database cannot prepare, so the
    scenario file is a file the gate can refuse where it is read.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, lines: list[str]) -> list[str]:
        self.path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        return scenario_file_problems(self.path)

    def _row_with(self, value: str) -> list[str]:
        return self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed:",
                "      - table: tasks",
                "        row:",
                "          id: t1",
                f'          title: "{value}"',
                "    expect:",
                "      - sql: 'SELECT 1'",
                "        equals: 1",
            ]
        )

    def test_a_value_that_carries_a_nul_is_refused(self):
        problems = self._row_with("hello\\0world")
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("scenario 'a claim'", problems[0])
        self.assertIn("NUL", problems[0])

    def test_an_expectation_that_carries_a_nul_is_refused(self):
        problems = self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed: []",
                "    expect:",
                "      - sql: 'SELECT 1'",
                '        equals: "hello\\0world"',
            ]
        )
        self.assertTrue(problems)
        self.assertIn("NUL", problems[0])

    def test_a_statement_that_carries_a_nul_is_refused(self):
        problems = self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed:",
                '      - sql: "INSERT INTO tasks (id) VALUES (''t1'')\\0"',
                "    expect:",
                "      - sql: 'SELECT 1'",
                "        equals: 1",
            ]
        )
        self.assertTrue(problems)
        self.assertIn("NUL", problems[0])

    def test_a_query_that_carries_a_nul_is_refused(self):
        problems = self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed: []",
                "    expect:",
                '      - sql: "SELECT ''a''\\0"',
                "        equals: 1",
            ]
        )
        self.assertTrue(problems)
        self.assertIn("NUL", problems[0])

    def test_a_string_without_a_nul_is_still_a_value(self):
        self.assertEqual(self._row_with("hello world"), [])

    def test_a_task_id_that_carries_a_nul_is_refused(self):
        problems = self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed:",
                '      - task: "t\\0x"',
                "    expect:",
                "      - sql: 'SELECT 1'",
                "        equals: 1",
            ]
        )
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("NUL", problems[0])

    def test_a_task_column_value_that_carries_a_nul_is_refused(self):
        problems = self._write(
            [
                "from: 31",
                "to: 32",
                "scenarios:",
                "  - name: a claim",
                "    seed:",
                "      - task: t1",
                "        columns:",
                '          title: "hello\\0world"',
                "    expect:",
                "      - sql: 'SELECT 1'",
                "        equals: 1",
            ]
        )
        self.assertTrue(problems)
        self.assertIn("NUL", problems[0])

    def test_the_literal_of_a_string_that_carries_a_nul_is_refused(self):
        with self.assertRaises(ValueError):
            sql_value("hello\x00world")


class LoadTest(unittest.TestCase):
    """The scenario file is read as it is written."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"
        self.path.write_text(SCENARIO_YAML, encoding="utf-8")

    def tearDown(self):
        self._tmp.cleanup()

    def test_the_versions_are_read(self):
        loaded = load_scenario_file(self.path)
        self.assertEqual(loaded.from_version, 31)
        self.assertEqual(loaded.to_version, 32)

    def test_the_scenario_is_read(self):
        loaded = load_scenario_file(self.path)
        self.assertEqual(len(loaded.scenarios), 1)
        self.assertEqual(
            loaded.scenarios[0].name, "task_id is backfilled into target_id"
        )

    def test_the_three_kinds_of_seed_are_read(self):
        loaded = load_scenario_file(self.path)
        kinds = [type(seed) for seed in loaded.scenarios[0].seed]
        self.assertEqual(kinds, [RowSeed, SqlSeed, TaskSeed])

    def test_the_expectations_are_read(self):
        loaded = load_scenario_file(self.path)
        expect = loaded.scenarios[0].expect
        self.assertEqual([e.sql for e in expect][0], "SELECT target_id FROM ai_proposal WHERE id = 'p1'")
        self.assertEqual([e.equals for e in expect], ["t-1", "2"])

    def test_a_missing_directory_yields_no_scenarios(self):
        self.assertEqual(load_scenarios(self.root / "absent"), [])


class FormatTest(unittest.TestCase):
    """A scenario file that exists is not yet a scenario.

    The rules the file's existence cannot enforce: it must say which step it
    is about, it must hold a scenario, and every scenario must check
    something. A file that breaks them satisfies every rule about existence
    and proves nothing about the migration it was written for.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, text: str) -> list[str]:
        self.path.write_text(text, encoding="utf-8")
        return scenario_file_problems(self.path)

    def test_a_well_formed_file_has_no_problems(self):
        self.path.write_text(SCENARIO_YAML, encoding="utf-8")
        self.assertEqual(scenario_file_problems(self.path), [])

    def test_a_file_with_no_scenarios_is_refused(self):
        problems = self._write("from: 31\nto: 32\nscenarios: []\n")
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("at least one scenario", problems[0])

    def test_a_scenario_without_an_expectation_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
        )
        self.assertTrue(problems)
        self.assertIn("a claim", problems[0])
        self.assertIn("at least one expectation", problems[0])

    def test_a_scenario_without_a_name_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("must have a name", problems[0])

    def test_a_file_named_after_another_step_is_refused(self):
        problems = self._write(
            "from: 30\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])

    def test_a_step_that_goes_nowhere_is_refused(self):
        problems = self._write(
            "from: 32\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("must be greater than", problems[0])

    def test_loading_a_file_that_says_nothing_raises(self):
        self.path.write_text("from: 31\nto: 32\nscenarios: []\n", encoding="utf-8")
        with self.assertRaises(ScenarioFormatError):
            load_scenario_file(self.path)

    def test_the_versions_a_file_claims_are_read(self):
        self.path.write_text(SCENARIO_YAML, encoding="utf-8")
        self.assertEqual(scenario_file_versions(self.path), (31, 32))

    def test_a_file_that_claims_no_versions_has_none(self):
        self.path.write_text("scenarios: []\n", encoding="utf-8")
        self.assertIsNone(scenario_file_versions(self.path))


class EntryFormatTest(unittest.TestCase):
    """A scenario that is written wrong is read as something else.

    The rules above ask whether the file says anything. These ask whether what
    it says can be read: a seed that is a string instead of a list, an entry
    that is two kinds of planting at once, a query that is a number — each of
    them either plants nothing or plants something the author did not write.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, text: str) -> list[str]:
        self.path.write_text(text, encoding="utf-8")
        return scenario_file_problems(self.path)

    def _scenario(self, body: str) -> list[str]:
        return self._write("from: 31\nto: 32\nscenarios:\n  - name: a claim\n" + body)

    def test_a_seed_that_is_not_a_list_is_refused(self):
        problems = self._scenario(
            "    seed: a statement\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("the seed must be a list", problems[0])

    def test_a_seed_entry_of_two_kinds_is_refused(self):
        problems = self._scenario(
            "    seed:\n"
            "      - sql: \"INSERT INTO tasks (id) VALUES ('t1')\"\n"
            "        table: tasks\n        row:\n          id: t1\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("exactly one of", problems[0])

    def test_a_seed_entry_of_no_kind_is_refused(self):
        problems = self._scenario(
            "    seed:\n      - note: something\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("must be one of", problems[0])

    def test_a_row_without_a_table_is_refused(self):
        problems = self._scenario(
            "    seed:\n      - row:\n          id: t1\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("the table it plants a row into", problems[0])

    def test_a_row_with_no_values_is_refused(self):
        problems = self._scenario(
            "    seed:\n      - table: tasks\n        row: {}\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("non-empty mapping", problems[0])

    def test_a_row_with_a_value_that_is_not_a_scalar_is_refused(self):
        problems = self._scenario(
            "    seed:\n      - table: tasks\n        row:\n          id:\n"
            "            nested: 1\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("must be values a column can hold", problems[0])

    def test_a_task_without_an_id_is_refused(self):
        problems = self._scenario(
            "    seed:\n      - task:\n          columns:\n            title: a task\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("needs a string 'id'", problems[0])

    def test_a_task_with_columns_that_are_not_text_is_refused(self):
        problems = self._scenario(
            "    seed:\n      - task: t1\n        columns:\n          title: 7\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("column names to text", problems[0])

    def test_a_statement_that_is_not_a_string_is_refused(self):
        problems = self._scenario(
            "    seed:\n      - sql: 7\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("non-empty string", problems[0])

    def test_a_query_that_is_not_a_string_is_refused(self):
        problems = self._scenario(
            "    seed: []\n"
            "    expect:\n      - sql: 7\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("query of an expectation must be a non-empty string", problems[0])

    def test_a_value_that_is_not_a_scalar_is_refused(self):
        problems = self._scenario(
            "    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals:\n          a: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("must be a value a column can hold", problems[0])

    def test_an_expectation_with_an_unknown_key_is_refused(self):
        problems = self._scenario(
            "    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n        note: hmm\n"
        )
        self.assertTrue(problems)
        self.assertIn("must not carry note", problems[0])

    def test_a_scenario_with_an_unknown_key_is_refused(self):
        problems = self._scenario(
            "    seed: []\n    note: hmm\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("must not carry note", problems[0])

    def test_a_file_with_an_unknown_key_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
            "note: hmm\n"
        )
        self.assertTrue(problems)
        self.assertIn("must not carry note", problems[0])

    def test_a_task_written_as_a_mapping_is_read(self):
        self.path.write_text(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n"
            "    seed:\n      - task:\n          id: t1\n          columns:\n"
            "            title: a task\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n",
            encoding="utf-8",
        )
        self.assertEqual(scenario_file_problems(self.path), [])
        loaded = load_scenario_file(self.path)
        self.assertEqual(loaded.scenarios[0].seed[0], TaskSeed(id="t1", columns={"title": "a task"}))


class DuplicateKeyTest(unittest.TestCase):
    """A mapping that says the same key twice has no single meaning.

    PyYAML keeps the last value and says nothing about it, so a file that
    writes `from: 31` and `from: 32` reads as `from: 32` — and the scenario
    it describes is not the one the file says. The file is refused instead,
    at every level it can happen.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, text: str) -> list[str]:
        self.path.write_text(text, encoding="utf-8")
        return scenario_file_problems(self.path)

    def test_a_key_written_twice_at_the_top_of_the_file_is_refused(self):
        problems = self._write(
            "from: 31\nfrom: 32\nto: 33\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("'from' is written twice", problems[0])

    def test_a_key_written_twice_in_a_scenario_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    name: another claim\n"
            "    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("'name' is written twice", problems[0])
        self.assertIn("in the scenario 'a claim'", problems[0])

    def test_a_key_written_twice_in_a_seed_entry_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed:\n"
            "      - table: tasks\n        table: notes\n        row:\n          id: t1\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("'table' is written twice", problems[0])

    def test_a_column_written_twice_in_a_row_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed:\n"
            "      - table: tasks\n        row:\n          id: t1\n          id: t2\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("'id' is written twice", problems[0])

    def test_a_key_written_twice_in_an_expectation_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        sql: \"SELECT 2\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("'sql' is written twice", problems[0])

    def test_a_file_that_says_a_key_once_is_accepted(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertEqual(problems, [])
        self.assertEqual(load_scenario_file(self.path).from_version, 31)


class SeedShapeTest(unittest.TestCase):
    """The shape of a seed, where the loader and the format must agree.

    The loader reads a seed as a list of entries and each entry as one of
    three things. Anything the loader cannot read — a seed that is not a list,
    a column whose name is not a string, a task that says its columns twice —
    is a file the validator refuses, with a message that names the file and
    the scenario, rather than an exception out of the generator.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, text: str) -> list[str]:
        self.path.write_text(text, encoding="utf-8")
        return scenario_file_problems(self.path)

    def test_a_column_whose_name_is_not_a_string_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n"
            "    seed:\n      - table: tasks\n        row:\n          123: a value\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("must be named", problems[0])

    def test_a_column_with_an_empty_name_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n"
            "    seed:\n      - table: tasks\n        row:\n          '': a value\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("must be named", problems[0])

    def test_a_task_that_says_its_columns_twice_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n"
            "    seed:\n      - task:\n          id: t1\n"
            "          columns:\n            title: a task\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertEqual(problems, [])
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n"
            "    seed:\n      - task:\n          id: t1\n"
            "          columns:\n            title: a task\n"
            "        columns:\n          title: another task\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("carries its columns inside the mapping", problems[0])

    def test_a_seed_that_is_null_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed:\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("the seed must be a list", problems[0])

    def test_a_scenario_that_plants_nothing_may_leave_the_seed_out(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertEqual(problems, [])
        loaded = load_scenario_file(self.path)
        self.assertEqual(loaded.scenarios[0].seed, ())

    def test_an_empty_seed_is_a_seed_of_nothing(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertEqual(problems, [])
        loaded = load_scenario_file(self.path)
        self.assertEqual(loaded.scenarios[0].seed, ())


class UnhashableKeyTest(unittest.TestCase):
    """A key that cannot be looked up is not a key.

    A mapping is indexed by its keys, so a list or a mapping written where a
    key belongs cannot be the key of anything. PyYAML's loader raises a
    `TypeError` for it, and a `TypeError` out of the loader is a traceback
    where a gate violation belongs — the file is refused where it is read,
    with a message that names the file and the entry it is about.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, text: str) -> list[str]:
        self.path.write_text(text, encoding="utf-8")
        return scenario_file_problems(self.path)

    def test_a_sequence_written_as_a_key_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed:\n"
            "      - table: tasks\n        row:\n          ? [a, b]\n          : value\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("cannot be used as a key", problems[0])
        self.assertIn("in the scenario 'a claim'", problems[0])

    def test_a_sequence_written_as_a_key_of_the_file_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
            "? [a, b]\n: value\n"
        )
        self.assertTrue(problems)
        self.assertIn("cannot be used as a key", problems[0])
        self.assertNotIn("in the scenario", problems[0])

    def test_loading_such_a_file_raises_a_format_error_and_not_a_type_error(self):
        self.path.write_text(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed:\n"
            "      - table: tasks\n        row:\n          ? [a, b]\n          : value\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n",
            encoding="utf-8",
        )
        with self.assertRaises(ScenarioFormatError):
            load_scenario_file(self.path)


class UnnamedKeyTest(unittest.TestCase):
    """A key that is not a string is not a name.

    YAML lets a mapping be keyed by a number as well as by a string, and the
    reader then compares those keys with the names the format is written in:
    a number and a string cannot be compared, and the comparison raises a
    `TypeError` where a gate violation belongs. The key is refused where it
    is read, with a message that names the file and the entry it is about.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, text: str) -> list[str]:
        self.path.write_text(text, encoding="utf-8")
        return scenario_file_problems(self.path)

    def test_a_number_written_as_a_key_of_the_file_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n7: unexpected\n"
        )
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("must be names", problems[0])

    def test_a_number_written_as_a_key_of_a_scenario_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n    7: unexpected\n"
        )
        self.assertTrue(problems)
        self.assertIn("scenario 'a claim'", problems[0])
        self.assertIn("must be names", problems[0])

    def test_a_number_written_as_a_key_of_an_expectation_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n        7: unexpected\n"
        )
        self.assertTrue(problems)
        self.assertIn("in an expectation", problems[0])
        self.assertIn("must be names", problems[0])

    def test_a_number_written_as_a_key_of_a_seed_entry_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed:\n"
            "      - sql: \"SELECT 1\"\n        7: unexpected\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("in a seed entry", problems[0])
        self.assertIn("must be names", problems[0])

    def test_a_number_written_as_a_key_of_a_task_is_refused(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed:\n"
            "      - task:\n          id: t1\n          7: unexpected\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n"
        )
        self.assertTrue(problems)
        self.assertIn("in a 'task' seed entry", problems[0])
        self.assertIn("must be names", problems[0])

    def test_a_number_and_a_name_written_as_keys_do_not_crash_the_reader(self):
        problems = self._write(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n7: unexpected\n"
            "surprise: unexpected\n"
        )
        self.assertTrue(problems)
        self.assertTrue(any("must be names" in problem for problem in problems))
        self.assertTrue(any("surprise" in problem for problem in problems))

    def test_loading_such_a_file_raises_a_format_error_and_not_a_type_error(self):
        self.path.write_text(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n"
            "    expect:\n      - sql: \"SELECT 1\"\n        equals: 1\n7: unexpected\n",
            encoding="utf-8",
        )
        with self.assertRaises(ScenarioFormatError):
            load_scenario_file(self.path)


class UnreadableFileTest(unittest.TestCase):
    """A file that cannot be read is refused with a message.

    A scenario file is read as UTF-8, and a file that is not UTF-8 raises a
    `UnicodeDecodeError` out of the reader — a traceback where a gate
    violation belongs. The same goes for a file that cannot be opened at all.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def test_a_file_that_is_not_utf8_is_refused_with_a_message(self):
        self.path.write_bytes(b"from: 31\nto: 32\nname: \xff\xfe\n")
        problems = scenario_file_problems(self.path)
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("not UTF-8", problems[0])

    def test_a_file_that_cannot_be_opened_is_refused_with_a_message(self):
        problems = scenario_file_problems(self.root / "absent.yaml")
        self.assertTrue(problems)
        self.assertIn("absent.yaml", problems[0])
        self.assertIn("cannot be read", problems[0])

    def test_loading_such_a_file_raises_a_format_error_and_not_an_os_error(self):
        self.path.write_bytes(b"from: 31\nto: 32\nname: \xff\xfe\n")
        with self.assertRaises(ScenarioFormatError):
            load_scenario_file(self.path)


class ImpossibleDateTest(unittest.TestCase):
    """A date that does not exist is refused with a message.

    PyYAML reads an unquoted date as a date, and building that date is the
    reader's own work: `2026-02-30` is a day that does not exist, and the
    builder answers with a `ValueError` rather than with a YAML error — a
    traceback where a gate violation belongs.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, date: str) -> None:
        self.path.write_text(
            "from: 31\nto: 32\nscenarios:\n"
            "  - name: a scenario\n"
            "    seed:\n"
            "      - table: tasks\n"
            "        row:\n"
            f"          created_at: {date}\n"
            "    expect:\n"
            "      - sql: \"SELECT 1\"\n"
            "        equals: 1\n",
        )

    def test_a_date_that_does_not_exist_is_refused_with_a_message(self):
        self._write("2026-02-30")
        problems = scenario_file_problems(self.path)
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("cannot be read", problems[0])

    def test_loading_such_a_file_raises_a_format_error_and_not_a_value_error(self):
        self._write("2026-02-30")
        with self.assertRaises(ScenarioFormatError):
            load_scenario_file(self.path)

    def test_a_date_that_exists_is_refused_as_a_value_a_column_cannot_hold(self):
        self._write("2026-02-28")
        problems = scenario_file_problems(self.path)
        self.assertTrue(problems)
        self.assertIn("values of the columns created_at", problems[0])


class DeeplyNestedFileTest(unittest.TestCase):
    """A file that nests deeper than the reader can follow is refused with a message.

    PyYAML answers a file nested thousands of levels deep with a
    `RecursionError`, and a `RecursionError` is not a `YAMLError` — so it used
    to leave the reader as a traceback where a gate violation belongs.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def test_a_file_that_nests_too_deeply_is_refused_with_a_message(self):
        self.path.write_text("[" * 2000 + "0" + "]" * 2000)
        problems = scenario_file_problems(self.path)
        self.assertTrue(problems)
        self.assertIn("31-to-32.yaml", problems[0])
        self.assertIn("too deeply", problems[0])

    def test_loading_such_a_file_raises_a_format_error_and_not_a_recursion_error(self):
        self.path.write_text("[" * 2000 + "0" + "]" * 2000)
        with self.assertRaises(ScenarioFormatError):
            load_scenario_file(self.path)


class KotlinLiteralTest(unittest.TestCase):
    """Every string the generator writes is a Kotlin string literal.

    A scenario is data, and the data is written into a Kotlin file. A quote in
    a scenario's name, a dollar sign, a newline — each of them ends or
    changes the literal it lands in, and the file the JVM tier compiles is
    then not the file the generator wrote.
    """

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.path = self.root / "31-to-32.yaml"

    def tearDown(self):
        self._tmp.cleanup()

    def test_a_quote_is_escaped(self):
        self.assertEqual(kotlin_escape('a "quoted" name'), 'a \\"quoted\\" name')

    def test_a_backslash_is_escaped(self):
        self.assertEqual(kotlin_escape("a \\ backslash"), "a \\\\ backslash")

    def test_a_dollar_is_escaped(self):
        self.assertEqual(kotlin_escape("a $name"), "a \\$name")

    def test_a_newline_is_escaped(self):
        self.assertEqual(kotlin_escape("one\ntwo"), "one\\ntwo")

    def test_a_carriage_return_is_escaped(self):
        self.assertEqual(kotlin_escape("one\rtwo"), "one\\rtwo")

    def test_a_tab_is_escaped(self):
        self.assertEqual(kotlin_escape("one\ttwo"), "one\\ttwo")

    def test_a_backspace_is_escaped(self):
        self.assertEqual(kotlin_escape("one\btwo"), "one\\btwo")

    def test_a_control_character_kotlin_does_not_name_is_escaped(self):
        self.assertEqual(kotlin_escape("one\x01two"), "one\\u0001two")

    def test_a_hostile_scenario_generates_valid_kotlin(self):
        self.path.write_text(HOSTILE_YAML, encoding="utf-8")
        self.assertEqual(scenario_file_problems(self.path), [])
        rendered = render_scenario_test([load_scenario_file(self.path)])

        # Every literal in the generated file is closed on the line it starts
        # on, and holds the text it was given.
        literals = _kotlin_string_literals(rendered)
        held = [_unescape(literal) for literal in literals]
        self.assertIn('task with "quoted" name and $dollar', held)
        self.assertIn('t"1', held)
        self.assertIn('va"lue', held)
        self.assertIn("SELECT 'a $value' AS x", held)
        self.assertIn("line1\nline2\ttab", held)

    def test_the_generated_file_holds_the_escaped_forms(self):
        self.path.write_text(HOSTILE_YAML, encoding="utf-8")
        rendered = render_scenario_test([load_scenario_file(self.path)])
        self.assertIn('name = "task with \\"quoted\\" name and \\$dollar"', rendered)
        self.assertIn('id = "t\\"1"', rendered)
        self.assertIn('"title" to "va\\"lue"', rendered)
        self.assertIn('sql = "SELECT \'a \\$value\' AS x"', rendered)
        self.assertIn('equals = "line1\\nline2\\ttab"', rendered)

    def test_a_hostile_column_name_is_escaped_even_though_the_gate_refuses_it(self):
        # The gate refuses a column name that is not an identifier, so a file
        # can no longer carry one — but the generator is still handed it here,
        # and a literal it does not escape would end the string it is in.
        scenario_file = ScenarioFile(
            from_version=31,
            to_version=32,
            scenarios=(
                Scenario(
                    name="a claim",
                    seed=(TaskSeed(id='t"1', columns={'col"umn': 'va"lue'}),),
                    expect=(Expect(sql="SELECT 1", equals="1"),),
                ),
            ),
        )
        rendered = render_scenario_test([scenario_file])
        self.assertIn('"col\\"umn" to "va\\"lue"', rendered)


class RenderTest(unittest.TestCase):
    """The rendering is Kotlin this repository accepts."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        (self.root / "31-to-32.yaml").write_text(SCENARIO_YAML, encoding="utf-8")
        self.files = load_scenarios(self.root)
        self.rendered = render_scenario_test(self.files)

    def tearDown(self):
        self._tmp.cleanup()

    def test_the_output_follows_the_conventions_detekt_enforces(self):
        self.assertEqual(kotlin_convention_findings(self.rendered), [])

    def test_the_output_is_a_parameterized_test(self):
        """One test function for every scenario — detekt allows sixteen per class."""
        self.assertEqual(self.rendered.count("@ParameterizedTest"), 1)
        self.assertLessEqual(
            self.rendered.count("fun "),
            MAX_FUNCTIONS_PER_CLASS,
            "the generated class must stay under detekt's function limit",
        )

    def test_the_scenario_reaches_the_output(self):
        self.assertIn("task_id is backfilled into target_id", self.rendered)
        self.assertIn("INSERT INTO ai_proposal", self.rendered)
        self.assertIn("UPDATE ai_proposal SET task_id", self.rendered)

    def test_the_expectation_reaches_the_output(self):
        self.assertIn("SELECT target_id FROM ai_proposal WHERE id = 'p1'", self.rendered)
        self.assertIn('equals = "t-1"', self.rendered)

    def test_a_task_row_is_planted_by_the_fixture(self):
        self.assertIn("MigrationSeed.LegacyTask(", self.rendered)
        self.assertIn('id = "t9"', self.rendered)

    def test_the_rendering_is_a_pure_function_of_the_scenarios(self):
        self.assertEqual(self.rendered, render_scenario_test(self.files))

    def test_a_long_statement_is_wrapped(self):
        """A row of ten columns is one long line, and the limit is 120."""
        long_row = RowSeed(
            table="t",
            values={f"column_number_{index}": f"value-{index}" for index in range(20)},
        )
        rendered = render_scenario_test(
            [
                ScenarioFile(
                    from_version=1,
                    to_version=2,
                    scenarios=(
                        Scenario(
                            name="a long row",
                            seed=(long_row,),
                            expect=(Expect(sql="SELECT 1", equals="1"),),
                        ),
                    ),
                )
            ]
        )
        self.assertEqual(kotlin_convention_findings(rendered), [])
        self.assertGreater(len(rendered.split("\n")), 10)

    def test_a_long_expectation_is_wrapped(self):
        """A query longer than the limit continues the string, not the name."""
        long_expect = Expect(
            sql="SELECT COUNT(*) FROM sqlite_master WHERE name = '" + " ".join("i" * 20 for _ in range(6)) + "'",
            equals="1",
        )
        rendered = render_scenario_test(
            [
                ScenarioFile(
                    from_version=1,
                    to_version=2,
                    scenarios=(
                        Scenario(
                            name="a long query",
                            seed=(),
                            expect=(long_expect,),
                        ),
                    ),
                )
            ]
        )
        self.assertEqual(kotlin_convention_findings(rendered), [])
        self.assertEqual(rendered.count("sql = "), 1, "the name belongs to the first piece only")

    def test_the_pieces_of_a_wrapped_statement_are_the_statement(self):
        """The pieces of a wrapped statement are put back together as they were.

        The generator cuts a long statement into pieces and the language joins
        them, so the space that stood between two pieces has to stay in the
        text. A piece that ends where the next one begins without it makes the
        two words one — and a statement that plants a row whose title lost its
        space plants a different row than the scenario says.
        """
        statement = (
            "INSERT INTO notes (id, user_id, title, is_folder, word_count, char_count, "
            "created_at, updated_at, server_version, sync_status) VALUES "
            "('n1', 'u1', 'A note about the kangaroo', 0, 5, 27, 1000, 1000, 0, 'LOCAL_ONLY')"
        )
        pieces = _chunks(statement, 40)
        self.assertGreater(len(pieces), 1, "the statement must be cut to be tested at all")
        self.assertEqual("".join(pieces), statement)

    def test_a_wrapped_row_keeps_the_words_of_its_value(self):
        """A value cut in two is still the value, words and all.

        The scenario above is the one that found it: a title that was cut
        between two words became one word, and the search that was to find the
        note found nothing.
        """
        rendered = render_scenario_test(
            [
                ScenarioFile(
                    from_version=42,
                    to_version=43,
                    scenarios=(
                        Scenario(
                            name="the index over the notes is filled",
                            seed=(
                                SqlSeed(
                                    "INSERT INTO notes (id, user_id, title, is_folder, word_count, "
                                    "char_count, created_at, updated_at, server_version, sync_status) "
                                    "VALUES ('n1', 'u1', 'A note about the kangaroo', 0, 5, 27, 1000, "
                                    "1000, 0, 'LOCAL_ONLY')"
                                ),
                            ),
                            expect=(Expect(sql="SELECT 1", equals="1"),),
                        ),
                    ),
                )
            ]
        )
        self.assertIn("'A note about the ", rendered)
        self.assertIn("kangaroo", rendered)
        self.assertEqual(kotlin_convention_findings(rendered), [])

    def test_no_scenarios_render_an_empty_list(self):
        rendered = render_scenario_test([])
        self.assertEqual(kotlin_convention_findings(rendered), [])
        self.assertIn("listOf(", rendered)


if __name__ == "__main__":
    unittest.main()
