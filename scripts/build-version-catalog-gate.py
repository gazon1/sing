#!/usr/bin/env python3
"""
Build version catalog gate.

Hardcoded `group:artifact:version` literals in *.gradle.kts are a code smell.
Every dependency must come from gradle/libs.versions.toml (the single source of
truth). A literal that bypasses the catalog drifts silently: the version falls out
of step with the catalog's alignment rules, and the next dependency audit misses it.

This gate detects that drift class — a literal that SHOULD be in the catalog
but isn't — before it lands. It does NOT flag:
  - Plugin version literals in plugins {} blocks that use `alias(libs.plugins.xxx)`
    (version refs are resolved from the catalog; the plugins {} block is canonical)
  - Entries in gradle/libs.versions.toml itself (they ARE the catalog)
  - Files under /detekt-rules/ (builds its own plugin-classpath without the catalog)
  - Files under /buildSrc/ (convention plugins, same)
  - Gradle's own .gradle/ and build/ output directories

It also checks the one place a version *must* be a literal: settings.gradle.kts cannot
read the version catalog, so a settings-applied plugin carries its version inline. That
is a real drift risk with no compiler behind it, so the gate compares the literal against
gradle/libs.versions.toml and fails when they disagree. The first case is Kover, which is
applied at settings level to aggregate coverage across projects.

B2 extension (2026-10-08): also checks gradle.properties version keys against the
catalog, and checks plugin literals in root build.gradle.kts plugins {} against the
catalog — the two remaining places where version literals can silently drift.

2026-11-10: gradle.properties no longer holds any version — the catalog owns them
and the build reads them through VersionCatalogsExtension. The check became a
duplication check (the property must not exist).

What this gate does NOT do
--------------------------
It does not judge whether a SET of versions works together. There used to be a
table here that said which Kotlin a given detekt build was compiled with, and the
table was a second source of truth about the toolchain: it had to be updated by
hand to stay true, and it was wrong the moment a plugin was rebuilt.

The question "do these versions work together?" is answered by RUNNING the
build with them: the `Toolchain build` lane in CI compiles every module and runs
the analyser against the new versions, and the analyser refuses to run against a
Kotlin it was not compiled with. That refusal is the check — the tools' own
verdict, not a table's opinion about it.

What IS checked here is what no compilation can see: a version declared in two
places. A hardcoded `group:artifact:version` literal compiles, and the library
it names is the version somebody wrote down months ago — the build is green and
the dependency is stale. A catalogue bump moves the entry and leaves the literal
behind, and the two then disagree about what is built. That is a question about
the SOURCES of the versions, and the sources are what this gate reads.

Pattern: mirror scripts/find-unwired-surfaces.py — --quiet for CI, positive
control that the scan covered ≥MIN_SCAN files (vacuous green is worse than red).
"""
from __future__ import annotations

import re
import sys
import tomllib
from pathlib import Path

EXCLUDE_PREFIXES = (
    "detekt-rules/",
    "buildSrc/",
    ".gradle/",
    "build/",
    # Standalone probe builds: they pin versions intentionally and do not use the
    # repo version catalog (each has its own settings.gradle.kts / toolchain).
    "build-investigation/",
)
# group:artifact:version where version starts with a digit (filters out plugin refs)
LITERAL_RE = re.compile(r"\b[\w.-]+\:[\w-]+\:\d[\w.-]*")
MIN_SCAN = 5

# Plugin id -> catalog version key, for plugins applied in settings.gradle.kts.
# A settings script has no access to the version catalog, so these literals are
# unavoidable; the gate's job is to stop them drifting from the catalog.
SETTINGS_PLUGIN_CATALOG_KEYS = {
    "org.jetbrains.kotlinx.kover.aggregation": "kover",
}
SETTINGS_PLUGIN_RE = re.compile(
    r'id\("(?P<id>[\w.\-]+)"\)\s+version\s+"(?P<version>[^"]+)"'
)
# B2: plugin literals in root build.gradle.kts plugins {} that are NOT alias().
# Key = plugin id (exact string), value = catalog version key.
ROOT_PLUGINS_CATALOG_KEYS = {
    "io.insert-koin.compiler.plugin": "koin-compiler-plugin",
}
ROOT_PLUGINS_RE = re.compile(
    r'id\("(?P<id>[\w.\-]+)"\)\s+version\s+"(?P<version>[^"]+)"'
)
# B2: gradle.properties version keys that the version catalog owns.
# They used to live in BOTH places. A dependabot bump moves the catalog and leaves
# the property behind, and the two then disagree — that is the mismatch that
# red-lined main. The catalog is the single source of truth, so the property is
# not a second source, it is a duplicate one: it must not exist.
#
# The rule is the PREFIX, not a list of keys: a list would only catch the three
# versions that were there when the rule was written, and the next one to be
# added would slip through. Every `version.*` property is a version the catalog
# owns, and the ones this repository still uses are named here so that the
# message can say which catalog entry the property duplicates.
GRADLE_PROPS_FORBIDDEN_PREFIX = "version."
GRADLE_PROPS_CATALOG_KEYS = {
    "version.kotlin": "kotlin",
    "version.kotlinSerialization": "kotlin-serialization",
    "version.kotlinxCollectionsImmutable": "kotlinxCollectionsImmutable",
}
GRADLE_PROPS_VERSION_RE = re.compile(
    r"^(?P<key>[^#\s][^\s=]*)\s*=\s*[\"\']?(?P<value>[\w.\-]+)[\"\']?"
)
def _version_value(value) -> str | None:
    """The version a catalog entry carries, or None when it carries none.

    A version is written either as a string (`kotlin = "2.4.10"`) or as a table
    with a constraint (`kotlin = { strictly = "2.4.10" }`). The strict
    constraint decides: `prefer` is a soft wish, and a table that carries both
    has to be compared against the strict one.
    """
    if isinstance(value, str):
        return value
    if isinstance(value, dict):
        for constraint in ("strictly", "require", "prefer"):
            candidate = value.get(constraint)
            if isinstance(candidate, str):
                return candidate
    return None


def _catalog_versions(workspace: Path) -> dict[str, str]:
    """version key -> value, from the [versions] table of the catalog.

    The catalog is TOML, and it is read as TOML. A hand-written parser reads
    the forms its author thought of and misses the rest — a comment behind the
    `[versions]` header, a single-quoted value — and those misses are not
    cosmetic: a `[versions]` table the parser does not see is an empty
    catalog, and the gate then reports the catalog as having no versions at
    all. A catalog that is not valid TOML is a gate failure with a message,
    not a traceback.
    """
    catalog = workspace / "gradle" / "libs.versions.toml"
    if not catalog.is_file():
        return {}

    try:
        with catalog.open("rb") as handle:
            data = tomllib.load(handle)
    except tomllib.TOMLDecodeError as exc:
        print(
            f"ERROR: {catalog} is not valid TOML: {exc} — the gate cannot read the "
            "catalog, so it cannot say whether the versions agree.",
            file=sys.stderr,
        )
        return {}

    # Only the [versions] table holds versions. The other tables hold
    # libraries, bundles and plugins, and their entries are tables of their
    # own — reading them as versions would make the gate compare a plugin id
    # against a dependency version.
    section = data.get("versions")
    if not isinstance(section, dict):
        return {}

    versions: dict[str, str] = {}
    for key, value in section.items():
        text = _version_value(value)
        if text is not None:
            versions[key] = text
    return versions


def _settings_plugin_drift(workspace: Path):
    """settings-applied plugin versions must equal their catalog entry."""
    settings = workspace / "settings.gradle.kts"
    if not settings.is_file():
        return []
    versions = _catalog_versions(workspace)
    if not versions:
        print(
            "ERROR: gradle/libs.versions.toml not found or has no [versions] entries — "
            "the settings-plugin drift check would pass vacuously.",
            file=sys.stderr,
        )
        return [(settings, "no catalog versions to compare against")]

    out: list[tuple[Path, str]] = []
    for m in SETTINGS_PLUGIN_RE.finditer(settings.read_text(encoding="utf-8")):
        plugin_id = m.group("id")
        key = SETTINGS_PLUGIN_CATALOG_KEYS.get(plugin_id)
        if key is None:
            continue
        expected = versions.get(key)
        if expected is None:
            out.append((settings, f"{plugin_id}: no `{key}` entry in the catalog"))
        elif expected != m.group("version"):
            out.append((
                settings,
                f"{plugin_id} version {m.group('version')} != libs.versions.toml "
                f"{key} = \"{expected}\"",
            ))
    return out


def _root_plugins_drift(workspace: Path):
    """B2: root build.gradle.kts plugin literals must match catalog entries."""
    root_gradle = workspace / "build.gradle.kts"
    if not root_gradle.is_file():
        return []
    versions = _catalog_versions(workspace)
    if not versions:
        return [(root_gradle, "no catalog versions to compare against")]

    # Extract the plugins {} block
    content = root_gradle.read_text(encoding="utf-8")
    block_m = re.search(r"^plugins\s*\{(.*?)\n\}", content, re.MULTILINE | re.DOTALL)
    if not block_m:
        return []
    block = block_m.group(1)

    out: list[tuple[Path, str]] = []
    for m in ROOT_PLUGINS_RE.finditer(block):
        plugin_id = m.group("id")
        key = ROOT_PLUGINS_CATALOG_KEYS.get(plugin_id)
        if key is None:
            continue
        expected = versions.get(key)
        if expected is None:
            out.append((root_gradle, f"{plugin_id}: no `{key}` entry in the catalog"))
        elif expected != m.group("version"):
            out.append((
                root_gradle,
                f"{plugin_id} version {m.group('version')} != libs.versions.toml "
                f"{key} = \"{expected}\"",
            ))
    return out


def _gradle_properties_duplication(workspace: Path):
    """The version catalog owns these versions; gradle.properties must not repeat them."""
    props = workspace / "gradle.properties"
    if not props.is_file():
        return []

    content = props.read_text(encoding="utf-8")
    out: list[tuple[Path, str]] = []
    for line in content.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        m = GRADLE_PROPS_VERSION_RE.match(line)
        if not m:
            continue
        key = m.group("key")
        if not key.startswith(GRADLE_PROPS_FORBIDDEN_PREFIX):
            continue
        catalog_key = GRADLE_PROPS_CATALOG_KEYS.get(key)
        catalog = f"libs.versions.toml {catalog_key}" if catalog_key else "libs.versions.toml"
        out.append((
            props,
            f"{key}={m.group('value')} duplicates {catalog} — "
            "the catalog is the single source of truth; delete the property",
        ))
    return out


def _catalog_readable(workspace: Path):
    """The catalog must be there and must declare versions — a gate that compares nothing passes vacuously.

    Every check in this gate reads the catalog, and a catalog the gate cannot
    read is a catalog with nothing to compare against. That is a failure of the
    GATE, not a clean tree: the checks would report no violations, and the
    report would say the versions agree when nobody compared them.
    """
    catalog = workspace / "gradle" / "libs.versions.toml"
    if not catalog.is_file():
        return [(catalog, "no catalog versions to compare against — the catalog is missing")]
    if not _catalog_versions(workspace):
        return [(catalog, "no catalog versions to compare against — the catalog declares none")]
    return []


def main() -> int:
    # Parse: flags anywhere, path is the first non-flag argument.
    args = sys.argv[1:]
    quiet = "--quiet" in args
    positional = [a for a in args if not a.startswith("--")]
    workspace = Path(positional[0] if positional else ".")

    gradle_files = [
        f
        for f in workspace.rglob("*.gradle.kts")
        if not any(p in str(f) for p in EXCLUDE_PREFIXES)
    ]

    if len(gradle_files) < MIN_SCAN:
        print(
            f"ERROR: only {len(gradle_files)} *.gradle.kts files scanned — "
            f"path resolution is broken (expected ≥{MIN_SCAN}). "
            "The gate would pass on zero files.",
            file=sys.stderr,
        )
        return 2

    def _is_comment_match(text: str, m: re.Match[str]) -> bool:
        """A literal inside a comment is not a dependency declaration."""
        line_start = text.rfind("\n", 0, m.start()) + 1
        prefix = text[line_start:m.start()].lstrip()
        return prefix.startswith("//") or prefix.startswith("*") or prefix.startswith("/*")

    violations: list[tuple[Path, str]] = []
    for f in gradle_files:
        content = f.read_text()
        for m in LITERAL_RE.finditer(content):
            if _is_comment_match(content, m):
                continue
            violations.append((f, m.group(0)))

    violations.extend(_settings_plugin_drift(workspace))
    violations.extend(_root_plugins_drift(workspace))
    violations.extend(_gradle_properties_duplication(workspace))
    violations.extend(_catalog_readable(workspace))

    if not violations:
        if not quiet:
            print(
                f"OK: scanned {len(gradle_files)} files, 0 hardcoded version literals, "
                "no duplicated version properties, the catalog is readable."
            )
        return 0

    print(f"Found {len(violations)} version problem(s) in {len(gradle_files)} scanned files:")
    for path, lit in violations:
        try:
            rel = path.relative_to(workspace)
        except ValueError:
            rel = path
        print(f"  {rel}: {lit}")
    print(
        "\nFix: add the library to gradle/libs.versions.toml and reference it via "
        "libs.*, delete the version property from gradle.properties, and — if the "
        "message is about the catalog itself — make sure it declares the versions."
    )
    return 1


if __name__ == "__main__":
    sys.exit(main())
