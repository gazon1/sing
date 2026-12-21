#!/usr/bin/env python3
"""check-resource-bundle-parity.py — a locale bundle has every key the default one has.

What this catches
-----------------
A key added to the default resource bundle and forgotten in a locale bundle is
invisible: the code compiles, the app runs, and the device shows the English
word where a translated one was meant to be. Nothing in the build says so.

The rule is presence, not difference of text. A key may legitimately carry the
same word in two languages ("AI Actions" is the same in Russian), so a gate
that demanded two different strings would push a translator into writing a bad
translation to satisfy it. The gate asks one question per key: is it there?

The Russian bundle is required, not discovered
----------------------------------------------
The Russian bundle is named explicitly, because a bundle that is looked up by
searching is a bundle that can quietly stop being checked: delete it, or the
directory that holds it, and a gate that only walks the locales it finds
reports success on a tree it never looked at. The Russian bundle missing is
an error the gate says out loud (exit code 2), not a clean tree.

Deliberately untranslated keys
-------------------------------
A key that is intentionally left out of a locale bundle is named in
`config/resource-bundles/untranslated-keys.txt`, one `locale:key` per line.
The list is one file, so an intentional exception is a visible decision and not
an inference: every other key is still held to the rule.

Usage:
    python3 scripts/check-resource-bundle-parity.py
    python3 scripts/check-resource-bundle-parity.py --quiet

Exit codes:
    0 — every locale bundle has every key
    1 — a locale bundle is missing a key
    2 — the bundles could not be read
"""

from __future__ import annotations

import sys
import xml.etree.ElementTree as ET
from pathlib import Path

import click

# This script must resolve `sgate` against *this* checkout: an editable
# install of a sibling worktree is a different tree under the same name.
_SCRIPTS_SRC = str(Path(__file__).resolve().parent / "src")
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

from sgate.commands.base import run

CLEAN = 0
VALIDATION_FAILURE = 1
IO_ERROR = 2

ROOT = Path(__file__).resolve().parent.parent

#: Where the shared Compose resource bundles live.
BUNDLES = ROOT / "shared/src/commonMain/composeResources"

#: The bundle every other bundle is measured against.
DEFAULT_BUNDLE = BUNDLES / "values" / "strings.xml"

#: The bundle the issue requires: the Russian translation.
RUSSIAN_BUNDLE = BUNDLES / "values-ru" / "strings.xml"

#: The keys that are deliberately left out of a locale bundle.
UNTRANSLATED = ROOT / "config/resource-bundles/untranslated-keys.txt"


def bundle_keys(path: Path) -> set[str]:
    """Every named resource in a bundle — strings and plurals alike.

    A `<plurals>` block carries a name of its own and its `<item>` children do
    not, so collecting the elements that have a name collects both kinds.
    """
    root = ET.parse(path).getroot()
    return {element.get("name") for element in root if element.get("name")}


def locale_bundles(bundles_dir: Path = BUNDLES) -> list[Path]:
    """The bundle of every locale, in a stable order."""
    return sorted(
        path for path in bundles_dir.glob("values-*") if (path / "strings.xml").is_file()
    )


def untranslated_keys(path: Path = UNTRANSLATED) -> dict[str, set[str]]:
    """The exempt keys, per locale: `{"values-ru": {"brand_wordmark"}}`."""
    exempt: dict[str, set[str]] = {}
    if not path.is_file():
        return exempt
    for line in path.read_text(encoding="utf-8").splitlines():
        entry = line.split("#", 1)[0].strip()
        if not entry:
            continue
        locale, _, key = entry.partition(":")
        locale, key = locale.strip(), key.strip()
        if not locale or not key:
            raise ValueError(f"{path}: '{entry}' is not 'locale:key'")
        exempt.setdefault(locale, set()).add(key)
    return exempt


def missing_keys(
    default_keys: set[str],
    locale_keys: set[str],
    exempt: set[str] | None = None,
) -> list[str]:
    """The default keys the locale bundle does not have, in a stable order."""
    return sorted(default_keys - locale_keys - (exempt or set()))


@click.command()
@click.option("--quiet", is_flag=True, help="Findings only, for CI.")
@click.pass_context
def cli(ctx: click.Context, quiet: bool) -> None:
    if not DEFAULT_BUNDLE.is_file():
        click.echo(f"ERROR: {DEFAULT_BUNDLE} not found")
        raise ctx.exit(IO_ERROR)
    if not RUSSIAN_BUNDLE.is_file():
        click.echo(f"ERROR: {RUSSIAN_BUNDLE} not found")
        raise ctx.exit(IO_ERROR)

    try:
        default_keys = bundle_keys(DEFAULT_BUNDLE)
        exempt = untranslated_keys(UNTRANSLATED)
    except (OSError, ET.ParseError, ValueError) as error:
        click.echo(f"ERROR: {error}")
        raise ctx.exit(IO_ERROR)

    # The Russian bundle first, because it is required; the other locales
    # after it, because they are there if the repository grows them.
    bundles: list[tuple[str, Path]] = [("values-ru", RUSSIAN_BUNDLE)]
    bundles += [
        (directory.name, directory / "strings.xml")
        for directory in locale_bundles(BUNDLES)
        if directory.name != "values-ru"
    ]

    findings: list[tuple[str, str]] = []
    for locale, bundle in bundles:
        try:
            locale_keys = bundle_keys(bundle)
        except (OSError, ET.ParseError) as error:
            click.echo(f"ERROR: {error}")
            raise ctx.exit(IO_ERROR)
        for key in missing_keys(default_keys, locale_keys, exempt.get(locale)):
            findings.append((locale, key))

    if not quiet:
        click.echo(f"check-resource-bundle-parity: {len(default_keys)} key(s) in values")
    for locale, key in findings:
        click.echo(f"  [missing-key] {locale}: '{key}' is in values and not in {locale}")
    if not quiet and not findings:
        click.echo("check-resource-bundle-parity: OK — every locale bundle has every key")

    if findings:
        if not quiet:
            click.echo("")
            click.echo("Add the key to the locale bundle, or name it in")
            click.echo("config/resource-bundles/untranslated-keys.txt if it is deliberate.")
        raise ctx.exit(VALIDATION_FAILURE)
    raise ctx.exit(CLEAN)


if __name__ == "__main__":
    raise SystemExit(run(cli))
