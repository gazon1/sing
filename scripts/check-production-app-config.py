#!/usr/bin/env python3
"""check-production-app-config.py — the release build names a production project.

Issue #3850 asks that a release build talk to the PRODUCTION Supabase project
and that it never quietly inherit the development one. The runtime half of
that is the profile the manifest of the variant declares; this script is the
BUILD half of it: a release build that names a project and names the wrong one
stops, with a message that says which values to supply.

The script reads the EVALUATED configuration — the same JSON the value channel
turns into Kotlin — and not the environment. The evaluated configuration is
the contract: what the build decided, after the policy and the schema have had
their say about it. A script that read the environment would judge the values
before the policy refused the secret ones and before the schema refused the
malformed URL, and it would judge a value the build never used.

What the script refuses:

* the release names a DEVELOPMENT project and no production one. The build
  clearly meant to ship a project, and the release would ship none — or, worse,
  the development one, if the runtime ever fell back to it;
* with `--require`, the release names no production project at all. A packager
  that always bakes a project in asks for that with the flag, and a release
  without one stops.

What the script ALLOWS: a build that names no project at all. That is the
state of a checkout without a project, and the application asks the user for
one — an absent configuration is a supported state, not a broken one.

The values are never printed: the message names the VARIABLES and the KEYS,
and not what they hold.

Usage:
    python3 scripts/check-production-app-config.py --evaluated <AppConfig.json> [--require]

Exit code is 1 when the release must not be built as it is.
"""
from __future__ import annotations

import argparse
import json
import pathlib
import sys

#: The environment variables that name the production project.
PRODUCTION_VARIABLES: tuple[str, ...] = (
    'SUPABASE_PRODUCTION_URL',
    'SUPABASE_PRODUCTION_ANON_KEY',
)

#: The keys the checkout's own file uses for the production project.
PRODUCTION_LOCAL_KEYS: tuple[str, ...] = (
    'supabase.production.url',
    'supabase.production.anonKey',
)


def read_endpoints(evaluated: pathlib.Path) -> tuple[dict | None, dict | None]:
    """The development and the production pair of the evaluated configuration.

    A pair is a mapping with a URL and a key, or nothing at all: the schema
    declares the pair as one value, and half a pair is not a pair.
    """
    data = json.loads(evaluated.read_text(encoding='utf-8'))
    supabase = data.get('supabase') or {}

    def pair(name: str) -> dict | None:
        value = supabase.get(name)
        if not isinstance(value, dict):
            return None
        if not value.get('url') or not value.get('anonKey'):
            return None
        return value

    return pair('development'), pair('production')


def message_development_without_production() -> str:
    """The message of a release that names a development project only."""
    return (
        'the release build names a development Supabase project and no production one, so the\n'
        'release would ship a build-time configuration of no project at all.\n'
        '\n'
        'Name the production project:\n'
        f'  environment:      {" and ".join(PRODUCTION_VARIABLES)}\n'
        f'  local.properties: {" and ".join(PRODUCTION_LOCAL_KEYS)}\n'
        '\n'
        'Both halves are required: half a pair is no configuration at all, and the release\n'
        'would not have one either.'
    )


def message_no_production() -> str:
    """The message of a release that names no production project at all."""
    return (
        'the release build names no production Supabase project, and this build requires one.\n'
        '\n'
        'Name the production project:\n'
        f'  environment:      {" and ".join(PRODUCTION_VARIABLES)}\n'
        f'  local.properties: {" and ".join(PRODUCTION_LOCAL_KEYS)}\n'
        '\n'
        'Both halves are required: half a pair is no configuration at all.'
    )


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument(
        '--evaluated',
        type=pathlib.Path,
        required=True,
        help='the evaluated application configuration (AppConfig.json)',
    )
    parser.add_argument(
        '--require',
        action='store_true',
        help='refuse a release that names no production project at all',
    )
    arguments = parser.parse_args(argv)

    if not arguments.evaluated.is_file():
        print(
            f'the evaluated configuration {arguments.evaluated} does not exist',
            file=sys.stderr,
        )
        return 1

    development, production = read_endpoints(arguments.evaluated)

    if production is not None:
        print('the release build names a production Supabase project')
        return 0

    if development is not None:
        print(message_development_without_production(), file=sys.stderr)
        return 1

    if arguments.require:
        print(message_no_production(), file=sys.stderr)
        return 1

    print(
        'the release build names no Supabase project at all — the application asks the user '
        'for one, which is a supported state',
    )
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
