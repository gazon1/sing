#!/usr/bin/env python3
"""check-source-roots-fixtures.py — what the build says about the fixtures.

The collector of the source roots decides what production code is by reading
the source model of the build. A collector that only ever runs against THIS
build proves little: the Android variants, the flavor source sets, the custom
Kotlin compilations — each of them is a case the build happens to have, and a
change in the collector that broke one of them would stay unnoticed until a
real build had that shape.

So the build has modules that ARE those cases — behind a flag
(-PsourceRootsFixtures=true) — and this script judges what the build says
about them: `config/source-roots-fixtures.tsv` holds the expectations, and a
finding is a collector that answers a case wrongly.

The model arrives as a file, written by the Gradle task `writeSourceRootsModel`
with the flag on:

    ./gradlew writeSourceRootsModel -PsourceRootsFixtures=true

The reader of the model is the reader of the inventory judge
(check-source-roots.py), so the two judges cannot disagree about what the build
said.

Usage:
    python3 scripts/check-source-roots-fixtures.py [--model <file>] [--quiet]

Exit codes: 0 clean, 1 findings, 2 the model could not be read.
"""

from __future__ import annotations

import importlib.util
import pathlib
import sys
from dataclasses import dataclass

# `scripts/src` on sys.path, and it has to be there *before* the first import
# that uses it: this gate must resolve `source_roots` against *this* checkout,
# not against whatever happens to be installed.
_scripts_src = str(pathlib.Path(__file__).resolve().parent / 'src')
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

import click  # noqa: E402

import source_roots  # noqa: E402


def _judge():
    """The judge of the inventory, as a module: it is the one that reads the model.

    The module name has a dash in it, so it is loaded by path — and it is
    LOADED, not copied: the fixtures and the inventory are judged by the same
    reader, so the two cannot disagree about what the build said.
    """
    path = pathlib.Path(__file__).resolve().parent / 'check-source-roots.py'
    spec = importlib.util.spec_from_file_location('check_source_roots', path)
    module = importlib.util.module_from_spec(spec)
    # The dataclasses of the model look their own module up in
    # sys.modules, so it has to be there before the code runs.
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


JUDGE = _judge()

ROOT = pathlib.Path(__file__).resolve().parent.parent

#: Where the Gradle task writes the model of the fixtures.
MODEL_FILE = 'build/source-roots/model-fixtures.tsv'

#: The expectations of the fixtures.
EXPECTATIONS_FILE = 'config/source-roots-fixtures.tsv'

CLEAN = 0
FINDINGS = 1
UNREADABLE = 2

#: The kinds of expectation there are.
KINDS = ('set', 'code', 'dir', 'absent')


@dataclass(frozen=True)
class Expectation:
    """One expectation about one fixture."""

    kind: str
    module: str
    subject: str
    expected: bool
    number: int

    @property
    def label(self) -> str:
        """How a diagnostic names this expectation."""
        return f'{self.module} / {self.subject}'


def read_expectations(path: pathlib.Path) -> tuple[list[Expectation], list[str]]:
    """The expectations of the fixtures, and the problems of the file.

    Every problem is reported, not only the first one: the file is read once,
    and a reader that stops at the first broken line makes the author come
    back for the next one.
    """
    problems: list[str] = []
    expectations: list[Expectation] = []
    seen: set[tuple[str, str, str]] = set()

    for number, raw in source_roots.data_lines(path):
        fields = raw.split('\t')
        if len(fields) != 4:
            problems.append(
                f'line {number}: expected 4 tab-separated fields '
                f'(kind, module, subject, expected), got {len(fields)}',
            )
            continue
        kind, module, subject, expected = (field.strip() for field in fields)
        if kind not in KINDS:
            problems.append(
                f'line {number}: the kind must be one of '
                f'{", ".join(KINDS)}, got `{kind}`',
            )
            continue
        if not source_roots.is_module(module):
            problems.append(
                f'line {number}: the module must be a Gradle path like '
                f'`:shared`, got `{module}`',
            )
            continue
        if not subject:
            problems.append(f'line {number}: the subject is empty')
            continue
        if expected not in ('yes', 'no'):
            problems.append(
                f'line {number}: the expectation must be `yes` or `no`, '
                f'got `{expected}`',
            )
            continue
        key = (kind, module, subject)
        if key in seen:
            problems.append(
                f'line {number}: the expectation about `{subject}` is '
                f'declared twice',
            )
            continue
        seen.add(key)
        expectations.append(
            Expectation(kind, module, subject, expected == 'yes', number),
        )

    return expectations, problems


def production_directories(module) -> set[str]:
    """The directories the model names as production directories of a module."""
    return {
        directory
        for source_set in module.production_source_sets()
        for directory in source_set.directories
    }


def check(
    model,
    expectations: list[Expectation],
    root: pathlib.Path,
) -> list[str]:
    """The findings: what the build said, and what it had to say."""
    findings: list[str] = []

    for expectation in expectations:
        label = expectation.label
        module = model.module(expectation.module)
        if module is None:
            findings.append(f'{label} — the build has no such module')
            continue

        wanted = 'yes' if expectation.expected else 'no'

        if expectation.kind == 'absent':
            if module.source_set(expectation.subject) is not None:
                findings.append(f'{label} — the build declares such a source set')
            continue

        if expectation.kind == 'dir':
            named = expectation.subject in production_directories(module)
            if named != expectation.expected:
                state = 'names it' if named else 'does not name it'
                findings.append(
                    f'{label} — the model {state} as a production directory of '
                    f'{expectation.module}',
                )
            continue

        build_set = module.source_set(expectation.subject)
        if build_set is None:
            findings.append(f'{label} — the build declares no such source set')
            continue

        if expectation.kind == 'set':
            if build_set.production != expectation.expected:
                called = 'production' if build_set.production else 'not production'
                findings.append(
                    f'{label} — the build calls it {called}, and the '
                    f'expectation says {wanted}',
                )
            continue

        if expectation.kind == 'code':
            holds = build_set.has_code(root)
            if holds != expectation.expected:
                state = 'holds code' if holds else 'holds no code in this checkout'
                findings.append(
                    f'{label} — the source set {state}, and the expectation '
                    f'says {wanted}',
                )
            continue

    return findings


@click.command()
@click.option(
    '--model',
    'model_path',
    type=click.Path(path_type=pathlib.Path),
    default=ROOT / MODEL_FILE,
    help='The model of the fixtures, written by the Gradle task.',
)
@click.option('--quiet', is_flag=True, help='Print only the findings.')
@click.pass_context
def cli(ctx: click.Context, model_path: pathlib.Path, quiet: bool) -> None:
    """Check what the build says about the source roots fixtures."""
    if not model_path.is_file():
        click.echo(
            f'check-source-roots-fixtures: the model of the fixtures '
            f'{model_path} is missing — run the Gradle task '
            f'`writeSourceRootsModel -PsourceRootsFixtures=true` first',
            err=True,
        )
        raise ctx.exit(UNREADABLE)

    try:
        model = JUDGE.read_model(model_path)
    except source_roots.InventoryError as error:
        click.echo('The model of the fixtures cannot be read:', err=True)
        for problem in error.problems:
            click.echo(f'  {problem}', err=True)
        raise ctx.exit(UNREADABLE)

    expectations_path = ROOT / EXPECTATIONS_FILE
    if not expectations_path.is_file():
        click.echo(
            f'check-source-roots-fixtures: the expectations '
            f'{EXPECTATIONS_FILE} are missing — the fixtures have nothing '
            f'to be checked against',
            err=True,
        )
        raise ctx.exit(UNREADABLE)

    expectations, problems = read_expectations(expectations_path)
    if problems:
        # An input that cannot be read is not a finding: the check could not
        # be made, and the codes say so (2 — unreadable).
        click.echo('The expectations of the fixtures cannot be read:', err=True)
        for problem in problems:
            click.echo(f'  {problem}', err=True)
        raise ctx.exit(UNREADABLE)

    findings = check(model, expectations, ROOT)
    if not findings:
        if not quiet:
            click.echo(
                f'The build says what the {len(expectations)} expectations of '
                f'the fixtures ask for.',
                nl=False,
            )
        raise ctx.exit(CLEAN)

    click.echo('The build does not say what the fixtures ask for:', nl=False)
    for finding in findings:
        click.echo(f'  {finding}')
    raise ctx.exit(FINDINGS)


if __name__ == '__main__':
    cli()
