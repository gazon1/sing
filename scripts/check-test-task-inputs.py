#!/usr/bin/env python3
"""Compatibility entry point for the live Gradle external-input contract.

External path properties are bound together with their task inputs by
externalTestPath. Verify the final Test configuration with verifyTestExternalInputs.
"""

from __future__ import annotations

import json
import os
import pathlib
import subprocess
import sys
import time

import click

_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / 'src')
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)
from sgate.commands.base import run  # noqa: E402

ROOT = pathlib.Path(__file__).resolve().parent.parent


@click.command()
@click.option('--verbose', is_flag=True, help='show the Gradle verification log')
@click.option('--json', 'emit_json', is_flag=True, help='emit the Gradle verification verdict as JSON')
@click.pass_context
def cli(ctx: click.Context, verbose: bool, emit_json: bool) -> None:
    wrapper = './gradlew' if os.environ.get('CI') else './gw'
    started = time.time_ns()
    result = subprocess.run(
        [wrapper, 'verifyTestExternalInputs', '--console=plain'],
        cwd=ROOT, capture_output=True, text=True,
    )
    output = result.stdout + result.stderr
    passed = result.returncode == 0
    verdict = {'passed': passed, 'blocking_errors': [] if passed else [output.strip()]}
    report = ROOT / 'build/test-task-model/external-inputs-verdict.json'
    if report.is_file() and report.stat().st_mtime_ns >= started:
        model_verdict = json.loads(report.read_text(encoding='utf-8'))
        if model_verdict['passed'] == passed:
            verdict = model_verdict
    elif passed:
        passed = False
        verdict = {'passed': False, 'blocking_errors': ['Gradle returned no current external-input verdict']}
    if emit_json:
        click.echo(json.dumps(verdict))
    elif verbose or not passed:
        click.echo(output, nl=False)
        if not passed and result.returncode == 0:
            click.echo(verdict['blocking_errors'][0])
    else:
        click.echo(f"verifyTestExternalInputs: OK — {verdict['checked_roots']} external path properties checked")
    raise ctx.exit(0 if passed else 1)


if __name__ == '__main__':
    raise SystemExit(run(cli))
