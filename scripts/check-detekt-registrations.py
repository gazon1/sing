#!/usr/bin/env python3
"""check-detekt-registrations.py — validate the custom detekt rule registry.

Why this exists (2026-09-28): two agents wired NoFactoryViewModel in parallel,
each in its own branch. Both registrations were the same single line added in
different places, so the diff looked harmless and review passed. The build then
failed with `found duplicate key no-factory-viewmodel` — a duplicated YAML key
is a hard error, not a silent override.

Six invariants, all cheap to check and expensive to discover in CI:

1. No duplicate provider class in the ServiceLoader file.
2. No duplicate rule-set block in detekt.yml.
3. Every provider listed in the service file exists in the source, and every
   rule file that declares a provider is listed.
4. (2026-10-05) Every ruleSetId declared in source has a top-level block in
   detekt.yml. Invariants 1-3 all passed while two rules — no-direct-dispatchers
   and user-scoped-repository — had no config block and had therefore never run.
   A rule that is implemented, packaged and registered but absent from the config
   is invisible to every other check in this script, so it needs its own.
   (See ADR 2026-10-04-ci-test-tag-filter-and-vacuous-gates — note the name:
   an earlier draft of this comment pointed at
   2026-10-04-vacuous-verification-gates, an ADR that was never written, which is
   the kind of dangling reference the documentation gates used to catch.)
5. Every rule-set block in detekt.yml belongs to a provider (the reverse
   direction: a typo'd or renamed id would otherwise satisfy invariant 4
   vacuously and leave a block configuring nothing).
6. (2026-12-04) No module's detekt task sets `ignoreFailures = true`. The flag
   IS the mechanism: a task that sets it reports success whatever it finds, and the
   workflow that invokes it still lists the command — so the step looks
   enforced while nothing can fail it. This check used to live in the gate
   wiring harness, which proved it by mutating the build file — reading the flag
   is the whole check, and mutating the tree to learn it was a mutation of the
   tree.

The script used to be Bash. It was policy — six rules, a registry, a traversal of
the tree — and policy in a shell cannot be unit-tested. The tests now drive the
Python file.

Usage: python3 scripts/check-detekt-registrations.py
"""

from __future__ import annotations

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent

SERVICE = ROOT / "detekt-rules/src/main/resources/META-INF/services/dev.detekt.api.RuleSetProvider"
YML = ROOT / "config/detekt/detekt.yml"
SRC = ROOT / "detekt-rules/src/main/kotlin"

#: Rules whose source is kept in the tree but are intentionally unwired from
#: detekt.yml (e.g. retired per an ADR). They are excluded from the "every
#: RuleSetId must have a detekt.yml block" invariant because the whole point of
#: the retirement is to remove the block.
RETIRED_RULES = frozenset({"no-direct-clock-system"})

#: The built-in detekt sections — not provider-backed.
BUILTIN_SECTIONS = frozenset(
    {
        "config",
        "processors",
        "console-reports",
        "comments",
        "complexity",
        "coroutines",
        "empty-blocks",
        "exceptions",
        "naming",
        "performance",
        "potential-bugs",
        "style",
        # detekt 2.0.0-alpha.8 moved the "the standard library already has this"
        # rules into a ruleset of their own. It is detekt's own ruleset — the
        # block configures detekt's rules, not a custom provider's — so it belongs
        # here and not to the provider registry.
        "standard-library",
    }
)

#: The provider class declaration — the provider class name is NOT the file name
#: (NoRunBlockingRule.kt declares NoRunBlockingProvider), so the declaration is
#: read rather than derived from the file name.
PROVIDER_DECLARATION = re.compile(r"class\s+([A-Za-z0-9_]+)\s*:\s*RuleSetProvider")
RULE_SET_ID = re.compile(r'RuleSetId\("([^"]+)"\)')
TOP_LEVEL_KEY = re.compile(r"^([a-z][a-z0-9-]+):", re.MULTILINE)
IGNORE_FAILURES = re.compile(r"^\s*ignoreFailures\s*=\s*true")


class Report:
    """The findings, and the count of them."""

    def __init__(self) -> None:
        self.errors: list[str] = []

    def error(self, message: str) -> None:
        self.errors.append(message)
        print(f"ERROR: {message}")


def read(path: pathlib.Path) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return ""


def kotlin_sources() -> list[pathlib.Path]:
    if not SRC.is_dir():
        return []
    return sorted(SRC.rglob("*.kt"))


def service_entries() -> list[str]:
    """The provider classes the ServiceLoader file lists, comments aside."""
    entries = []
    for line in read(SERVICE).splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        entries.append(stripped)
    return entries


def check_duplicates_in_service(entries: list[str], report: Report) -> None:
    """Invariant 1: no duplicate provider registration."""
    seen: set[str] = set()
    duplicates: list[str] = []
    for entry in entries:
        if entry in seen and entry not in duplicates:
            duplicates.append(entry)
        seen.add(entry)
    for entry in duplicates:
        report.error(f"duplicate provider in RuleSetProvider: {entry}")


def check_duplicate_rule_set_keys(report: Report) -> None:
    """Invariant 2: no duplicate rule-set blocks in detekt.yml."""
    keys = TOP_LEVEL_KEY.findall(read(YML))
    seen: set[str] = set()
    duplicates: list[str] = []
    for key in keys:
        if key in seen and key not in duplicates:
            duplicates.append(key)
        seen.add(key)
    for key in duplicates:
        report.error(f"duplicate rule-set key in detekt.yml: {key}")


def check_providers_resolve(
    entries: list[str], sources: list[pathlib.Path], report: Report
) -> None:
    """Invariant 3a: every listed provider class exists in the source."""
    text = "\n".join(read(path) for path in sources)
    for fqcn in entries:
        simple = fqcn.rsplit(".", 1)[-1]
        if not re.search(rf"class\s+{re.escape(simple)}\b", text):
            report.error(
                f"RuleSetProvider lists {fqcn} but no such class exists in detekt-rules/src"
            )


def check_providers_are_listed(
    sources: list[pathlib.Path], entries: list[str], report: Report
) -> None:
    """Invariant 3b: every provider class declared in the source is listed."""
    listed = set(entries)
    for path in sources:
        text = read(path)
        package = ""
        for line in text.splitlines():
            if line.startswith("package "):
                package = line[len("package ") :].strip()
                break
        if not package:
            continue
        for provider in PROVIDER_DECLARATION.findall(text):
            fqcn = f"{package}.{provider}"
            if fqcn not in listed:
                report.error(
                    f"provider not registered: {fqcn} (add it to "
                    "META-INF/services/dev.detekt.api.RuleSetProvider)"
                )


def check_rule_set_ids_have_blocks(sources: list[pathlib.Path], report: Report) -> None:
    """Invariant 4: every ruleSetId a provider returns has a block in detekt.yml.

    detekt resolves config by rule-set id. A provider whose id has no block
    loads with default config — which for a custom rule means "runs with
    whatever the rule hardcodes", or silently not at all.
    """
    yml = read(YML)
    for path in sources:
        text = read(path)
        for rule_set_id in sorted(set(RULE_SET_ID.findall(text))):
            if rule_set_id in RETIRED_RULES:
                continue
            if not re.search(rf"^{re.escape(rule_set_id)}:", yml, re.MULTILINE):
                report.error(
                    f"rule-set '{rule_set_id}' ({path.name}) has no block in "
                    "config/detekt/detekt.yml — the rule never runs"
                )


def check_rule_set_blocks_have_providers(sources: list[pathlib.Path], report: Report) -> None:
    """Invariant 5: every rule-set block in detekt.yml belongs to a provider."""
    text = "\n".join(read(path) for path in sources)
    for key in sorted(set(TOP_LEVEL_KEY.findall(read(YML)))):
        if key in BUILTIN_SECTIONS:
            continue
        if not re.search(rf'RuleSetId\("{re.escape(key)}"\)', text):
            report.error(f"detekt.yml block '{key}' has no provider declaring that rule-set id")


def check_no_ignored_detekt_failures(report: Report) -> None:
    """Invariant 6: no module's detekt task sets `ignoreFailures = true`."""
    for build in sorted(ROOT.rglob("build.gradle.kts")):
        parts = build.relative_to(ROOT).parts
        if "build" in parts or parts and parts[0] == "build-investigation":
            continue
        for number, line in enumerate(read(build).splitlines(), start=1):
            if IGNORE_FAILURES.match(line):
                report.error(
                    f"{build.relative_to(ROOT)}:{number} sets `ignoreFailures = true`, "
                    "so the task cannot fail a build — an invoked task that cannot "
                    "fail is the same defect as a task nothing invokes"
                )


def main() -> int:
    report = Report()
    for path in (SERVICE, YML):
        if not path.is_file():
            report.error(f"missing {path.relative_to(ROOT)}")
            print("")
            print(f"check-detekt-registrations.py: {len(report.errors)} error(s)")
            return 1
    entries = service_entries()
    sources = kotlin_sources()
    check_duplicates_in_service(entries, report)
    check_duplicate_rule_set_keys(report)
    check_providers_resolve(entries, sources, report)
    check_providers_are_listed(sources, entries, report)
    check_rule_set_ids_have_blocks(sources, report)
    check_rule_set_blocks_have_providers(sources, report)
    check_no_ignored_detekt_failures(report)
    if report.errors:
        print("")
        print(
            f"check-detekt-registrations.py: {len(report.errors)} error(s) "
            f"({len(entries)} registered provider(s))"
        )
        return 1
    print(
        f"check-detekt-registrations.py: OK — {len(entries)} provider(s), no duplicates, "
        "all resolvable"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
