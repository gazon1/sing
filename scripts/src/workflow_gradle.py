"""workflow_gradle — one parser for "which Gradle tasks does this surface run".

## Why this module exists

Three gates answer questions about the same command line, and until 2026-10-17
each had its own idea of what a Gradle invocation is:

* the gate wiring check — presence of a ``:module:task`` string
  anywhere in a surface, comments stripped (``named_gradle_tasks``)
* ``scripts/check-gradle-test-population.py`` — a command that can run tests,
  plus the ``-Ptest.tags`` selector it carries
* ``scripts/check-build-output-readers.py`` — the same, positioned by step

The second and third disagreed, and the disagreement was silent until their own
own proof found it. PR #690 rewrote ``ci.yml``'s main Gradle invocation
from a folded YAML scalar into a ``|`` block of backslash continuations::

    run: |
      set -o pipefail
      ./gradlew --continue \\
        --no-build-cache \\
        :shared:jvmTest \\
        -Ptest.tags=fast,slow \\
        2>&1 | tee build.log

The readers gate fed this parser one line at a time, so ``./gradlew
--continue \\`` was read as a command carrying no task — not test-capable —
while every task sat on continuation lines it never saw. **The run that
produces the results became invisible**, so the job looked like it had exactly
one test-capable invocation and the "nothing can rewrite what nobody produced"
shortcut skipped it whole. The proof showed the point by passing a
doctored workflow:

    ERROR: gate 'build-output-readers' accepted a deliberately doctored input
    (.github/workflows/ci.yml). It cannot detect.

A derivation that quietly sees part of its input is the defect class this
repository measures itself against. Three copies of one definition is three
places for it to hide.

## What is deliberately not unified

**Presence is not invocation.** ``named_gradle_tasks`` answers "does this task
name appear on this surface at all" — it deliberately matches only the
fully-qualified ``:module:task`` form, anywhere in the file, comments stripped,
and it sees a task written on a continuation line just fine because it is a
whole-file regex. The other two answer "what does this command run", which needs
shell and YAML structure. Sharing the *tokenizer* is worth doing; collapsing the
two policies into one would make Part I report every `--tests`-style mention of
a task as an invocation, which is the "the check invents a defect to look
thorough" failure the gate wiring check warns about in its own docstring.

So this module owns the tokenizer, the continuation handling, the test-task
predicate and the selector. Each gate keeps its own policy.

## Usage

    import workflow_gradle as wg

    for invocation in wg.iter_invocations(step_text, origin="ci.yml::tests::Gradle"):
        if invocation.test_capable and invocation.selector != "fast,slow":
            ...

    for step in wg.iter_steps(Path(".github/workflows/ci.yml")):
        if "build/test-results" in step.text:
            ...
"""

from __future__ import annotations

import pathlib
import re
from dataclasses import dataclass
from functools import lru_cache
from typing import Iterator

#: A Gradle invocation. ``./gw`` is the repository's pass-through wrapper.
_GRADLE = re.compile(r"(?:^|[\s;&|(])(?:\./gradlew|\./gw)\b")

#: `-Ptest.tags=fast,slow` and the space-separated `-Ptest.tags all` both bind.
SELECTOR = re.compile(r"-Ptest\.tags[= ]([^\s;&|)]+)")

#: `-Ptest.population=full` — the NAMED selection. It binds the same way.
POPULATION = re.compile(r"-Ptest\.population[= ]([^\s;&|)]+)")

#: Where the named populations live: `config/test-populations.properties`.
#:
#: ONE file for the mapping, because the mapping was the thing that drifted:
#: the selection was written as the literal "fast,slow" in the workflow, in
#: settings.gradle.kts and in a Python gate, and nothing said which of them was
#: the definition. The file is found relative to this module, which lives in
#: the checkout — the same reason the whole `sgate` package is installed
#: per checkout rather than once per machine.
POPULATIONS_FILE = pathlib.Path(__file__).resolve().parents[2] / "config" / "test-populations.properties"

#: A population or property name in the properties file.
_IDENTIFIER = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]*$")


def read_populations(
    path: pathlib.Path | None = None,
) -> tuple[dict[str, tuple[str, ...]], dict[tuple[str, str], str], list[str]]:
    """Read and validate the populations file.

    Returns ``(populations, properties, problems)``. The file has one
    grammar: ``name=tag,tag`` declares a population and
    ``name.property: value`` declares one of its properties. Blank lines and
    ``#`` comments are ignored; every other line must match one of those two
    forms, keys must be unique, and every property must name a declared
    population. ``problems`` is a list of human-readable findings, empty when
    the file is valid.

    This is the repository's one reader for the populations file. The build
    reads the same contract through Java's Properties parser; the gate, the
    affected-test map and the workflow's population check all read it here.
    """
    source = path or POPULATIONS_FILE
    try:
        text = source.read_text(encoding="utf-8")
    except OSError as exc:
        raise RuntimeError(f"the named test populations are unreadable: {source} ({exc})") from exc

    populations: dict[str, tuple[str, ...]] = {}
    properties: dict[tuple[str, str], str] = {}
    property_lines: list[tuple[int, str, str]] = []
    problems: list[str] = []

    for lineno, raw in enumerate(text.splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue

        if "=" in line:
            name, _, value = line.partition("=")
            name = name.strip()
            value = value.strip()
            if "." in name or ":" in name:
                problems.append(
                    f"{source}:{lineno}: {line!r} is written with '=' — a property is "
                    "written 'population.property: value', or the reader of the populations "
                    "reads it as a population of its own"
                )
                continue
            if not _IDENTIFIER.fullmatch(name):
                problems.append(f"{source}:{lineno}: invalid population name {name!r}")
                continue
            if name in populations:
                problems.append(f"{source}:{lineno}: duplicate population {name!r}")
                continue
            tags = tuple(part.strip() for part in value.split(","))
            if not value or any(not tag for tag in tags):
                problems.append(f"{source}:{lineno}: population {name!r} has no tags: {line!r}")
                continue
            populations[name] = tags
            continue

        if ":" in line:
            key, _, value = line.partition(":")
            key = key.strip()
            value = value.strip()
            population, dot, prop = key.partition(".")
            if not dot or not _IDENTIFIER.fullmatch(population) or not _IDENTIFIER.fullmatch(prop):
                problems.append(f"{source}:{lineno}: invalid property line: {line!r}")
                continue
            if not value:
                problems.append(f"{source}:{lineno}: property {key!r} has no value")
                continue
            if (population, prop) in properties:
                problems.append(f"{source}:{lineno}: duplicate property {key!r}")
                continue
            properties[(population, prop)] = value
            property_lines.append((lineno, population, prop))
            continue

        problems.append(f"{source}:{lineno}: unrecognized line: {line!r}")

    for lineno, population, prop in property_lines:
        if population not in populations:
            problems.append(
                f"{source}:{lineno}: property {population}.{prop} names an undeclared "
                f"population {population!r}"
            )

    if not populations:
        problems.append(f"{source}: no populations are declared")

    return populations, properties, problems


@lru_cache(maxsize=1)
def load_populations(path: pathlib.Path | None = None) -> dict[str, tuple[str, ...]]:
    """The named test populations and the tags each one selects.

    Read from `config/test-populations.properties`. A missing file is an error
    and not an empty mapping: a gate that cannot read the definitions would
    compare populations it does not understand, and "I did not look" and "they
    agree" look exactly the same in the output.
    """
    populations, _properties, problems = read_populations(path)
    if problems:
        raise RuntimeError("\n".join(problems))
    return populations


def population_tags(population: str, path: pathlib.Path | None = None) -> tuple[str, ...]:
    """The tags the named population selects.

    An unknown name is an error, not a silent empty selection: an empty
    selection would look like "this invocation selects nothing", which is a
    different claim than "this invocation names a population nobody declared".
    """
    populations = load_populations(path)
    if population not in populations:
        known = ", ".join(sorted(populations))
        raise RuntimeError(
            f"unknown test population {population!r} — the known ones are: {known} "
            f"({POPULATIONS_FILE})"
        )
    return populations[population]


def _resolve_population(value: str) -> str:
    """The effective selection of a `-Ptest.population` value.

    A literal name resolves to the tag list it selects. A shell variable
    (`"$TEST_POPULATION"`) does not: the gate reads the workflow as TEXT and
    cannot know what the variable holds at run time. So it stays an opaque
    token — every invocation that names the same variable compares equal, and
    an invocation that spells a literal compares DIFFERENT, which is the
    finding worth making: a job that mixes "the population this job chose"
    with a hard-coded one has two selections, and only one of them is the one
    the job decided on.

    The value that reaches Gradle is checked in the workflow itself: the "Test
    population is one of the known ones" step reads the populations file and
    stops the job when the name is not one of them.
    """
    name = value.strip().strip('"').strip("'")
    if name.startswith("$"):
        return name
    return ",".join(population_tags(name))


#: Where the named test profiles live: `config/test-profiles.properties`.
#:
#: A profile says which TASKS run; a population says which TAGS they select.
#: The two were one question until the profiles file existed, and the price
#: was paid in words: "the tests" meant the fast population on a pull request
#: and the whole JVM tier on a laptop, and nothing in the repository said so.
PROFILES_FILE = pathlib.Path(__file__).resolve().parents[2] / "config" / "test-profiles.properties"

#: The profiles every repository has. A name outside this list is a profile
#: nobody can ask for, and a name inside it that the file does not declare is
#: a profile the vocabulary promises and the file does not keep.
#:
#: `migrations` is the lane that applies the repository's migrations to a real
#: PostgreSQL. It is a profile of its own because it is a run of its own: the
#: suite is not part of the `fast` population and not part of the `full` one,
#: it runs on the pull request that merges `dev` into `main` (ADR
#: docs/decisions/2026-12-18-the-migration-suite-guards-the-merge.md), and a
#: profile that said otherwise would promise a report that the everyday lanes
#: never write.
#: `sync-database` is the SQL and transport suite on disposable Supabase, run
#: by the live pull-request gate.
PROFILE_NAMES = ("fast", "full", "migrations", "sync-database", "device", "e2e", "all")

#: The pseudo-module a Maestro flow belongs to.
#:
#: A Maestro flow is not a Gradle task, and `settings.gradle.kts` does not
#: include a project called `maestro` — but a profile still has to say which
#: tier a flow belongs to, and `maestro:flows` is the name the evidence
#: reporter reads off `build/maestro-results/`. The gate knows it is a
#: pseudo-module, so a profile that names a project that does not exist is
#: still a finding.
PSEUDO_MODULES = frozenset({"maestro"})


@lru_cache(maxsize=1)
def load_profiles(path: pathlib.Path | None = None) -> dict[str, dict[str, object]]:
    """The named test profiles: their tasks and their properties.

    Read from `config/test-profiles.properties`. Returns
    `{profile: {"tasks": (task, …), "population": str, "tier": str}}`.

    A missing file is an error and not an empty mapping, for the same reason
    the populations reader raises: a caller that cannot read the definitions
    would compare profiles it does not understand, and "I did not look" and
    "they agree" look exactly the same in the output.
    """
    source = path or PROFILES_FILE
    try:
        text = source.read_text(encoding="utf-8")
    except OSError as exc:
        raise RuntimeError(f"the named test profiles are unreadable: {source} ({exc})") from exc
    profiles: dict[str, dict[str, object]] = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        # The properties come first: `profile.property: value` is a property,
        # and `profile=task,task` is a profile. A line with `=` before `:` is
        # a profile, and the colon in `module:task` inside it does not make it
        # a property.
        if ":" in line and "=" not in line.split(":", 1)[0]:
            name, _, value = line.partition(":")
            profile_name, _, prop = name.strip().partition(".")
            if not profile_name or not prop:
                raise RuntimeError(f"{source}: a property without a profile: {line!r}")
            entry = profiles.setdefault(profile_name, {"tasks": (), "population": "", "tier": ""})
            entry[prop.strip()] = value.strip()
            continue
        if "=" not in line:
            continue
        name, _, value = line.partition("=")
        name = name.strip()
        tasks = tuple(part.strip() for part in value.split(",") if part.strip())
        if not name or not tasks:
            raise RuntimeError(f"{source}: a profile without tasks: {line!r}")
        entry = profiles.setdefault(name, {"tasks": (), "population": "", "tier": ""})
        entry["tasks"] = tasks
    if not profiles:
        raise RuntimeError(f"{source}: no profiles are declared")
    return profiles


def profile_tasks(profile: str, path: pathlib.Path | None = None) -> tuple[str, ...]:
    """The tasks a named profile runs.

    An unknown name is an error, not an empty selection: an empty selection
    would look like "this profile selects nothing", which is a different claim
    from "this profile names one nobody declared".
    """
    profiles = load_profiles(path)
    if profile not in profiles:
        known = ", ".join(sorted(profiles))
        raise RuntimeError(
            f"unknown test profile {profile!r} — the known ones are: {known} ({PROFILES_FILE})"
        )
    return tuple(profiles[profile]["tasks"])  # type: ignore[arg-type]


def _profile_property(
    profile: str,
    prop: str,
    path: pathlib.Path | None = None,
) -> str:
    """One property of one profile, or an empty string.

    A profile that does not declare the property has not made a claim about
    it, and an empty string says so. It is not an error: the property is
    optional, and a profile that leaves it out is a profile that says less.
    """
    profiles = load_profiles(path)
    if profile not in profiles:
        known = ", ".join(sorted(profiles))
        raise RuntimeError(
            f"unknown test profile {profile!r} — the known ones are: {known} ({PROFILES_FILE})"
        )
    return str(profiles[profile].get(prop, ""))


def _profile_tasks_property(
    profile: str,
    prop: str,
    path: pathlib.Path | None = None,
) -> tuple[str, ...]:
    """A property that holds a comma-separated list of tasks."""
    raw = _profile_property(profile, prop, path)
    return tuple(part.strip() for part in raw.split(",") if part.strip())


def profile_reported(profile: str, path: pathlib.Path | None = None) -> tuple[str, ...]:
    """The tasks whose reports a run of this profile is expected to have.

    A profile runs tasks, and a run does not necessarily write a report for
    every task it runs — so the tasks and the reports are two lists, and this
    is the second one. The difference is declared, not guessed:

    * `deferred` — the report is written after the evidence index is built
      (the ADR modules run in their own invocation, below the index step);
    * the slow half — a task whose only test is `slow` writes a report under
      the `full` population and writes nothing under `fast`, because Gradle
      writes no XML for a task that selected no test.

    Without the second list, the reporter would call a task that ran and
    selected nothing a task that never ran — and the index would be wrong on
    every run.
    """
    return _profile_tasks_property(profile, "reported", path)


def profile_deferred(profile: str, path: pathlib.Path | None = None) -> tuple[str, ...]:
    """The tasks whose reports arrive after the evidence index is built."""
    return _profile_tasks_property(profile, "deferred", path)


def profile_conditional(profile: str, path: pathlib.Path | None = None) -> tuple[str, ...]:
    """The tasks whose report exists only under some populations.

    A task whose only test is `slow` writes a report under the `full`
    population and writes nothing under `fast`: Gradle writes no XML for a
    task that selected no test. The task RAN — the build log says so — and
    the evidence reporter has to say "it ran and wrote nothing" rather than
    "it did not run", because those are different claims and only one of them
    is true.

    Without this list the reporter would have to be told about the difference
    on the command line, and the command line is where a list of expectations
    goes to drift away from the declaration it claims to follow.
    """
    return _profile_tasks_property(profile, "conditional", path)


def profile_globs(profile: str, path: pathlib.Path | None = None) -> tuple[str, ...]:
    """The globs that find the reports of a run of this profile.

    A profile says which tasks run, and the tasks say where their reports
    are: a Gradle report lives under `<module>/build/test-results/`, the
    instrumented one under `<module>/build/outputs/androidTest-results/`, and
    a Maestro flow's under `build/maestro-results/`. A reporter asked for the
    `device` profile has to look in the second place, and a reporter that
    looked in the first would report a complete run that has no reports in
    it.

    The globs are declared per profile rather than derived from the task
    names, because the mapping from a report path back to a task is the
    reader's job and the two directions do not have to be mirrors.
    """
    return _profile_tasks_property(profile, "reports", path)


def profile_population(profile: str, path: pathlib.Path | None = None) -> str:
    """The named population a profile runs with, or an empty string.

    A tier that is not tag-selected (the instrumented tests carry no
    `@Tag`, and a Maestro flow's tag is not a JUnit tag) has no population,
    and an empty string says so. It is not an error: the profile exists, and
    what it runs is not tag-selected.
    """
    return _profile_property(profile, "population", path)


def profile_tier(profile: str, path: pathlib.Path | None = None) -> str:
    """The tier a profile belongs to, or an empty string.

    The tier says what KIND of run this is — `jvm`, `android`, `maestro` or
    `all` — and it is what tells a reader whether the profile needs a device.
    It is not one profile per tier: `fast` and `full` are both the JVM tier.
    """
    return _profile_property(profile, "tier", path)

#: Shell separators. Fragments are split on these so a pipeline cannot hide an
#: invocation on its right-hand side.
_SPLIT = re.compile(r"[|\n;&]+")

#: A trailing backslash continues the command onto the next line.
_LINE_CONTINUATION = re.compile(r"\\\n\s*")

#: A whole-line shell comment. Trailing `# ...` is deliberately NOT stripped:
#: ``./gradlew foo # runs the tests`` is still an invocation.
_FULL_LINE_COMMENT = re.compile(r"^\s*#")

#: Exact task names that pull in a test task, module-qualified or bare.
EXACT_TEST_TASKS = frozenset(
    {
        "test",
        "check",
        "build",
        "jvmTest",
        "testAndroidHostTest",
        "androidHostTest",
        "connectedDebugAndroidTest",
    }
)

#: Task-name suffixes that mark a test task: `jvmTest`, `testAndroidHostTest`.
#: Anchored on a segment boundary so `latest` and `koverMarkdownTable` are not
#: mistaken for one — the latter is matched as a Kover task instead.
_TEST_SUFFIX = re.compile(r"^(?:[A-Za-z0-9_.-]+:)*(?:[A-Za-z0-9_.-]*[Tt]est)$")

#: Anything under Kover. Kover's aggregate tasks read the binary reports the test
#: tasks produce, so an invocation that runs one can run those tests.
_KOVER = re.compile(r"^:?(?:[A-Za-z0-9_.-]+:)*kover[A-Za-z0-9]*$")


def join_continuations(text: str) -> str:
    """Join the lines a trailing backslash continues onto one line.

    A command written across ``\\`` lines is one command, and a reader that
    splits the text first sees two. The join happens *before* any split, so
    the question "which tasks does this invocation name" has one answer
    instead of one per reader.

    This is the whole rule: a backslash at the end of a line, the newline,
    and the indentation that follows it become a single space. The regex is
    the module's own; it used to be copied into the gate wiring check, and a
    copy is a second answer waiting to drift.
    """
    return _LINE_CONTINUATION.sub(" ", text)


@dataclass(frozen=True, slots=True)
class Invocation:
    """One Gradle invocation found in a surface."""

    #: `origin` plus the line the command starts on, for a report a reader can act on.
    location: str
    #: The EFFECTIVE selection, as a tag list — or `None` for Gradle's default.
    #: Absent is a population of its own, not an absence of one.
    #:
    #: An invocation that names a population (`-Ptest.population=full`) and one
    #: that spells the tags (`-Ptest.tags=fast,slow`) produce the SAME value
    #: here, because they select the same tests. The gates compare populations,
    #: and a comparison that treated the two spellings as different would
    #: report a disagreement where there is none — and would miss the real one,
    #: where the two spellings of the same name have drifted apart.
    selector: str | None
    #: The named population the invocation asked for, or `None` when it spelled
    #: the tags directly. Kept for the reports: a reader wants to see the name
    #: the author wrote, not only the tags it resolved to.
    population: str | None
    #: True when this invocation names a task that can execute tests.
    test_capable: bool
    #: The task tokens it names, in order.
    tasks: tuple[str, ...]


@dataclass(frozen=True, slots=True)
class Step:
    """One workflow step that runs something inline."""

    job: str
    #: Ordinal among the steps that run something, within the job.
    position: int
    name: str
    text: str


def is_report_task(token: str) -> bool:
    """True when this task writes a JUnit report under its own name.

    `is_test_task` also answers yes for a Kover task, because a Kover task
    re-runs the test tasks it measures — and that is the right answer for the
    question "does this invocation run tests?". It is the wrong answer for
    "which task's report is this?", because a Kover task writes no report of
    its own: the reports are the ones its dependencies wrote, under their own
    names. The two questions are different, so they have two answers.
    """
    bare = token.rsplit(":", 1)[-1]
    if bare in EXACT_TEST_TASKS:
        return True
    return bool(_TEST_SUFFIX.match(bare)) and "test" in bare.lower()


def is_test_task(token: str) -> bool:
    """True when this command-line word names a task that runs tests.

    Flags and property assignments are not tasks, which is why ``-Ptest.tags=…``
    cannot make an invocation test-capable on its own.
    """
    if token.startswith("-") or "=" in token:
        return False
    if is_report_task(token):
        return True
    return bool(_KOVER.match(token))


def iter_invocations(text: str, origin: str = "") -> Iterator[Invocation]:
    """Every Gradle invocation in *text*, in order.

    Line continuations are joined **before** the text is split, so a command
    written across ``\\`` lines is one invocation wherever its tasks are. This is
    the defect the module exists to prevent; do not split first.
    """
    joined = join_continuations(text)
    for line_no, line in enumerate(joined.splitlines(), start=1):
        if _FULL_LINE_COMMENT.match(line):
            continue
        for fragment in _SPLIT.split(line):
            fragment = fragment.strip()
            if not _GRADLE.search(fragment):
                continue
            selector_match = SELECTOR.search(fragment)
            population_match = POPULATION.search(fragment)
            if selector_match and population_match:
                raise RuntimeError(
                    f"{origin}:{line_no}: the invocation names a population "
                    f"({population_match.group(1)!r}) AND spells the tags "
                    f"({selector_match.group(1)!r}) — one selection, one spelling"
                )
            population = population_match.group(1) if population_match else None
            if population is not None:
                selector = _resolve_population(population)
            elif selector_match:
                selector = selector_match.group(1)
            else:
                selector = None
            tasks = tuple(word for word in fragment.split() if _is_named_task(word))
            where = f"{origin}:{line_no}" if origin else str(line_no)
            yield Invocation(
                location=where,
                selector=selector,
                population=population,
                test_capable=any(is_test_task(task) for task in tasks),
                tasks=tasks,
            )


def _is_named_task(token: str) -> bool:
    """A command-line word that reads as a task name.

    Excludes the launcher itself, flags, property assignments, GitHub
    expressions and shell redirects — the three things a ``run:`` block splices
    in rather than names.
    """
    if token.startswith("-") or "=" in token or "${{" in token or ">" in token:
        return False
    if re.match(r"^\d", token):
        return False
    return not _GRADLE.search(token)


def iter_steps(path: pathlib.Path, root: pathlib.Path | None = None) -> Iterator[Step]:
    """Every step of every job in *path* that runs something inline, in order.

    Position is the step's ordinal within the job rather than a line number: a
    ``run:`` scalar may be one folded line, a ``|`` block of continuation lines,
    or a single line, and the shape of the scalar is not a fact about the
    workflow that a gate about workflow order should depend on.
    """
    import yaml

    data = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    for job_name, job in (data.get("jobs") or {}).items():
        if not isinstance(job, dict):
            continue
        position = 0
        for step in job.get("steps") or []:
            if not isinstance(step, dict) or not isinstance(step.get("run"), str):
                continue
            name = str(step.get("name", "run"))
            yield Step(job=str(job_name), position=position, name=name,
                       text=step["run"])
            position += 1


__all__ = [
    "Invocation",
    "Step",
    "is_report_task",
    "is_test_task",
    "join_continuations",
    "iter_invocations",
    "iter_steps",
    "load_populations",
    "load_profiles",
    "population_tags",
    "profile_population",
    "profile_tasks",
    "read_populations",
]
