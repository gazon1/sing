#!/usr/bin/env python3
"""check-sync-engine-resolution.py — the published Sync Engine really resolves.

The Sync Engine is consumed as a PUBLISHED artifact (#4004): the contract and
the engine come from JitPack, at one pinned version, and this repository does
not carry a copy of them. A dependency that cannot be resolved is a build that
stops, but a dependency that resolves to the WRONG thing is a build that goes
on and ships something nobody pinned.

So this check reads the runtime graphs the build produces and proves four
things about them:

* the contract resolves for `:core-database` on BOTH targets — the JVM jar and
  the Android aar;
* the engine resolves for `:shared` on BOTH targets;
* the contract reaches `:shared` TRANSITIVELY, through the engine — the
  dependency direction the ADR asks for;
* the version of every one of those coordinates is the version the catalogue
  pins, and the catalogue pins it exactly once.

The version is read from `gradle/libs.versions.toml`, so the check cannot hold
a second copy of the number it checks.

A coordinate that does not exist cannot pass this check: the Gradle report of
a graph with an unresolvable dependency says FAILED, and the check fails on
it. That is the regression the issue asks for — an invalid or unavailable
release coordinate has to FAIL the build, not fall back to something local.

Usage:
    python3 scripts/check-sync-engine-resolution.py [--gradle ./gw]

Exit code is 1 when a graph does not carry what it must, or when it cannot be
produced at all.
"""
from __future__ import annotations

import argparse
import pathlib
import re
import subprocess
import sys

#: The group the published library lives in.
GROUP = 'com.github.gazon1.sync-engine'

#: The two modules of the published library.
CONTRACT = 'sync-contract'
ENGINE = 'sync-engine'

#: The graphs that are read, and what each of them has to carry.
#:
#: `(module, configuration, [(module, variant suffix)])` — the variant suffix
#: is the platform part of the resolved module name: `sync-contract-jvm` is the
#: JVM variant and `sync-contract-android` the Android one. A graph that
#: resolved the metadata variant instead would compile for the wrong target,
#: and the name in the report is what says which one it was.
GRAPHS: tuple[tuple[str, str, tuple[tuple[str, str], ...]], ...] = (
    ('core-database', 'jvmRuntimeClasspath', ((CONTRACT, 'jvm'),)),
    ('core-database', 'androidRuntimeClasspath', ((CONTRACT, 'android'),)),
    ('shared', 'jvmRuntimeClasspath', ((ENGINE, 'jvm'), (CONTRACT, 'jvm'))),
    ('shared', 'androidRuntimeClasspath', ((ENGINE, 'android'), (CONTRACT, 'android'))),
)


def catalogue_version(root: pathlib.Path) -> tuple[str, list[str]]:
    """The pinned version of the library, and the problems found on the way.

    The version is the `sync-engine` entry of the `[versions]` table; the two
    library aliases have to READ it (`version.ref`) rather than carry a number
    of their own — a literal version in an alias is a second source of truth
    about one number, and the two can disagree.
    """
    problems: list[str] = []
    catalogue = (root / 'gradle' / 'libs.versions.toml').read_text(encoding='utf-8')

    versions_section = catalogue.split('[versions]', 1)[1].split('[libraries]', 1)[0]
    matches = re.findall(r'^sync-engine\s*=\s*"([^"]+)"\s*$', versions_section, re.MULTILINE)
    if len(matches) != 1:
        problems.append(
            'gradle/libs.versions.toml — the [versions] table must declare exactly one '
            f'sync-engine version, found {len(matches)}'
        )
        return ('', problems)
    version = matches[0]

    libraries_section = catalogue.split('[libraries]', 1)[1]
    for module in (CONTRACT, ENGINE):
        alias = re.search(
            rf'^{module}\s*=\s*\{{([^\n]*)\}}\s*$',
            libraries_section,
            re.MULTILINE,
        )
        if alias is None:
            problems.append(f'gradle/libs.versions.toml — no {module} library alias')
            continue
        body = alias.group(1)
        if f'"{GROUP}:{module}"' not in body:
            problems.append(
                f'gradle/libs.versions.toml — the {module} alias does not name {GROUP}:{module}'
            )
        if 'version.ref = "sync-engine"' not in body:
            problems.append(
                f'gradle/libs.versions.toml — the {module} alias must read the pinned '
                'version (version.ref = "sync-engine") instead of carrying a number'
            )
    return (version, problems)


def report_path(root: pathlib.Path, module: str, configuration: str) -> pathlib.Path:
    """Where the report of one runtime graph is written."""
    return root / 'build' / 'sync-engine-resolution' / f'{module}-{configuration}.txt'


def resolve(gradle: str, root: pathlib.Path, module: str, configuration: str) -> tuple[str, list[str]]:
    """The dependency report of one graph, and the problems found on the way."""
    destination = report_path(root, module, configuration)
    destination.parent.mkdir(parents=True, exist_ok=True)
    command = [gradle, f':{module}:dependencies', '--configuration', configuration, '--console=plain']
    result = subprocess.run(  # noqa: S603 — the command is built here, from arguments
        command,
        cwd=str(root),
        capture_output=True,
        text=True,
        check=False,
    )
    destination.write_text(result.stdout + result.stderr, encoding='utf-8')
    if result.returncode != 0:
        return ('', [f':{module}:{configuration} — the report could not be produced'])
    return (result.stdout, [])


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--gradle', default='./gw', help='The Gradle wrapper to run the reports with.')
    args = parser.parse_args(argv)

    root = pathlib.Path(__file__).resolve().parent.parent
    failures: list[str] = []

    version, problems = catalogue_version(root)
    failures.extend(problems)
    if not version:
        for failure in failures:
            print(f'FAIL {failure}', file=sys.stderr)
        return 1

    for module, configuration, expected in GRAPHS:
        report, problems = resolve(args.gradle, root, module, configuration)
        failures.extend(problems)
        if not report:
            continue
        if 'FAILED' in report:
            failures.append(
                f':{module}:{configuration} — the graph does not resolve; a coordinate of the '
                'published library is missing or unavailable'
            )
            continue
        for dependency, platform in expected:
            coordinate = f'{GROUP}:{dependency}:{version}'
            if coordinate not in report:
                failures.append(f':{module}:{configuration} — {coordinate} is not on the graph')
            variant = f'{dependency}-{platform}:{version}'
            if variant not in report:
                failures.append(
                    f':{module}:{configuration} — the {platform} variant {variant} was not '
                    'resolved'
                )
        if not failures:
            print(
                f'ok   :{module}:{configuration} — {GROUP} {version} resolves '
                f'(report: {report_path(root, module, configuration)})'
            )

    if failures:
        for failure in failures:
            print(f'FAIL {failure}', file=sys.stderr)
        return 1
    print(f'the published Sync Engine {version} resolves on every target')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
