"""sgate.gatekit.scenarios — the semantics of a migration, as data.

The round-trip test proves the *schema*: a database of version N survives the
chain and lands on the head schema. It says nothing about the *meaning* of a
step — that `notes.task_id` is filled from the links, that `ai_proposal.task_id`
is backfilled into `target_id` before the column is dropped, that a row that
cannot satisfy a NOT NULL constraint is deleted rather than kept.

That meaning was checked by hand-written SQL, one test class per migration.
Each of those classes carried its own copy of the fixture, its own copy of the
"open the file, run the chain, read it back" dance, and a wall of SQL in which
the *setup* and the *claim* looked the same. A reader could not tell which
lines were the arrangement and which were the point.

So the meaning is written down as data — rows to plant, queries to run, values
to expect — and the test is generated from it. The scenario file is the
sentence; the generated test is the sentence, checked.

## The format

```yaml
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
      - sql: "UPDATE ai_proposal SET task_id = 't-1' WHERE id = 'p1'"
    expect:
      - sql: "SELECT target_id FROM ai_proposal WHERE id = 'p1'"
        equals: t-1
```

A `seed` entry is a row to insert (`table` + `row`), a task row (`task`), or a
statement to run (`sql`). An `expect` entry is a query and the value its first
column must hold afterwards.

A task's columns are written in one place only. A task written as an id takes
its columns beside it (`task: t3` and `columns:`), and a task written as a
mapping takes them inside the mapping (`task: {id: t3, columns: {}}`) — never
both, because a file that says both says one thing and means another.

A scenario that plants nothing may leave the `seed` out, or write
`seed: []`. A `seed:` with nothing after it is a mistake rather than a way of
saying "nothing", and the validator says so.

## What the format must say

A scenario file that exists is not a scenario. The rules are:

- the file is named after the step it was written for — `37-to-38.yaml` says
  `from: 37` and `to: 38`, and a file whose name disagrees with its own
  versions is a file nobody can find the step in;
- `to` is greater than `from` — a step that goes nowhere is not a step;
- the file holds at least one scenario;
- every scenario holds at least one expectation — a scenario that checks
  nothing proves nothing, and a scenario with no rows to check is the same
  claim with more words in it.

The entries themselves are checked as well, because a seed that is written
wrong is read as something else, or as nothing at all:

- a `seed` is a list, and every entry in it is exactly one of `sql`, `task`
  or `row` — an entry that is two of them is ambiguous, and an entry that is
  none of them plants nothing;
- a `sql` entry carries a statement, a `task` entry carries an id (and
  optionally the columns that are the point of the row), and a `row` entry
  carries the table it plants into and the values it plants;
- an `expect` entry carries a query, as a string, and the value the query must
  return, as a scalar — a number a column can hold, so a finite one: YAML
  writes `.nan` and `.inf`, and neither is a value SQLite can store;
- a key is a value the mapping can be looked up by — a list written where a key
  belongs is not a key, and it is named by a string — a number written where a
  field's name belongs is not a name, and the file is refused where it is read.

Every string in the file reaches the generated Kotlin as a string literal, so
every string is escaped for one: a quote, a backslash, a dollar sign and the
control characters are written as the language writes them. A scenario whose
name holds a quote is a scenario whose name is shown in the test report — not
one that breaks the file the report is about.

The rules are checked where the file is read, and every message names the
file and the scenario it is about.

## What the format deliberately cannot say

The version pair does not limit the run. Room applies the whole chain from the
fixture's version, so a scenario written for 31 → 32 is checked against the head
schema, not against 32. `from` and `to` are the *provenance* of the scenario —
which step it was written for — and the test name says so. What the pair must do
is agree with the file's name and with a step of the chain; that is the gate's
job (`scripts/check-room-schema-integrity.py`), not the runner's.

ADR `docs/decisions/2026-10-22-the-gate-suite-runs-this-checkout.md`.
"""

from __future__ import annotations

import math
import re
from dataclasses import dataclass, field
from pathlib import Path

import yaml

#: The line length detekt enforces (`MaximumLineLength`).
MAX_LINE_LENGTH = 120

#: The number of functions detekt allows in one class (`TooManyFunctions`).
MAX_FUNCTIONS_PER_CLASS = 16

#: The range SQLite stores an integer in — a signed 64-bit integer. A number
#: outside it is a number the database cannot hold as an integer: SQLite reads
#: it as a real one, and the value the column keeps is not the value the file
#: wrote.
SQLITE_INTEGER_MIN = -(2**63)
SQLITE_INTEGER_MAX = 2**63 - 1

#: The name a scenario file carries: the step it was written for.
FILE_NAME_PATTERN = re.compile(r"^(\d+)-to-(\d+)\.yaml$")

#: A name SQLite reads as one identifier. The generator writes the table and
#: the column names of a row seed into its statement as they are, so a name
#: that is not an identifier is a statement that says something else.
SQL_IDENTIFIER = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")

#: The ways a scenario may plant something. A seed entry is exactly one of them.
SEED_VARIANTS = ("sql", "task", "row")

#: The keys a scenario may carry.
SCENARIO_KEYS = ("name", "seed", "expect")

#: The keys a scenario file may carry.
FILE_KEYS = ("from", "to", "scenarios")

#: The characters Kotlin's string literal escapes, and what it writes for them.
KOTLIN_ESCAPES = {
    "\\": "\\\\",
    '"': '\\"',
    "$": "\\$",
    "\n": "\\n",
    "\r": "\\r",
    "\t": "\\t",
    "\b": "\\b",
}

#: The line a scenario's name is written on — the context a message can name.
SCENARIO_LINE = re.compile(r"^\s*-\s+name:\s*(.+?)\s*$")


class DuplicateKeyError(yaml.MarkedYAMLError):
    """The same key written twice in one mapping.

    PyYAML keeps the last value and says nothing about it, so a file that
    writes `from: 31` and `from: 32` reads as `from: 32` — and the scenario
    the file then describes is not the one it says. A file that says the same
    thing twice has no single meaning, so it is refused where it is read.
    """

    def __init__(self, key: object, mark: yaml.Mark) -> None:
        self.key = key
        self.mark = mark
        super().__init__(f"the key {key!r} is written twice")


class UnhashableKeyError(yaml.MarkedYAMLError):
    """A mapping key that cannot be looked up.

    A key is a value the mapping is indexed by, so a key that cannot be
    hashed — a list, a mapping — is not a key at all: the mapping cannot be
    built out of it. PyYAML's own loader says so in its own words, and this
    error says it in the same terms: the file is refused where it is read,
    with a message that names it, rather than raising out of the generator as
    a `TypeError` nobody can read.
    """

    def __init__(self, key: object, mark: yaml.Mark) -> None:
        self.key = key
        self.mark = mark
        super().__init__(f"a {type(key).__name__} cannot be used as a key")


class StrictLoader(yaml.SafeLoader):
    """A loader that refuses a mapping which says the same key twice.

    Everything else is PyYAML's safe loader: the same types, the same tags,
    the same safety. The one difference is the duplicate key — the one thing
    a YAML file can write twice and still be read as a mapping.
    """

    def construct_mapping(self, node, deep: bool = False) -> dict:
        mapping: dict = {}
        for key_node, value_node in node.value:
            key = self.construct_object(key_node, deep=deep)
            try:
                hash(key)
            except TypeError:
                # A key that cannot be looked up is not a key: the mapping
                # cannot be built out of it. It is refused here, where the
                # file is read, so the failure is a message about the file
                # and not a `TypeError` out of the generator.
                raise UnhashableKeyError(key, key_node.start_mark) from None
            if key in mapping:
                raise DuplicateKeyError(key, key_node.start_mark)
            mapping[key] = self.construct_object(value_node, deep=deep)
        return mapping


class ScenarioFormatError(ValueError):
    """A scenario file that does not say anything.

    A file with no scenarios, or a scenario with no expectations, satisfies
    every rule that only asks whether the file exists — and proves nothing
    about the migration it was written for. The format is therefore checked
    where the file is read, and the message says which file and which
    scenario is wrong.
    """


@dataclass(frozen=True)
class SqlSeed:
    """A statement, run as it is written."""

    sql: str


@dataclass(frozen=True)
class RowSeed:
    """A row to insert, written as data rather than as SQL."""

    table: str
    values: dict[str, object] = field(default_factory=dict)


@dataclass(frozen=True)
class TaskSeed:
    """A task row, planted by the fixture that knows the older schema.

    A task carries a dozen columns the schema demands and the scenario does
    not care about, and the list changes with every schema change. The fixture
    asks the database what it wants, so a scenario says which task it needs and
    which one column of it is the point.
    """

    id: str
    columns: dict[str, str] = field(default_factory=dict)


#: One thing a scenario plants.
Seed = SqlSeed | RowSeed | TaskSeed


@dataclass(frozen=True)
class Expect:
    """A query and the value its first column must hold afterwards."""

    sql: str
    equals: str


@dataclass(frozen=True)
class Scenario:
    """One claim about what a migration does to the data."""

    name: str
    seed: tuple[Seed, ...]
    expect: tuple[Expect, ...]


@dataclass(frozen=True)
class ScenarioFile:
    """The scenarios of one step, and the step they were written for."""

    from_version: int
    to_version: int
    scenarios: tuple[Scenario, ...]
    source: str = ""


def sql_value(value: object) -> str:
    """The SQL literal for a value written in YAML.

    A string is quoted, a number is written as it is, a boolean is 1 or 0, and
    null is NULL. Everything else is refused: a scenario that plants a value
    nobody can read back is a scenario that fails for a reason the reader
    cannot see. A number that is not finite is refused too: YAML writes it
    (`.nan`, `.inf`), and `nan` is not a value SQLite can store — the statement
    would fail at the database instead of at the gate that reads the file.
    """
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        return "1" if value else "0"
    if isinstance(value, int):
        if not SQLITE_INTEGER_MIN <= value <= SQLITE_INTEGER_MAX:
            raise ValueError(
                f"a scenario value must be a number SQLite can store as an integer, got {value!r}"
            )
        return str(value)
    if isinstance(value, float):
        if not math.isfinite(value):
            raise ValueError(f"a scenario value must be a finite number, got {value!r}")
        return repr(value)
    if isinstance(value, str):
        if _carries_nul(value):
            raise ValueError(
                "a scenario value must not carry a NUL — SQLite reads a statement as text"
            )
        return "'" + value.replace("'", "''") + "'"
    raise ValueError(f"a scenario value must be a scalar, got {type(value).__name__}")


def _expected_text(value: object) -> str:
    """The text the query's first column is compared with."""
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "1" if value else "0"
    return str(value)


def _seed_sql(seed: Seed) -> str:
    """The statement that plants one thing."""
    if isinstance(seed, SqlSeed):
        return seed.sql
    if isinstance(seed, RowSeed):
        columns = ", ".join(seed.values)
        values = ", ".join(sql_value(value) for value in seed.values.values())
        return f"INSERT INTO {seed.table} ({columns}) VALUES ({values})"
    raise TypeError(f"a task row is planted by the fixture, not by a statement: {seed!r}")


def _chunks(text: str, budget: int) -> list[str]:
    """The text in pieces no longer than `budget`.

    Split on spaces, so a piece is a word or a run of words. A single word
    longer than the budget stays long — a URL in a query is longer than a
    hundred characters — and the convention check catches it rather than
    silently cutting it in half.

    The pieces are joined by the language, not by a separator of their own, so
    the space that stood between two pieces has to stay in the text: a piece
    that ends where the next one begins keeps its trailing space, or the two
    words that were apart in the source are one word in the generated code —
    and a statement that plants a row whose title lost its space plants a
    different row than the scenario says.
    """
    chunks: list[list[str]] = []
    current: list[str] = []
    length = 0
    for word in text.split(" "):
        addition = len(word) + (1 if current else 0)
        if current and length + addition > budget:
            chunks.append(current)
            current = [word]
            length = len(word)
        else:
            current.append(word)
            length += addition
    if current:
        chunks.append(current)
    # Every piece but the last keeps the space that separated it from the next
    # one, so the pieces together are the text they were cut from.
    pieces = [" ".join(chunk) + " " for chunk in chunks[:-1]]
    if chunks:
        pieces.append(" ".join(chunks[-1]))
    return pieces


def kotlin_escape(text: str) -> str:
    """The text as a Kotlin string literal holds it.

    A Kotlin string literal cannot hold a raw newline, a raw double quote or a
    raw dollar sign: the first ends the line, the second ends the literal, and
    the third starts a template — so `$name` in a scenario would reach the
    generated code as a template and read a variable that is not there. The
    backslash is the escape character itself, so it goes first, or it would
    escape the backslashes the others introduce.

    The characters Kotlin names — the tab, the newline, the carriage return and
    the backspace — are written by name, and the control characters it does not
    name are written as a unicode escape, which is what the language accepts
    for them.

    Every string that comes out of YAML goes through here — the scenario's
    name, a task's id, a column's name, a query, a value. A string that does
    not is a string that can break the generated file.
    """
    pieces: list[str] = []
    for char in text:
        if char in KOTLIN_ESCAPES:
            pieces.append(KOTLIN_ESCAPES[char])
        elif ord(char) < 0x20 or ord(char) == 0x7F:
            pieces.append(f"\\u{ord(char):04x}")
        else:
            pieces.append(char)
    return "".join(pieces)


def _kotlin_lines(text: str, indent: int) -> list[str]:
    """The lines of a Kotlin string literal, wrapped so no line is too long.

    The first piece sits at `indent`, the continuations one level deeper —
    the shape ktlint's `indent` rule asks for when a binary expression spans
    several lines.
    """
    # The continuations sit four columns deeper than the first piece, and each
    # one pays for its quotes and the ` +` that joins it to the next.
    budget = MAX_LINE_LENGTH - indent - 10
    pieces = _chunks(kotlin_escape(text), budget)
    lines: list[str] = []
    for index, piece in enumerate(pieces):
        pad = " " * (indent if index == 0 else indent + 4)
        suffix = " +" if index < len(pieces) - 1 else ""
        lines.append(f'{pad}"{piece}"{suffix}')
    return lines


def _render_seed(seed: Seed, indent: int) -> list[str]:
    """The Kotlin that plants one thing.

    A task row is planted by the fixture — the one that knows what the older
    schema demands — and everything else is a statement.
    """
    pad = " " * indent
    if isinstance(seed, TaskSeed):
        lines = [f"{pad}MigrationSeed.LegacyTask("]
        lines.append(f'{pad}    id = "{kotlin_escape(seed.id)}",')
        if not seed.columns:
            lines.append(f"{pad}    columns = mapOf(),")
        else:
            lines.append(f"{pad}    columns = mapOf(")
            for name, value in seed.columns.items():
                lines.append(f'{pad}        "{kotlin_escape(name)}" to "{kotlin_escape(value)}",')
            lines.append(f"{pad}    ),")
        lines.append(f"{pad}),")
        return lines
    lines = [f"{pad}MigrationSeed.Sql("]
    sql_lines = _kotlin_lines(_seed_sql(seed), indent + 4)
    sql_lines[-1] = sql_lines[-1] + ","
    lines += sql_lines
    lines.append(f"{pad}),")
    return lines


def _render_expect(expect: Expect, indent: int) -> list[str]:
    """The Kotlin that checks one value."""
    pad = " " * indent
    lines = [f"{pad}MigrationExpect("]
    # A query that is longer than the limit is wrapped over several pieces, and
    # only the first of them carries the `sql =` — the rest continue the string.
    sql_lines = _kotlin_lines(expect.sql, indent + 8)
    for index, line in enumerate(sql_lines):
        stripped = line.strip()
        if index == 0:
            lines.append(f"{pad}    sql = {stripped}")
        else:
            lines.append(f"{' ' * (indent + 8)}{stripped}")
    lines[-1] = lines[-1] + ","
    lines.append(f'{pad}    equals = "{kotlin_escape(expect.equals)}",')
    lines.append(f"{pad}),")
    return lines


def _render_entry(scenario_file: ScenarioFile, scenario: Scenario, indent: int = 4) -> list[str]:
    """The Kotlin that declares one scenario."""
    pad = " " * indent
    inner = " " * (indent + 4)
    lines = [
        f"{pad}Scenario(",
        f"{inner}from = {scenario_file.from_version},",
        f"{inner}to = {scenario_file.to_version},",
        f'{inner}name = "{kotlin_escape(scenario.name)}",',
        f"{inner}seed = listOf(",
    ]
    for seed in scenario.seed:
        lines += _render_seed(seed, indent + 8)
    lines.append(f"{inner}),")
    lines.append(f"{inner}expect = listOf(")
    for expect in scenario.expect:
        lines += _render_expect(expect, indent + 8)
    lines.append(f"{inner}),")
    lines.append(f"{pad})")
    return lines


def render_scenario_test(files: list[ScenarioFile]) -> str:
    """The generated test file: one case per scenario, whatever their number.

    The cases are a parameterized test rather than one function each, because
    detekt's `TooManyFunctions` allows sixteen functions in a class and a
    repository with sixty migrations would have sixty scenarios. The round-trip
    test made the same move for the same reason.
    """
    entries: list[str] = []
    for scenario_file in files:
        for scenario in scenario_file.scenarios:
            entries.append("\n".join(_render_entry(scenario_file, scenario)))
    body = ",\n".join(entries)
    return _HEADER.replace("__SCENARIOS__", body) + _TEST


def read_yaml(path: Path) -> tuple[object | None, str | None]:
    """What a scenario file holds, or the message about why it holds nothing.

    The file is read by a loader that refuses a mapping which says the same
    key twice. PyYAML keeps the last value and says nothing about it, so a
    file that writes `from: 31` and `from: 32` would read as `from: 32` — and
    the scenario it describes is not the one the file says. A duplicate key is
    refused at every level: the file, the scenario, the seed entry, the row.

    The message names the file, the key, the line it is written on, and the
    scenario it belongs to when the file says which one it is.

    A file that cannot be read as text — it is not UTF-8, or it cannot be
    opened — is refused with a message too, and not with a traceback out of
    the reader. A file that nests deeper than the reader can follow is
    refused the same way: PyYAML answers that with a `RecursionError`, and a
    traceback where a gate violation belongs is still a traceback.
    """
    try:
        text = path.read_text(encoding="utf-8")
    except UnicodeDecodeError:
        return None, f"{path.name}: the file is not readable as text — it is not UTF-8"
    except OSError as error:
        return None, f"{path.name}: the file cannot be read — {error}"
    try:
        return yaml.load(text, Loader=StrictLoader), None
    except DuplicateKeyError as error:
        return None, (
            f"{path.name}: {error} (line {error.mark.line + 1}{_scenario_context(text, error.mark)}) — "
            "a mapping that says the same key twice says one thing and means another"
        )
    except UnhashableKeyError as error:
        return None, (
            f"{path.name}: {error} (line {error.mark.line + 1}{_scenario_context(text, error.mark)}) — "
            "a mapping is looked up by its keys, so a key has to be a value that can be one"
        )
    except yaml.YAMLError as error:
        return None, f"{path.name}: the file is not valid YAML — {error}"
    except ValueError as error:
        # PyYAML reads an unquoted date as a date, and building that date is
        # the reader's own work: `2026-02-30` is a day that does not exist, and
        # the builder answers with a ValueError rather than with a YAML error.
        # It is the file's mistake either way, so it is refused with a message
        # and not with a traceback out of the reader.
        return None, (
            f"{path.name}: the file holds a value that cannot be read — {error} — "
            "an unquoted date has to be a day that exists"
        )
    except RecursionError:
        return None, (
            f"{path.name}: the file nests too deeply to be read — a scenario file is a list of "
            "scenarios, and this one goes deeper than the reader can follow"
        )


def _scenario_context(text: str, mark: yaml.Mark) -> str:
    """The scenario a line belongs to, when the file says which one it is.

    The name of the scenario is on the line above the entry it belongs to, so
    the nearest one is the one the line is in. A duplicate key at the top of
    the file belongs to no scenario, and the message says nothing about one.
    """
    lines = text.splitlines()
    # A key of the file itself is written at the left margin, and it belongs
    # to no scenario: the nearest name above it is the last scenario of the
    # file, and naming that one would point at the wrong place.
    if mark.line < len(lines) and not lines[mark.line][:1].isspace():
        return ""
    for number in range(min(mark.line + 1, len(lines)), 0, -1):
        match = SCENARIO_LINE.match(lines[number - 1])
        if match:
            return f", in the scenario '{match.group(1)}'"
    return ""


def load_scenario_file(path: Path) -> ScenarioFile:
    """The scenarios declared in one YAML file.

    The file is checked before it is read: a scenario file that says nothing
    raises [ScenarioFormatError] rather than producing an empty file that
    satisfies every rule about the file's existence.
    """
    problems = scenario_file_problems(path)
    if problems:
        raise ScenarioFormatError("; ".join(problems))
    data, error = read_yaml(path)
    if error is not None:
        raise ScenarioFormatError(error)
    data = data or {}
    scenarios: list[Scenario] = []
    for raw in data.get("scenarios") or []:
        seed: list[Seed] = []
        for entry in raw.get("seed") or []:
            if "row" in entry:
                seed.append(RowSeed(table=entry["table"], values=dict(entry["row"])))
            elif "task" in entry:
                task = entry["task"]
                if isinstance(task, str):
                    # `task: t3` with the columns beside it — the shape a
                    # reader writes first, and the one the fixture wants.
                    seed.append(
                        TaskSeed(
                            id=task,
                            columns=dict(entry.get("columns") or {}),
                        ),
                    )
                else:
                    seed.append(
                        TaskSeed(
                            id=task["id"],
                            columns=dict(task.get("columns") or {}),
                        ),
                    )
            else:
                seed.append(SqlSeed(sql=entry["sql"]))
        expect = tuple(
            Expect(sql=entry["sql"], equals=_expected_text(entry["equals"]))
            for entry in raw.get("expect") or []
        )
        scenarios.append(Scenario(name=raw["name"], seed=tuple(seed), expect=expect))
    return ScenarioFile(
        from_version=int(data["from"]),
        to_version=int(data["to"]),
        scenarios=tuple(scenarios),
        source=path.name,
    )


def _is_scalar(value: object) -> bool:
    """Whether a value is one a column can hold.

    A scalar is a string, a number, a boolean or nothing — the four things a
    column can carry. A mapping or a list is not one, and a scenario that
    expects one has written something the runner cannot read back. A number
    that is not finite is not one either: YAML writes it (`.nan`, `.inf`,
    `-.inf`), and neither of them is a value SQLite can store — the statement
    would fail at the database instead of at the gate that reads the file.
    An integer outside the range SQLite stores an integer in is not one
    either: the database would read it as a real number, and the value the
    column keeps would not be the value the file wrote.
    """
    if isinstance(value, bool):
        return True
    if isinstance(value, int):
        return SQLITE_INTEGER_MIN <= value <= SQLITE_INTEGER_MAX
    if isinstance(value, float):
        return math.isfinite(value)
    if isinstance(value, str):
        return not _carries_nul(value)
    return value is None


def _carries_nul(text: str) -> bool:
    """Whether a string carries the NUL character.

    SQLite reads a statement as text, and a NUL ends the text it reads: a
    value that carries one is a statement the database cannot prepare, and a
    file that writes one is a file the gate can refuse where it is read.
    """
    return "\x00" in text


def _unnamed_keys(mapping: dict) -> list[str]:
    """The keys of a mapping that are not strings.

    A scenario file names its fields, and a field's name is a string. A key
    that is a number is not a name — and it cannot even be compared with the
    names the file is written with, so the file is refused where the key is
    read, rather than at the point where the unknown keys are sorted.
    """
    return sorted(str(key) for key in mapping if not isinstance(key, str))


def _unknown_keys(mapping: dict, allowed: set[str]) -> list[str]:
    """The keys of a mapping that the format does not name.

    A key that is not a string is not a name at all, and the reader is told
    about it separately; here it is passed over, so that the message about
    the names speaks about names and nothing else.
    """
    return sorted(str(key) for key in mapping if isinstance(key, str) and key not in allowed)


def _is_column_mapping(columns: object) -> bool:
    """Whether a mapping is a set of columns and the values they hold.

    The values are text: a column of a task row is written as it is, and the
    generator writes it into a Kotlin string literal — where a number is not
    a value but a type error. Neither a name nor a value may carry a NUL: the
    fixture writes the value into a statement, and SQLite reads a statement as
    text. The names are the columns of the table the row is planted into, so
    they are names SQLite reads as identifiers — the same rule a row's own
    columns are held to.
    """
    if not isinstance(columns, dict):
        return False
    return all(
        isinstance(name, str)
        and bool(name.strip())
        and not _carries_nul(name)
        and isinstance(value, str)
        and not _carries_nul(value)
        for name, value in columns.items()
    )


def _nul_in_columns(columns: object) -> bool:
    """Whether a mapping of columns carries a NUL in a name or in a value.

    The fixture writes a task's columns into a statement, and SQLite reads a
    statement as text: a value that carries a NUL is a statement the database
    cannot prepare, so it is refused where the file is read.
    """
    if not isinstance(columns, dict):
        return False
    return any(
        (isinstance(name, str) and _carries_nul(name))
        or (isinstance(value, str) and _carries_nul(value))
        for name, value in columns.items()
    )


def _columns_that_are_not_identifiers(columns: object) -> list[str]:
    """The names of the columns that SQLite does not read as identifiers.

    A task's columns are written into a statement the fixture builds, so a
    name that carries a space or a quote is a statement that says something
    else — the same defect a row's column names are refused for. The name is
    checked where the file is read, so the finding names the file rather than
    the test that fails on it.
    """
    if not isinstance(columns, dict):
        return []
    return sorted(
        str(name) for name in columns if isinstance(name, str) and not SQL_IDENTIFIER.match(name)
    )


def _seed_entry_problems(label: str, entry: object) -> list[str]:
    """Everything wrong with one thing a scenario plants.

    A seed entry is written in one of three ways, and each of them says what
    it carries. An entry that is two of them is ambiguous, and an entry that
    is none of them plants nothing — both are defects of the file, and both
    are reported rather than read as something the author did not write.
    """
    if not isinstance(entry, dict):
        return [f"{label}: every seed entry must be a mapping — a statement, a task or a row"]
    present = [name for name in SEED_VARIANTS if name in entry]
    if not present:
        return [
            f"{label}: a seed entry must be one of {', '.join(SEED_VARIANTS)} — "
            "none of them was written"
        ]
    if len(present) > 1:
        return [
            f"{label}: a seed entry must be exactly one of {', '.join(SEED_VARIANTS)}, "
            f"and it says {', '.join(present)}"
        ]
    variant = present[0]
    allowed = {
        "sql": set(),
        "task": {"columns"},
        "row": {"table"},
    }[variant]
    unnamed = _unnamed_keys(entry)
    if unnamed:
        return [
            f"{label}: the keys {', '.join(unnamed)} in a seed entry must be names — "
            "a field's name is a string"
        ]
    unknown = _unknown_keys(entry, {variant} | allowed)
    if unknown:
        return [f"{label}: a '{variant}' seed entry must not carry {', '.join(unknown)}"]
    if variant == "sql":
        statement = entry["sql"]
        if not isinstance(statement, str) or not statement.strip():
            return [f"{label}: the statement of a 'sql' seed entry must be a non-empty string"]
        if _carries_nul(statement):
            return [
                f"{label}: the statement of a 'sql' seed entry must not carry a NUL — "
                "SQLite reads a statement as text"
            ]
        return []
    if variant == "task":
        task = entry["task"]
        if isinstance(task, str):
            if not task.strip():
                return [f"{label}: the id of a 'task' seed entry must not be empty"]
            if _carries_nul(task):
                return [
                    f"{label}: the id of a 'task' seed entry must not carry a NUL — "
                    "SQLite reads a statement as text"
                ]
            columns = entry.get("columns")
            if _nul_in_columns(columns):
                return [
                    f"{label}: the columns of a 'task' seed entry must not carry a NUL — "
                    "SQLite reads a statement as text"
                ]
            if columns is not None and not _is_column_mapping(columns):
                return [
                    f"{label}: the columns of a 'task' seed entry must be a mapping of column "
                    "names to text"
                ]
            unreadable = _columns_that_are_not_identifiers(columns)
            if unreadable:
                return [
                    f"{label}: the columns {', '.join(unreadable)} must be names SQLite reads "
                    "as identifiers — letters, digits and underscores, and not starting with a digit"
                ]
            return []
        if isinstance(task, dict):
            task_id = task.get("id")
            if not isinstance(task_id, str) or not task_id.strip():
                return [f"{label}: a 'task' seed entry written as a mapping needs a string 'id'"]
            if _carries_nul(task_id):
                return [
                    f"{label}: the id of a 'task' seed entry must not carry a NUL — "
                    "SQLite reads a statement as text"
                ]
            unnamed_task = _unnamed_keys(task)
            if unnamed_task:
                return [
                    f"{label}: the keys {', '.join(unnamed_task)} in a 'task' seed entry must be "
                    "names — a field's name is a string"
                ]
            unknown_task = _unknown_keys(task, {"id", "columns"})
            if unknown_task:
                return [
                    f"{label}: a 'task' seed entry must not carry {', '.join(unknown_task)} — "
                    "it carries an id and columns"
                ]
            task_columns = task.get("columns")
            if _nul_in_columns(task_columns):
                return [
                    f"{label}: the columns of a 'task' seed entry must not carry a NUL — "
                    "SQLite reads a statement as text"
                ]
            if task_columns is not None and not _is_column_mapping(task_columns):
                return [
                    f"{label}: the columns of a 'task' seed entry must be a mapping of column "
                    "names to text"
                ]
            unreadable = _columns_that_are_not_identifiers(task_columns)
            if unreadable:
                return [
                    f"{label}: the columns {', '.join(unreadable)} must be names SQLite reads "
                    "as identifiers — letters, digits and underscores, and not starting with a digit"
                ]
            if "columns" in entry:
                return [
                    f"{label}: a 'task' seed entry written as a mapping carries its columns "
                    "inside the mapping — the outer 'columns' is not read"
                ]
            return []
        else:
            return [
                f"{label}: a 'task' seed entry must be an id, or a mapping with an id and columns"
            ]
    table = entry.get("table")
    if not isinstance(table, str) or not table.strip():
        return [f"{label}: a 'row' seed entry needs the table it plants a row into"]
    if not SQL_IDENTIFIER.match(table):
        return [
            f"{label}: the table {table!r} must be a name SQLite reads as one identifier — "
            "letters, digits and underscores, and not starting with a digit"
        ]
    values = entry.get("row")
    if not isinstance(values, dict) or not values:
        return [f"{label}: a 'row' seed entry needs a non-empty mapping of column names to values"]
    wrong = sorted(str(name) for name, value in values.items() if not _is_scalar(value))
    if wrong:
        return [
            f"{label}: the values of the columns {', '.join(wrong)} must be values a column "
            "can hold — a mapping, a list, a number that is not finite, or a number SQLite "
            "cannot store, is not one — and a string that carries a NUL is not one either, "
            "because SQLite reads a statement as text"
        ]
    unnamed = sorted(str(name) for name in values if not isinstance(name, str) or not name.strip())
    if unnamed:
        return [
            f"{label}: the columns {', '.join(unnamed)} must be named — a column's name is a string"
        ]
    unreadable = sorted(
        str(name) for name in values if isinstance(name, str) and not SQL_IDENTIFIER.match(name)
    )
    if unreadable:
        return [
            f"{label}: the columns {', '.join(unreadable)} must be names SQLite reads as "
            "identifiers — letters, digits and underscores, and not starting with a digit"
        ]
    return []


def _expect_entry_problems(label: str, entry: object) -> list[str]:
    """Everything wrong with one thing a scenario checks.

    An expectation is a query and the value the query must return. The query
    is a string, because that is what a query is; the value is a scalar,
    because that is what a column comes back as.
    """
    if not isinstance(entry, dict):
        return [
            f"{label}: every expectation must be a mapping with a query and the value it returns"
        ]
    if "sql" not in entry:
        return [f"{label}: every expectation needs a query"]
    if "equals" not in entry:
        return [f"{label}: every expectation needs the value the query must return"]
    sql = entry["sql"]
    if not isinstance(sql, str) or not sql.strip():
        return [f"{label}: the query of an expectation must be a non-empty string"]
    if _carries_nul(sql):
        return [
            f"{label}: the query of an expectation must not carry a NUL — "
            "SQLite reads a statement as text"
        ]
    if not _is_scalar(entry["equals"]):
        return [
            f"{label}: the value an expectation expects must be a value a column can hold — "
            "not a mapping, not a list, not a number that is not finite, and not a number "
            "SQLite cannot store — and not a string that carries a NUL, because SQLite reads "
            "a statement as text"
        ]
    unnamed = _unnamed_keys(entry)
    if unnamed:
        return [
            f"{label}: the keys {', '.join(unnamed)} in an expectation must be names — "
            "a field's name is a string"
        ]
    unknown = _unknown_keys(entry, {"sql", "equals"})
    if unknown:
        return [
            f"{label}: an expectation must not carry {', '.join(unknown)} — it carries a query and a value"
        ]
    return []


def scenario_file_problems(path: Path) -> list[str]:
    """Everything wrong with one scenario file, in the order it is read.

    The list is empty when the file says what it must. Every entry names the
    file, and every entry about a scenario names the scenario — a message
    that says only "invalid scenario" is a message the reader has to
    reconstruct from the file themselves.
    """
    data, error = read_yaml(path)
    if error is not None:
        return [error]
    if not isinstance(data, dict):
        return [f"{path.name}: the file must hold a mapping with from, to and scenarios"]

    problems: list[str] = []
    from_version = data.get("from")
    to_version = data.get("to")
    if not isinstance(from_version, int) or isinstance(from_version, bool):
        problems.append(
            f"{path.name}: 'from' must be the version the step starts at, got {from_version!r}"
        )
    if not isinstance(to_version, int) or isinstance(to_version, bool):
        problems.append(
            f"{path.name}: 'to' must be the version the step ends at, got {to_version!r}"
        )
    if isinstance(from_version, int) and isinstance(to_version, int):
        if to_version <= from_version:
            problems.append(
                f"{path.name}: 'to' ({to_version}) must be greater than 'from' ({from_version}) — "
                "a step that goes nowhere is not a step"
            )
        expected = f"{from_version}-to-{to_version}.yaml"
        if path.name != expected:
            problems.append(
                f"{path.name}: the file must be named {expected} — the name says which step "
                "the scenarios were written for"
            )
    unnamed_file = _unnamed_keys(data)
    if unnamed_file:
        problems.append(
            f"{path.name}: the keys {', '.join(unnamed_file)} must be names — a field's name is a string"
        )
    unknown_file = _unknown_keys(data, set(FILE_KEYS))
    if unknown_file:
        problems.append(
            f"{path.name}: the file must not carry {', '.join(unknown_file)} — it carries "
            f"{', '.join(FILE_KEYS)}"
        )

    scenarios = data.get("scenarios")
    if not isinstance(scenarios, list) or not scenarios:
        problems.append(
            f"{path.name}: a scenario file must hold at least one scenario — a file with none "
            "says nothing about the step it was written for"
        )
        return problems

    for index, raw in enumerate(scenarios):
        if not isinstance(raw, dict):
            problems.append(
                f"{path.name}: scenario {index + 1} must be a mapping with name, seed and expect"
            )
            continue
        scenario_name = raw.get("name")
        if not isinstance(scenario_name, str) or not scenario_name.strip():
            problems.append(
                f"{path.name}: scenario {index + 1} must have a name — the name is what the "
                "test report says about the step"
            )
            continue
        label = f"{path.name}: scenario '{scenario_name}'"
        unnamed_scenario = _unnamed_keys(raw)
        if unnamed_scenario:
            problems.append(
                f"{label}: the keys {', '.join(unnamed_scenario)} must be names — "
                "a field's name is a string"
            )
        unknown_scenario = _unknown_keys(raw, set(SCENARIO_KEYS))
        if unknown_scenario:
            problems.append(
                f"{label}: must not carry {', '.join(unknown_scenario)} — it carries "
                f"{', '.join(SCENARIO_KEYS)}"
            )
        if "seed" in raw:
            seed = raw["seed"]
            if not isinstance(seed, list):
                problems.append(
                    f"{label}: the seed must be a list of things to plant — a scenario that "
                    "plants nothing says 'seed: []' or leaves the key out"
                )
            else:
                for entry in seed:
                    problems += _seed_entry_problems(label, entry)
        expect = raw.get("expect")
        if not isinstance(expect, list) or not expect:
            problems.append(
                f"{label}: must have at least one expectation — a scenario that checks nothing "
                "proves nothing about the step"
            )
            continue
        for entry in expect:
            problems += _expect_entry_problems(label, entry)
    return problems


def scenario_file_versions(path: Path) -> tuple[int, int] | None:
    """The versions the file claims, or `None` when it does not claim two.

    The versions are read leniently here: a file whose `from` is not a number
    is a format problem, and the format rule is where it is reported. This
    answers the different question "which step does this file talk about".
    """
    data, error = read_yaml(path)
    if error is not None:
        return None
    if not isinstance(data, dict):
        return None
    from_version = data.get("from")
    to_version = data.get("to")
    if not isinstance(from_version, int) or isinstance(from_version, bool):
        return None
    if not isinstance(to_version, int) or isinstance(to_version, bool):
        return None
    return from_version, to_version


def load_scenarios(directory: Path) -> list[ScenarioFile]:
    """Every scenario file in the directory, in a stable order."""
    if not directory.is_dir():
        return []
    return [load_scenario_file(path) for path in sorted(directory.glob("*.yaml"))]


def kotlin_convention_findings(source: str) -> list[str]:
    """What detekt would say about a generated Kotlin file — without Gradle.

    The thresholds are detekt's own, read from `config/detekt/detekt.yml`, and
    the check is deliberately narrow: lines that are too long, and classes with
    too many functions. Those are the two that a generator can break by
    accident, and both were found by running Gradle twice on a busy host — the
    generator wrote forty methods into one class, and detekt said
    `TooManyFunctions`; then it wrote a `@ValueSource` on one line, and ktlint
    said `MaximumLineLength`.
    """
    findings: list[str] = []
    for number, line in enumerate(source.split("\n"), start=1):
        if len(line) > MAX_LINE_LENGTH:
            findings.append(
                f"line {number} is {len(line)} characters long — the limit is {MAX_LINE_LENGTH}"
            )
    functions = sum(1 for line in source.split("\n") if line.lstrip().startswith("fun "))
    if functions > MAX_FUNCTIONS_PER_CLASS:
        findings.append(
            f"the file declares {functions} functions — the limit is "
            f"{MAX_FUNCTIONS_PER_CLASS} per class"
        )
    return findings


_HEADER = """package com.singularity.todo.core.database

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/** One scenario: the rows to plant, and the values that must hold afterwards. */
private data class Scenario(
    val from: Int,
    val to: Int,
    val name: String,
    val seed: List<MigrationSeed>,
    val expect: List<MigrationExpect>,
)

private val SCENARIOS: List<Scenario> = listOf(
__SCENARIOS__,
)

"""

_TEST = """/**
 * The semantics of the migrations, generated from the scenario files.
 *
 * GENERATED FILE — do not edit. The scenarios live in the YAML files under
 * `shared/src/jvmTest/resources/migrations`, and this file is what
 * `python3 scripts/check-room-schema-integrity.py --write` writes from them.
 * Edit the scenario, not this.
 *
 * The round-trip test proves the schema. This proves the meaning: a row planted
 * before the migration, and a value that must hold after it.
 *
 * The scenarios themselves are a file-level table, not a companion of the
 * class: the class is a test, and a table that grows with every migration has
 * no business being inside it.
 */
@Tag("slow")
@Tag("slow:migration")
class GeneratedMigrationScenarioTest {

    @ParameterizedTest(name = "v{0} to v{1} - {2}")
    @MethodSource("scenarios")
    fun `the migration keeps its promise`(
        from: Int,
        to: Int,
        name: String,
        seed: List<MigrationSeed>,
        expect: List<MigrationExpect>,
    ) = runTest {
        runMigrationScenario(from, to, name, seed, expect)
    }

    companion object {
        @JvmStatic
        fun scenarios(): List<Arguments> = SCENARIOS.map {
            Arguments.of(it.from, it.to, it.name, it.seed, it.expect)
        }
    }
}
"""
