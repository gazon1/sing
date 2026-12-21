#!/usr/bin/env python3
"""Reproducibly verify Gradle resolution for Renovate-managed plugin versions.

This checks real Gradle plugin resolution (not string replacement):
- AGP plugin marker from Google Maven
- KSP plugin marker from Maven Central / configured repos
- Koin compiler Gradle plugin direct module resolution via resolutionStrategy.useModule(...)
- Kover aggregation plugin marker

It uses versions from gradle.properties and the same pluginManagement pattern as
settings.gradle.kts. Each plugin is resolved in an isolated temp project so one
failure does not mask another.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
GRADLE_PROPERTIES = ROOT / "gradle.properties"
GW = ROOT / "gw"


def _props() -> dict[str, str]:
    out: dict[str, str] = {}
    for line in GRADLE_PROPERTIES.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        out[k.strip()] = v.strip()
    return out


CASES = [
    {
        "name": "agp",
        "property": "agpVersion",
        "plugin_id": "com.android.application",
        "coordinate": "com.android.application:com.android.application.gradle.plugin",
        "repository": "Google Maven (pluginManagement google())",
        "resolution": "plugin marker / pluginManagement.plugins default",
        "build_plugin": 'id("com.android.application") apply false',
    },
    {
        "name": "ksp",
        "property": "kspVersion",
        "plugin_id": "com.google.devtools.ksp",
        "coordinate": "com.google.devtools.ksp:com.google.devtools.ksp.gradle.plugin",
        "repository": "Maven repositories configured in settings.gradle.kts",
        "resolution": "plugin marker / pluginManagement.plugins default",
        "build_plugin": 'id("com.google.devtools.ksp") apply false',
    },
    {
        "name": "koin-compiler",
        "property": "koinCompilerPluginVersion",
        "plugin_id": "io.insert-koin.compiler.plugin",
        "coordinate": "io.insert-koin:koin-compiler-gradle-plugin",
        "repository": "Maven repositories configured in settings.gradle.kts",
        "resolution": "direct module via resolutionStrategy.useModule(...)",
        "build_plugin": 'id("io.insert-koin.compiler.plugin") apply false',
    },
    {
        "name": "kover",
        "property": "koverVersion",
        "plugin_id": "org.jetbrains.kotlinx.kover.aggregation",
        "coordinate": "org.jetbrains.kotlinx.kover.aggregation:org.jetbrains.kotlinx.kover.aggregation.gradle.plugin",
        "repository": "Maven repositories configured in settings.gradle.kts",
        "resolution": "plugin marker / pluginManagement.plugins default",
        "build_plugin": 'id("org.jetbrains.kotlinx.kover.aggregation") apply false',
    },
]


def _settings(props: dict[str, str]) -> str:
    agp = props["agpVersion"]
    ksp = props["kspVersion"]
    koin = props["koinCompilerPluginVersion"]
    kover = props["koverVersion"]
    return f"""pluginManagement {{
    repositories {{
        google {{
            mavenContent {{
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }}
        }}
        maven {{
            name = "MavenCentralGoogleMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }}
        mavenCentral()
        gradlePluginPortal()
    }}
    plugins {{
        id("com.android.application").version("{agp}").apply(false)
        id("com.google.devtools.ksp").version("{ksp}").apply(false)
        id("io.insert-koin.compiler.plugin").version("{koin}").apply(false)
        id("org.jetbrains.kotlinx.kover.aggregation").version("{kover}").apply(false)
    }}
    resolutionStrategy {{
        eachPlugin {{
            if (requested.id.id == "io.insert-koin.compiler.plugin") {{
                useModule("io.insert-koin:koin-compiler-gradle-plugin:{koin}")
            }}
        }}
    }}
}}
rootProject.name = "renovate-plugin-resolution-probe"
"""


def _run_case(case: dict[str, str], props: dict[str, str]) -> tuple[bool, str]:
    version = props.get(case["property"])
    if not version:
        return False, f"missing {case['property']} in gradle.properties"
    with tempfile.TemporaryDirectory(prefix=f"renovate-plugin-{case['name']}-") as td:
        probe = pathlib.Path(td)
        (probe / "gradle.properties").write_text(
            "".join(f"{k}={props[k]}\n" for k in ["agpVersion", "kspVersion", "koinCompilerPluginVersion", "koverVersion"]),
            encoding="utf-8",
        )
        (probe / "settings.gradle.kts").write_text(_settings(props), encoding="utf-8")
        (probe / "build.gradle.kts").write_text(
            f"plugins {{\n    {case['build_plugin']}\n}}\n",
            encoding="utf-8",
        )
        cmd = [str(GW), "help"]
        env = os.environ.copy()
        # Keep probe isolated from unrelated daemon state as much as ./gw allows.
        result = subprocess.run(
            cmd,
            cwd=probe,
            capture_output=True,
            text=True,
            env=env,
            timeout=900,
            check=False,
        )
        out = (result.stdout or "") + "\n" + (result.stderr or "")
        tail = "\n".join(out.splitlines()[-25:])
        if result.returncode == 0:
            return True, f"OK {case['name']} {case['coordinate']} version={version} ({case['resolution']})"
        return False, (
            f"FAIL {case['name']} {case['coordinate']} version={version} ({case['resolution']})\n"
            f"command: {' '.join(cmd)}\n"
            f"exit: {result.returncode}\n"
            f"tail:\n{tail}"
        )


def main() -> int:
    if not GW.exists():
        print(f"ERROR: ./gw not found at {GW}", file=sys.stderr)
        return 2
    props = _props()
    failures: list[str] = []
    for case in CASES:
        ok, msg = _run_case(case, props)
        print(msg)
        if not ok:
            failures.append(case["name"])
    if failures:
        print(f"\nFAILED plugins: {', '.join(failures)}", file=sys.stderr)
        return 1
    print("\nAll four Renovate-managed Gradle plugin artifacts resolved successfully.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
