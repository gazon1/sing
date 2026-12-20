#!/usr/bin/env python3
"""check-app-config-policy.py — the policy of the Pkl evaluation, proven.

The application configuration is evaluated at BUILD time, and the evaluation
is the one place where the build touches the outside world. Everything the ADR
2026-12-16-the-pkl-app-config-boundary says about that touch lives in
scripts/evaluate-app-config.py — this script does not have a policy of its
own: it RUNS that script, with fixtures, and checks what the script does.

The scenarios are the two halves of a contract:

* the positive ones — a module that is valid evaluates, an approved variable
  reaches the output, the one allowed property is readable;
* the negative ones — an unapproved variable is invisible, a system property
  is refused, a package module is refused, a file outside the configuration
  root is refused, a malformed module fails with diagnostics that name it,
  a property that is named like a secret is refused, a value that has the
  shape of one is refused;
* the generated tree — a declaration that was removed leaves no Kotlin
  behind, and a failed generation leaves no output that could be mistaken
  for a complete one.

The positive scenarios are what make the negative ones mean something: a
policy that refuses everything passes every refusal.

Usage:
    python3 scripts/check-app-config-policy.py --pkl-classpath <jar> \
        [--java <path>] [--fixtures <dir>] [--policy <script>]

Exit code is 1 when a scenario does not behave as the policy says.
"""
from __future__ import annotations

import argparse
import dataclasses
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile

#: The variable the positive environment scenario uses, and the value it
#: carries. The value is a fixture value and not a secret — but it must still
#: not appear in a diagnostic, and the negative scenario checks that.
APPROVED_VARIABLE = 'APPROVED_FIXTURE_ID'
APPROVED_VALUE = 'fixture-approved-value'
UNAPPROVED_VARIABLE = 'UNAPPROVED_FIXTURE_ID'
UNAPPROVED_VALUE = 'fixture-unapproved-value-must-not-leak'

#: The value of an APPROVED variable that has the shape of a secret. The
#: classification says what a variable is for; it does not make a key-shaped
#: value a public identifier.
SECRET_SHAPED_VALUE = 'sk-0123456789abcdef01234567'

#: The value of an APPROVED variable that carries the SECRET key of a
#: Supabase project in the NEW format. The shape of the key says what it is,
#: and the shape is what the scan reads.
SUPABASE_SECRET_VALUE = 'sb_secret_abcdefghijklmnopqrst_1a2B3c4D5e6F7g8H9i0J1k2L3m4N5o6P7q8R9s0'

#: The value of an APPROVED variable that carries the PUBLISHABLE key of a
#: Supabase project in the NEW format. It ships in every copy of the
#: application, and it is not a secret.
SUPABASE_PUBLISHABLE_VALUE = (
    'sb_publishable_abcdefghijklmnopqrst_1a2B3c4D5e6F7g8H9i0J1k2L3m4N5o6P7q8R9s0'
)

#: The allowlist of the positive scenario: one name, one classification.
APPROVED_ALLOWLIST = f'{APPROVED_VARIABLE}\tpublic-identifier\tthe fixture identifier\n'

#: The allowlist of the Supabase scenarios: the classification says what the
#: variable is FOR, and it does not make a secret-shaped value public.
PUBLISHABLE_ALLOWLIST = (
    f'{APPROVED_VARIABLE}\tpublishable-client-config\tthe publishable client configuration\n'
)

#: The allowlist of the negative scenarios: nothing is approved.
EMPTY_ALLOWLIST = '# nothing is approved\n'


@dataclasses.dataclass(frozen=True)
class Scenario:
    """One fixture, one expectation."""

    name: str
    fixture: str
    allowlist: str
    environment: dict[str, str]
    succeeds: bool
    #: The strings the diagnostics have to name — the module, the property.
    diagnostics_mention: tuple[str, ...] = ()
    #: The strings the diagnostics must NOT contain.
    diagnostics_exclude: tuple[str, ...] = ()
    #: The strings the evaluated output have to contain.
    output_contains: tuple[str, ...] = ()
    #: The files of the fixture directory that the scenario copies into the
    #: configuration root next to the fixture: a section that is a module of
    #: its own.
    companions: tuple[str, ...] = ()
    #: A Pkl module next to the configuration root, outside it. The module
    #: exists, so the refusal is about the ROOT and not about a module that
    #: is not there.
    outside_module: bool = False
    #: A symlink INSIDE the configuration root that points at the module
    #: outside it. The path the import names is inside the root, and the
    #: module behind it is not.
    symlink: bool = False


SCENARIOS: tuple[Scenario, ...] = (
    Scenario(
        name='a valid module evaluates',
        fixture='Valid.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=True,
        output_contains=('gpt-4o-mini',),
    ),
    Scenario(
        name='an approved variable reaches the output',
        fixture='ApprovedEnv.pkl',
        allowlist=APPROVED_ALLOWLIST,
        environment={APPROVED_VARIABLE: APPROVED_VALUE},
        succeeds=True,
        output_contains=(APPROVED_VALUE,),
    ),
    Scenario(
        name='the one allowed property is readable',
        fixture='AllowedProp.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=True,
    ),
    Scenario(
        name='an unapproved variable is invisible',
        fixture='UnapprovedEnv.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={UNAPPROVED_VARIABLE: UNAPPROVED_VALUE},
        succeeds=False,
        diagnostics_mention=(UNAPPROVED_VARIABLE,),
        diagnostics_exclude=(UNAPPROVED_VALUE,),
    ),
    Scenario(
        name='an approved variable whose value is shaped like a secret is refused',
        fixture='ApprovedEnv.pkl',
        allowlist=APPROVED_ALLOWLIST,
        environment={APPROVED_VARIABLE: SECRET_SHAPED_VALUE},
        succeeds=False,
        diagnostics_mention=(APPROVED_VARIABLE,),
        diagnostics_exclude=(SECRET_SHAPED_VALUE,),
    ),
    Scenario(
        name='the publishable key of the new Supabase format is not a secret',
        fixture='ApprovedEnv.pkl',
        allowlist=PUBLISHABLE_ALLOWLIST,
        environment={APPROVED_VARIABLE: SUPABASE_PUBLISHABLE_VALUE},
        succeeds=True,
        output_contains=(SUPABASE_PUBLISHABLE_VALUE,),
    ),
    Scenario(
        name='the secret key of the new Supabase format is refused',
        fixture='ApprovedEnv.pkl',
        allowlist=PUBLISHABLE_ALLOWLIST,
        environment={APPROVED_VARIABLE: SUPABASE_SECRET_VALUE},
        succeeds=False,
        diagnostics_mention=(APPROVED_VARIABLE,),
        diagnostics_exclude=(SUPABASE_SECRET_VALUE,),
    ),
    Scenario(
        name='a system property is refused',
        fixture='ForbiddenProp.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('prop',),
    ),
    Scenario(
        name='a package module is refused',
        fixture='ForbiddenPackage.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('package://',),
    ),
    Scenario(
        name='a file outside the configuration root is refused',
        fixture='OutOfRoot.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('outside.txt',),
    ),
    Scenario(
        name='an import inside the configuration root resolves',
        fixture='NestedImport.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=True,
        output_contains=('nested-import-value',),
        companions=('parts/Helper.pkl',),
    ),
    Scenario(
        name='a Pkl module outside the configuration root is refused',
        fixture='OutOfRootModule.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('Outside.pkl', 'root directory'),
        outside_module=True,
    ),
    Scenario(
        name='a Pkl module behind a symlink out of the root is refused',
        fixture='SymlinkEscape.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('Outside.pkl', 'root directory'),
        symlink=True,
    ),
    Scenario(
        name='an empty endpoint fails the evaluation with the property',
        fixture='EmptyEndpoint.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('EmptyEndpoint', 'openAiBaseUrl'),
    ),
    Scenario(
        name='a required value that nothing provides fails with the property',
        fixture='MissingRequired.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('MissingRequired', 'id'),
    ),
    Scenario(
        name='a malformed module fails with the module name',
        fixture='Malformed.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('Malformed',),
    ),
    Scenario(
        name='a value of the wrong type fails with the property',
        fixture='WrongType.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('WrongType', 'id'),
    ),
    Scenario(
        name='a property named like a secret is refused',
        fixture='SecretName.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('SecretName', 'apiKey'),
    ),
    Scenario(
        name='a value shaped like a secret is refused',
        fixture='SecretValue.pkl',
        allowlist=EMPTY_ALLOWLIST,
        environment={},
        succeeds=False,
        diagnostics_mention=('SecretValue', 'defaultModelId'),
    ),
)


@dataclasses.dataclass(frozen=True)
class CodegenScenario:
    """One generation, one expectation about the tree it writes."""

    name: str
    fixture: str
    succeeds: bool
    #: The file the output directory holds BEFORE the run. A file that the
    #: run does not generate has to be gone after it: stale Kotlin that still
    #: compiles is a value the application can still use.
    stale_file: str | None = None
    #: The output has to hold no generated Kotlin at all.
    output_must_be_empty: bool = False
    #: The files of the fixture directory that the scenario copies into the
    #: configuration root next to the fixture.
    companions: tuple[str, ...] = ()
    #: A Pkl module next to the configuration root, outside it.
    outside_module: bool = False
    #: A symlink inside the configuration root that points at the module
    #: outside it.
    symlink: bool = False
    #: The generated files the tree has to hold: the classes the modules
    #: declare, one file per module.
    generated_files: tuple[str, ...] = ()


CODEGEN_SCENARIOS: tuple[CodegenScenario, ...] = (
    CodegenScenario(
        name='the generated tree carries no stale Kotlin',
        fixture='Valid.pkl',
        succeeds=True,
        stale_file='Stale.kt',
    ),
    CodegenScenario(
        name='a failed generation leaves no complete output',
        fixture='Malformed.pkl',
        succeeds=False,
        output_must_be_empty=True,
    ),
    CodegenScenario(
        name='an import inside the configuration root generates',
        fixture='NestedImport.pkl',
        succeeds=True,
        companions=('parts/Helper.pkl',),
        generated_files=('NestedImport.kt', 'Helper.kt'),
    ),
    CodegenScenario(
        name='a Pkl module outside the configuration root is refused',
        fixture='OutOfRootModule.pkl',
        succeeds=False,
        outside_module=True,
        output_must_be_empty=True,
    ),
    CodegenScenario(
        name='a Pkl module behind a symlink out of the root is refused',
        fixture='SymlinkEscape.pkl',
        succeeds=False,
        symlink=True,
        output_must_be_empty=True,
    ),
)


class CheckError(Exception):
    """A scenario did not behave as the policy says."""


@dataclasses.dataclass(frozen=True)
class SequenceScenario:
    """Two generations of the same tree, one after the other.

    The first generation writes the Kotlin of a module; the module is then
    removed and replaced by another one, and the second generation runs
    against the same output directory. What the first generation left behind
    has to be gone: the Kotlin of a module that no longer exists still
    compiles, and a class the configuration does not declare is a value the
    application can still use.
    """

    name: str
    first: str
    second: str
    first_class: str
    second_class: str


#: The module next to the configuration root: the one the out-of-root import
#: names, and the one the symlink inside the root points at.
OUTSIDE_MODULE = """module com.singularity.todo.core.config.Outside

value: String = "outside-the-root"
"""


#: The sequence of two generations: a module that is replaced by another one.
SEQUENCE_SCENARIOS: tuple[SequenceScenario, ...] = (
    SequenceScenario(
        name='a removed module leaves no Kotlin behind',
        first='sequence/First.pkl',
        second='sequence/Second.pkl',
        first_class='First',
        second_class='Second',
    ),
)


def build_root(
    workspace: pathlib.Path,
    fixtures: pathlib.Path,
    fixture_name: str,
    *,
    companions: tuple[str, ...] = (),
    outside_module: bool = False,
    symlink: bool = False,
) -> pathlib.Path:
    """The configuration root of a scenario, with everything it needs.

    The root holds the fixture of the scenario and the modules it imports
    from INSIDE the root. The module OUTSIDE the root is created next to it,
    and the symlink that points at it is created inside the root: an import
    that names a path inside the root and reaches outside it is the escape
    the symlink scenario is about.
    """
    root = workspace / 'root'
    root.mkdir(exist_ok=True)
    fixture = fixtures / fixture_name
    if not fixture.is_file():
        raise CheckError(f'{fixture}: the fixture of the scenario is missing')
    shutil.copyfile(fixture, root / fixture.name)

    for companion in companions:
        source = fixtures / companion
        if not source.is_file():
            raise CheckError(f'{source}: the companion of the scenario is missing')
        target = root / companion
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)

    outside = workspace / 'outside'
    if outside_module or symlink:
        outside.mkdir(exist_ok=True)
        (outside / 'Outside.pkl').write_text(OUTSIDE_MODULE, encoding='utf-8')
    if symlink:
        link = root / 'escape'
        if link.is_symlink() or link.exists():
            link.unlink()
        os.symlink(outside, link, target_is_directory=True)
    return root


def run_scenario(
    scenario: Scenario,
    *,
    policy: pathlib.Path,
    fixtures: pathlib.Path,
    pkl_classpath: str,
    java: str | None,
) -> tuple[bool, str, str]:
    """Run one scenario, and return whether it succeeded, the output and the diagnostics."""
    fixture = fixtures / scenario.fixture
    if not fixture.is_file():
        raise CheckError(f'{fixture}: the fixture of the scenario {scenario.name!r} is missing')

    with tempfile.TemporaryDirectory(prefix='app-config-policy-') as temporary:
        workspace = pathlib.Path(temporary)
        root = build_root(
            workspace,
            fixtures,
            scenario.fixture,
            companions=scenario.companions,
            outside_module=scenario.outside_module,
            symlink=scenario.symlink,
        )
        # The file the out-of-root scenario tries to read: it EXISTS, so the
        # refusal is about the ROOT and not about a missing file.
        (workspace / 'outside.txt').write_text('outside the root\n', encoding='utf-8')
        allowlist = workspace / 'approved-environment.tsv'
        allowlist.write_text(scenario.allowlist, encoding='utf-8')
        output = workspace / 'evaluated.json'

        command = [
            sys.executable,
            str(policy),
            '--mode',
            'eval',
            '--pkl-classpath',
            pkl_classpath,
            '--modules-dir',
            str(root),
            '--root-module',
            fixture.name,
            '--root-dir',
            str(root),
            '--allowlist',
            str(allowlist),
            '--output',
            str(output),
            '--working-dir',
            str(workspace),
        ]
        if java:
            command += ['--java', java]

        environment = dict(os.environ)
        environment.update(scenario.environment)
        result = subprocess.run(  # noqa: S603 — the command is built here, from arguments
            command,
            cwd=str(workspace),
            env=environment,
            capture_output=True,
            text=True,
            check=False,
        )
        evaluated = output.read_text(encoding='utf-8') if output.is_file() else ''
        return result.returncode == 0, evaluated, result.stdout + result.stderr


def check_scenario(
    scenario: Scenario,
    *,
    policy: pathlib.Path,
    fixtures: pathlib.Path,
    pkl_classpath: str,
    java: str | None,
) -> None:
    """Run one scenario and raise when it does not behave as the policy says."""
    succeeded, evaluated, diagnostics = run_scenario(
        scenario,
        policy=policy,
        fixtures=fixtures,
        pkl_classpath=pkl_classpath,
        java=java,
    )
    if succeeded != scenario.succeeds:
        verdict = 'succeeded and should not have' if scenario.succeeds else 'failed and should not have'
        raise CheckError(f'{scenario.name}: the evaluation {verdict}\n{diagnostics.strip()}')
    if scenario.succeeds:
        if not evaluated.strip():
            raise CheckError(f'{scenario.name}: the evaluation succeeded and wrote no output')
        try:
            json.loads(evaluated)
        except json.JSONDecodeError as error:
            raise CheckError(f'{scenario.name}: the output is not JSON — {error}') from error
    for needle in scenario.diagnostics_mention:
        if needle not in diagnostics:
            raise CheckError(
                f'{scenario.name}: the diagnostics do not name {needle!r}\n{diagnostics.strip()}'
            )
    for needle in scenario.diagnostics_exclude:
        if needle in diagnostics:
            raise CheckError(f'{scenario.name}: the diagnostics contain the value {needle!r}')
    for needle in scenario.output_contains:
        if needle not in evaluated:
            raise CheckError(f'{scenario.name}: the output does not contain {needle!r}')


def codegen_command(
    *,
    policy: pathlib.Path,
    root: pathlib.Path,
    root_module: str,
    allowlist: pathlib.Path,
    output: pathlib.Path,
    workspace: pathlib.Path,
    pkl_classpath: str,
    java: str | None,
) -> list[str]:
    """The command of one generation."""
    command = [
        sys.executable,
        str(policy),
        '--mode',
        'codegen',
        '--pkl-classpath',
        pkl_classpath,
        '--modules-dir',
        str(root),
        '--root-module',
        root_module,
        '--root-dir',
        str(root),
        '--allowlist',
        str(allowlist),
        '--output-dir',
        str(output),
        '--working-dir',
        str(workspace),
    ]
    if java:
        command += ['--java', java]
    return command


def run_codegen_scenario(
    scenario: CodegenScenario,
    *,
    policy: pathlib.Path,
    fixtures: pathlib.Path,
    pkl_classpath: str,
    java: str | None,
) -> tuple[bool, str, bool, int, list[str]]:
    """Run one generation, and return what it left behind.

    The tree is read INSIDE the temporary workspace: the workspace is gone
    when this function returns, and a tree that cannot be read proves
    nothing.
    """
    fixture = fixtures / scenario.fixture
    if not fixture.is_file():
        raise CheckError(f'{fixture}: the fixture of the scenario {scenario.name!r} is missing')

    with tempfile.TemporaryDirectory(prefix='app-config-codegen-') as temporary:
        workspace = pathlib.Path(temporary)
        root = build_root(
            workspace,
            fixtures,
            scenario.fixture,
            companions=scenario.companions,
            outside_module=scenario.outside_module,
            symlink=scenario.symlink,
        )
        allowlist = workspace / 'approved-environment.tsv'
        allowlist.write_text(EMPTY_ALLOWLIST, encoding='utf-8')
        output = workspace / 'generated'
        output.mkdir()
        if scenario.stale_file is not None:
            # The stale Kotlin of a declaration that was removed: it compiles,
            # and the application can still use it.
            (output / scenario.stale_file).write_text('package stale\nclass Stale {}\n', encoding='utf-8')

        command = codegen_command(
            policy=policy,
            root=root,
            root_module=fixture.name,
            allowlist=allowlist,
            output=output,
            workspace=workspace,
            pkl_classpath=pkl_classpath,
            java=java,
        )

        result = subprocess.run(  # noqa: S603 — the command is built here, from arguments
            command,
            cwd=str(workspace),
            env=dict(os.environ),
            capture_output=True,
            text=True,
            check=False,
        )
        stale_survived = scenario.stale_file is not None and (output / scenario.stale_file).exists()
        generated_files = sorted(path.name for path in output.rglob('*.kt')) if output.is_dir() else []
        return (
            result.returncode == 0,
            result.stdout + result.stderr,
            stale_survived,
            len(generated_files),
            generated_files,
        )


def run_codegen_sequence(
    scenario: SequenceScenario,
    *,
    policy: pathlib.Path,
    fixtures: pathlib.Path,
    pkl_classpath: str,
    java: str | None,
) -> tuple[bool, str, list[str], list[str]]:
    """Run two generations of one tree, and return what each of them left.

    The first generation writes the Kotlin of a module. The module is then
    removed and replaced by another one, and the second generation runs
    against the SAME output directory. What the first generation left behind
    has to be gone: the Kotlin of a module that no longer exists still
    compiles, and the class of a package that was renamed still says what
    the configuration said before.
    """
    first = fixtures / scenario.first
    second = fixtures / scenario.second
    for source in (first, second):
        if not source.is_file():
            raise CheckError(f'{source}: the fixture of the scenario {scenario.name!r} is missing')

    with tempfile.TemporaryDirectory(prefix='app-config-sequence-') as temporary:
        workspace = pathlib.Path(temporary)
        root = workspace / 'root'
        root.mkdir()
        allowlist = workspace / 'approved-environment.tsv'
        allowlist.write_text(EMPTY_ALLOWLIST, encoding='utf-8')
        output = workspace / 'generated'
        output.mkdir()

        shutil.copyfile(first, root / first.name)
        command = codegen_command(
            policy=policy,
            root=root,
            root_module=first.name,
            allowlist=allowlist,
            output=output,
            workspace=workspace,
            pkl_classpath=pkl_classpath,
            java=java,
        )
        first_run = subprocess.run(  # noqa: S603 — the command is built here, from arguments
            command,
            cwd=str(workspace),
            env=dict(os.environ),
            capture_output=True,
            text=True,
            check=False,
        )
        if first_run.returncode != 0:
            return False, first_run.stdout + first_run.stderr, [], []
        first_files = sorted(str(path.relative_to(output)) for path in output.rglob('*.kt'))

        # The module is removed and replaced: the configuration declares
        # something else now, and the tree holds the Kotlin of both.
        (root / first.name).unlink()
        shutil.copyfile(second, root / second.name)
        command = codegen_command(
            policy=policy,
            root=root,
            root_module=second.name,
            allowlist=allowlist,
            output=output,
            workspace=workspace,
            pkl_classpath=pkl_classpath,
            java=java,
        )
        second_run = subprocess.run(  # noqa: S603 — the command is built here, from arguments
            command,
            cwd=str(workspace),
            env=dict(os.environ),
            capture_output=True,
            text=True,
            check=False,
        )
        second_files = sorted(str(path.relative_to(output)) for path in output.rglob('*.kt'))
        return (
            second_run.returncode == 0,
            second_run.stdout + second_run.stderr,
            first_files,
            second_files,
        )


def check_codegen_sequence(
    scenario: SequenceScenario,
    *,
    policy: pathlib.Path,
    fixtures: pathlib.Path,
    pkl_classpath: str,
    java: str | None,
) -> None:
    """Run the two generations and raise when the tree is not what they say."""
    succeeded, diagnostics, first_files, second_files = run_codegen_sequence(
        scenario,
        policy=policy,
        fixtures=fixtures,
        pkl_classpath=pkl_classpath,
        java=java,
    )
    if not succeeded:
        raise CheckError(f'{scenario.name}: the second generation failed\n{diagnostics.strip()}')
    if not any(name.endswith(f'{scenario.first_class}.kt') for name in first_files):
        raise CheckError(
            f'{scenario.name}: the first generation wrote no {scenario.first_class}.kt — the '
            'scenario proves nothing about a tree that was never generated'
        )
    if not any(name.endswith(f'{scenario.second_class}.kt') for name in second_files):
        raise CheckError(
            f'{scenario.name}: the second generation wrote no {scenario.second_class}.kt'
        )
    if any(name.endswith(f'{scenario.first_class}.kt') for name in second_files):
        raise CheckError(
            f'{scenario.name}: the second generation left the Kotlin of the removed module behind '
            '— a declaration that was removed still compiles'
        )
    # The package of the removed module is gone as well: a renamed package
    # leaves a directory behind, and the directory is what a compiler reads.
    stale_package = next(
        (name.rsplit('/', 1)[0] for name in first_files if '/' in name),
        '',
    )
    if stale_package and any(name.startswith(f'{stale_package}/') for name in second_files):
        raise CheckError(
            f'{scenario.name}: the second generation left the package {stale_package!r} behind — '
            'a renamed package leaves Kotlin behind'
        )


def check_codegen_scenario(
    scenario: CodegenScenario,
    *,
    policy: pathlib.Path,
    fixtures: pathlib.Path,
    pkl_classpath: str,
    java: str | None,
) -> None:
    """Run one generation and raise when the tree is not what the scenario says."""
    succeeded, diagnostics, stale_survived, generated, generated_files = run_codegen_scenario(
        scenario,
        policy=policy,
        fixtures=fixtures,
        pkl_classpath=pkl_classpath,
        java=java,
    )
    if succeeded != scenario.succeeds:
        verdict = 'succeeded and should not have' if scenario.succeeds else 'failed and should not have'
        raise CheckError(f'{scenario.name}: the generation {verdict}\n{diagnostics.strip()}')

    if scenario.stale_file is not None:
        if stale_survived:
            raise CheckError(
                f'{scenario.name}: the stale Kotlin {scenario.stale_file!r} survived the generation — '
                'a declaration that was removed leaves Kotlin that still compiles'
            )
        if generated == 0:
            raise CheckError(f'{scenario.name}: the generation wrote no Kotlin at all')
    if scenario.output_must_be_empty and generated > 0:
        raise CheckError(
            f'{scenario.name}: the failed generation left {generated} generated file(s) behind — '
            'a partial output must not look like a complete one'
        )
    for name in scenario.generated_files:
        if name not in generated_files:
            raise CheckError(
                f'{scenario.name}: the generation wrote no {name} — the generated tree does not '
                'hold the class the module declares'
            )


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--pkl-classpath', required=True, help='The jar of the Pkl tools.')
    parser.add_argument('--java', default=None, help='The java executable to run the Pkl tools with.')
    parser.add_argument(
        '--fixtures',
        default=None,
        help='The directory the Pkl fixtures live in.',
    )
    parser.add_argument(
        '--policy',
        default=None,
        help='The script that holds the evaluation policy.',
    )
    args = parser.parse_args(argv)

    root = pathlib.Path(__file__).resolve().parent.parent
    fixtures = pathlib.Path(args.fixtures) if args.fixtures else root / 'config/test-fixtures/app-config'
    policy = pathlib.Path(args.policy) if args.policy else root / 'scripts/evaluate-app-config.py'

    failures: list[str] = []
    for scenario in SCENARIOS:
        try:
            check_scenario(
                scenario,
                policy=policy,
                fixtures=fixtures,
                pkl_classpath=args.pkl_classpath,
                java=args.java,
            )
        except CheckError as error:
            failures.append(str(error))
            print(f'FAIL {scenario.name}: {error}', file=sys.stderr)
        else:
            print(f'ok   {scenario.name}')

    for scenario in CODEGEN_SCENARIOS:
        try:
            check_codegen_scenario(
                scenario,
                policy=policy,
                fixtures=fixtures,
                pkl_classpath=args.pkl_classpath,
                java=args.java,
            )
        except CheckError as error:
            failures.append(str(error))
            print(f'FAIL {scenario.name}: {error}', file=sys.stderr)
        else:
            print(f'ok   {scenario.name}')

    for scenario in SEQUENCE_SCENARIOS:
        try:
            check_codegen_sequence(
                scenario,
                policy=policy,
                fixtures=fixtures,
                pkl_classpath=args.pkl_classpath,
                java=args.java,
            )
        except CheckError as error:
            failures.append(str(error))
            print(f'FAIL {scenario.name}: {error}', file=sys.stderr)
        else:
            print(f'ok   {scenario.name}')

    total = len(SCENARIOS) + len(CODEGEN_SCENARIOS) + len(SEQUENCE_SCENARIOS)
    if failures:
        print(
            f'{len(failures)} of {total} scenarios of the application configuration '
            'policy do not hold',
            file=sys.stderr,
        )
        return 1
    print(f'all {total} scenarios of the application configuration policy hold')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
