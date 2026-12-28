#!/usr/bin/env python3
"""check-app-config-env-fingerprint.py — the fingerprint of the approved environment.

Why this script exists
-----------------------
The application configuration reads the environment, and the environment is
the ONE input of the configuration that a build does not carry in its
checkout. The contract of the allowlist is therefore two contracts at once:

* a value that is approved is READ — the evaluation sees it;
* a value that is approved is an INPUT — a build that ran with another value
  must not reuse the result of the build before it.

The second one is the one that is easy to claim and hard to prove. A value
that is read while the build script is evaluated is captured by the
configuration cache: the build that reuses the entry keeps the value of the
build before it, and the configuration the application reads is the
configuration of another build. A unit test of the script that collects the
values proves nothing about it — only a build does.

What the script does
--------------------
It runs the REAL tasks of the real build against a TEMPORARY configuration
and a TEMPORARY allowlist — the production allowlist names the build-time
configuration of the application, and a contract that can only be checked
against a temporary list is not a contract at all — and it says what the
builds did:

  1. the first build with a value runs the evaluation;
  2. the second build with the SAME value does not run it again;
  3. the third build with another value runs it again, and the evaluated
     module carries the new value and not the old one;
  4. the fourth build with that value does not run it again;
  5. the fifth build changes a variable that is NOT approved, and the
     evaluation does not run again — a variable nobody approved is not an
     input of anything;
  6. no build says the value of an approved variable in its diagnostics.

Usage:
    python3 scripts/check-app-config-env-fingerprint.py --gradle ./gw

Exit code is 1 when the fingerprint does not hold, so it can fail a build.
"""
from __future__ import annotations

import argparse
import os
import pathlib
import subprocess
import sys
import tempfile
import uuid

#: The variable the fixture reads, and the values the runs use.
#:
#: The values are long and distinctive on purpose: a short value is a
#: string that a build log carries by accident, and a check that looks for
#: it would fail for the wrong reason.
VARIABLE = 'APP_CONFIG_FINGERPRINT_ID'
FIRST_VALUE = 'fingerprint-value-alpha-4f2c9d17'
SECOND_VALUE = 'fingerprint-value-beta-9a71c0e3'

#: The variable that is NOT approved: changing it must change nothing.
UNAPPROVED_VARIABLE = 'APP_CONFIG_UNAPPROVED_FINGERPRINT_ID'
UNAPPROVED_VALUE = 'unapproved-fingerprint-value-33b8'

#: The module the fixture evaluates.
#:
#: The module is the ROOT module of the configuration and its class is the
#: root class of the value channel, so the whole pipeline runs — the
#: evaluation, the generation and the channel — and not only the first half
#: of it.
#: The template of the fixture module. The RUN is written into it: the build
#: cache is keyed by the CONTENT of the inputs, so a fixture that is the same
#: as the one of an earlier run is restored FROM-CACHE instead of running — and
#: a gate that reads "the task did not run" as "the evaluation did not happen"
#: fails on the second run of the day, for a reason that has nothing to do with
#: the contract. The run marker makes every run of the gate its own input.
FIXTURE_TEMPLATE = """module com.singularity.todo.core.config.AppConfig

/// The identifier the fixture reads from the approved environment.
id: String = read("env:APP_CONFIG_FINGERPRINT_ID")

/// The marker of this run: {marker}
marker: String = "{marker}"
"""

#: The allowlist of the fixture: one name, one classification.
ALLOWLIST = f'{VARIABLE}\tpublic-identifier\tthe identifier of the fingerprint fixture\n'

#: The task that EVALUATES the configuration, and the task that PUBLISHES
#: what it evaluated.
#:
#: The external Pkl KMP plugin (#4102) splits the work in two: the bundle task
#: evaluates the module and writes the JSON, and the generation task publishes
#: the bundle — the generated Kotlin, the evaluated JSON — where the
#: application reads it. The fingerprint is about the EVALUATION, so it is the
#: bundle task whose outcome it reads: a task that ran is named alone, and a
#: task that did not is named with the reason it did not — UP-TO-DATE, or
#: FROM-CACHE.
EVALUATION_TASK = ':shared:buildAppConfigPklBundle'
GENERATION_TASK = ':shared:generateAppConfig'


class FingerprintError(Exception):
    """The fingerprint of the approved environment does not hold.

    The message says what the build did, because a check that stops with
    "the fingerprint failed" and no build sends the reader looking in the
    wrong place.
    """


def run_build(
    gradle: str,
    root: pathlib.Path,
    config: pathlib.Path,
    allowlist: pathlib.Path,
    output: pathlib.Path,
    environment: dict[str, str],
) -> str:
    """Run the evaluation task, and return the log of the build."""
    command = [
        gradle,
        GENERATION_TASK,
        f'-PappConfig.configDir={config}',
        f'-PappConfig.allowlist={allowlist}',
        f'-PappConfig.outputDir={output.relative_to(root / "shared" / "build")}',
        '--console=plain',
    ]
    result = subprocess.run(  # noqa: S603 — the command is built here, from arguments
        command,
        cwd=str(root),
        env=environment,
        capture_output=True,
        text=True,
        check=False,
    )
    log = result.stdout + result.stderr
    if result.returncode != 0:
        raise FingerprintError(f'the build failed\n{log.strip()}')
    return log


def task_ran(log: str) -> bool:
    """Whether the evaluation task RAN in the build.

    Gradle says what it did with the task: a task that ran is named
    alone, and a task that did not is named with the reason it did not —
    UP-TO-DATE, or FROM-CACHE.
    """
    for line in log.splitlines():
        stripped = line.strip()
        if not stripped.startswith(f'> Task {EVALUATION_TASK}'):
            continue
        return not ('UP-TO-DATE' in stripped or 'FROM-CACHE' in stripped)
    raise FingerprintError(f'the build does not mention the evaluation task\n{log.strip()}')


def check_fingerprint(gradle: str, root: pathlib.Path) -> None:
    """Run the builds of the fingerprint, and raise when the contract breaks."""
    with tempfile.TemporaryDirectory(prefix='app-config-fingerprint-') as temporary:
        workspace = pathlib.Path(temporary)
        config = workspace / 'config'
        config.mkdir()
        marker = uuid.uuid4().hex
        (config / 'AppConfig.pkl').write_text(
            FIXTURE_TEMPLATE.format(marker=marker), encoding='utf-8'
        )
        allowlist = workspace / 'approved-environment.tsv'
        allowlist.write_text(ALLOWLIST, encoding='utf-8')
        # The output of the evaluation goes into the BUILD directory of the
        # project, and not into the temporary workspace: the external plugin
        # refuses an output directory outside the build directory of the
        # project (the plugin owns the directory it publishes into, and a
        # directory it does not own is a directory it may not clean).
        output = root / 'shared' / 'build' / 'app-config-fingerprint'

        logs: list[str] = []

        def build(environment: dict[str, str]) -> str:
            log = run_build(gradle, root, config, allowlist, output, environment)
            logs.append(log)
            return log

        def with_values(value: str, **extra: str) -> dict[str, str]:
            environment = dict(base)
            environment[VARIABLE] = value
            environment.update(extra)
            return environment

        base = dict(os.environ)
        base.pop(VARIABLE, None)
        base.pop(UNAPPROVED_VARIABLE, None)

        # 1. The first build with a value runs the evaluation.
        log = build(with_values(FIRST_VALUE))
        if not task_ran(log):
            raise FingerprintError(
                'the first build did not run the evaluation — a build that ran with a value '
                'must produce the configuration of that value'
            )
        evaluated = output / 'AppConfig.json'
        if not evaluated.is_file() or FIRST_VALUE not in evaluated.read_text(encoding='utf-8'):
            raise FingerprintError(
                'the first build did not evaluate the configuration with the approved value'
            )

        # 2. The second build with the same value does not run it again.
        log = build(with_values(FIRST_VALUE))
        if task_ran(log):
            raise FingerprintError(
                'the second build ran the evaluation again — a build with the same inputs '
                'must not repeat the work'
            )

        # 3. The third build with another value runs it again, and the
        #    evaluated module carries the new value.
        log = build(with_values(SECOND_VALUE))
        if not task_ran(log):
            raise FingerprintError(
                'the build with another approved value did not run the evaluation — the value '
                'of an approved variable is not an input of the evaluation'
            )
        evaluated_text = evaluated.read_text(encoding='utf-8')
        if SECOND_VALUE not in evaluated_text or FIRST_VALUE in evaluated_text:
            raise FingerprintError(
                'the evaluated module does not carry the value of the build that evaluated it'
            )

        # 4. The fourth build with that value does not run it again.
        log = build(with_values(SECOND_VALUE))
        if task_ran(log):
            raise FingerprintError(
                'the build with the same value ran the evaluation again — a build with the '
                'same inputs must not repeat the work'
            )

        # 5. A variable that is not approved is not an input of anything.
        log = build(with_values(SECOND_VALUE, **{UNAPPROVED_VARIABLE: UNAPPROVED_VALUE}))
        if task_ran(log):
            raise FingerprintError(
                'a variable that is not approved ran the evaluation — a variable nobody '
                'reviewed is not an input of the configuration'
            )

        # 6. No build says the value of an approved variable.
        for log in logs:
            for value in (FIRST_VALUE, SECOND_VALUE):
                if value in log:
                    raise FingerprintError(
                        'a build said the value of an approved variable in its diagnostics'
                    )


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument(
        '--gradle',
        default='./gradlew',
        help='The Gradle command that runs the build: ./gw locally, ./gradlew in CI.',
    )
    args = parser.parse_args(argv)

    root = pathlib.Path(__file__).resolve().parent.parent
    gradle = args.gradle
    if not gradle.startswith('/') and not gradle.startswith('.'):
        raise SystemExit(f'app-config-env-fingerprint: the Gradle command {gradle!r} is not a path')

    try:
        check_fingerprint(gradle, root)
    except FingerprintError as error:
        print(f'app-config-env-fingerprint: {error}', file=sys.stderr)
        return 1
    print('the fingerprint of the approved environment holds')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
