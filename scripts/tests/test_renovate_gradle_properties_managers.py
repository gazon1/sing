"""Real Renovate CLI checks for this repo's dependency automation.

These tests run the actual Renovate CLI (same container image family used for
manual validation in this repo) against throwaway local git fixtures. They do
not re-implement Renovate's regex matching in Python as the proof: Renovate
itself extracts dependencies and reports updates.

The extraction proof runs Renovate in `--dry-run=extract` mode. That mode
answers exactly the question the proof asks — which dependencies does the
configuration extract — and it answers it without touching the network. The
lookup mode answers a different question (which dependencies HAVE an update),
and it answers it only for the dependencies whose registry lookup succeeded:
a dep whose lookup fails disappears from the output instead of failing the
proof. A registry that is slow or unreachable then turns the proof into a
network measurement. The extraction mode has no such hole: every extracted
dep is reported, so the assertion sees the full set.

Local runs skip when podman/docker or the configured Renovate image is not
available. CI/GitHub Actions runs fail (not skip) when the runtime is missing,
because the Renovate image must be pre-pulled by CI before
`python3 -m unittest discover -s scripts/tests`.
"""

from __future__ import annotations

import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
RENOVATE_JSON = ROOT / "renovate.json"
GRADLE_PROPERTIES = ROOT / "gradle.properties"
CONTAINER_RUNTIME = shutil.which("podman") or shutil.which("docker")
# Pinned Renovate CLI version used for real-behavior config extraction tests.
# Keep in sync with .github/workflows/ci.yml pre-pull step.
RENOVATE_IMAGE = os.environ.get("RENOVATE_IMAGE", "docker.io/renovate/renovate:43.288.0")
RENOVATE_VERSION = os.environ.get("RENOVATE_VERSION", "43.288.0")

EXPECTED_GRADLE_PROPERTY_MANAGERS = {
    "agpVersion": {
        "depName": "com.android.application:com.android.application.gradle.plugin",
        "datasource": "maven",
        "registryUrls": ["https://dl.google.com/dl/android/maven2"],
        "versioning": "gradle",
    },
    "kspVersion": {
        "depName": "com.google.devtools.ksp:com.google.devtools.ksp.gradle.plugin",
        "datasource": "maven",
        "versioning": "gradle",
    },
    "koinCompilerPluginVersion": {
        "depName": "io.insert-koin:koin-compiler-gradle-plugin",
        "datasource": "maven",
        "versioning": "gradle",
    },
    "koverVersion": {
        "depName": "org.jetbrains.kotlinx.kover.aggregation:org.jetbrains.kotlinx.kover.aggregation.gradle.plugin",
        "datasource": "maven",
        "versioning": "gradle",
    },
}


def _container_runtime_available() -> bool:
    return bool(CONTAINER_RUNTIME)


def _image_available() -> bool:
    if not _container_runtime_available():
        return False
    result = subprocess.run(
        [CONTAINER_RUNTIME, "image", "exists", RENOVATE_IMAGE],
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode == 0:
        return True
    # docker/podman CLI shapes differ; also accept inspect success.
    inspect = subprocess.run(
        [CONTAINER_RUNTIME, "image", "inspect", RENOVATE_IMAGE],
        capture_output=True,
        text=True,
        check=False,
    )
    return inspect.returncode == 0


def _renovate_runtime_skip_reason() -> str | None:
    if not _container_runtime_available():
        return "container runtime (podman/docker) is not on PATH"
    if not _image_available():
        return f"Renovate image not present locally: {RENOVATE_IMAGE}"
    return None


def _require_renovate_runtime() -> None:
    reason = _renovate_runtime_skip_reason()
    if reason is None:
        return
    # CI must not silently skip: the CI job pre-pulls the pinned image.
    # Local runs may skip when the runtime/image is not installed.
    if os.environ.get("CI") or os.environ.get("GITHUB_ACTIONS"):
        raise AssertionError(
            "Renovate CLI verification is required in CI but cannot run: "
            f"{reason}. Pre-pull {RENOVATE_IMAGE} before running scripts/tests."
        )
    raise unittest.SkipTest(reason)


def _run(
    cmd: list[str], *, cwd: pathlib.Path | None = None, timeout: int = 300
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd, cwd=cwd, capture_output=True, text=True, check=False, timeout=timeout
    )


def _make_fixture_dir(td: str) -> pathlib.Path:
    fixture = pathlib.Path(td)
    # Podman runs the container as a different uid; the bind-mounted fixture
    # must be traversable/readable.
    fixture.chmod(0o755)
    return fixture


def _write_fixture_file(path: pathlib.Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    # Make parent dirs traversable for the container user (rootless podman).
    cur = path.parent
    while True:
        try:
            cur.chmod(0o755)
        except OSError:
            pass
        if cur == cur.parent:
            break
        # stop at filesystem root / temp root best-effort
        if cur.name == "":
            break
        cur = cur.parent
    path.write_text(content, encoding="utf-8")
    path.chmod(0o644)


def _init_git_repo(path: pathlib.Path) -> None:
    for cmd in (
        ["git", "init", "-q"],
        ["git", "config", "user.email", "test@example.invalid"],
        ["git", "config", "user.name", "Test"],
        ["git", "add", "-A"],
        ["git", "commit", "-q", "-m", "init"],
    ):
        result = _run(cmd, cwd=path)
        if result.returncode != 0:
            raise AssertionError(
                f"command failed: {cmd}\nstdout:\n{result.stdout}\nstderr:\n{result.stderr}"
            )
    # Make .git readable by container user too. A file can disappear between
    # the walk and the chmod — git's background maintenance removes its own
    # lock files — so a missing file is not a failure of the fixture.
    for root, dirs, files in os.walk(path):
        root_path = pathlib.Path(root)
        _chmod(root_path, 0o755)
        for d in dirs:
            _chmod(root_path / d, 0o755)
        for f in files:
            _chmod(root_path / f, 0o644)


def _chmod(path: pathlib.Path, mode: int) -> None:
    try:
        path.chmod(mode)
    except FileNotFoundError:
        pass


def _run_renovate_local(
    fixture: pathlib.Path, *, enabled_managers: list[str], dry_run: str = "lookup"
) -> dict:
    output = fixture / "renovate-output.jsonl"
    cmd = [
        CONTAINER_RUNTIME,
        "run",
        "--rm",
        "-e",
        "LOG_LEVEL=debug",
        "-e",
        "LOG_FORMAT=json",
        "-e",
        "RENOVATE_CONFIG_FILE=/usr/src/app/renovate.json",
        "-v",
        f"{fixture}:/usr/src/app:Z",
        "-w",
        "/usr/src/app",
        RENOVATE_IMAGE,
        "renovate",
        "--platform=local",
        "--repository-cache=reset",
        f"--dry-run={dry_run}",
        "--onboarding=false",
        "--require-config=ignored",
        f"--enabled-managers={','.join(enabled_managers)}",
    ]
    result = _run(cmd, timeout=300)
    output.write_text((result.stdout or "") + "\n" + (result.stderr or ""), encoding="utf-8")
    if result.returncode != 0:
        raise AssertionError(
            "Renovate CLI failed\n"
            f"command: {' '.join(cmd)}\n"
            f"exit: {result.returncode}\n"
            f"output tail:\n{output.read_text(encoding='utf-8')[-4000:]}"
        )
    return _parse_renovate_jsonl(output)


def _parse_renovate_jsonl(path: pathlib.Path) -> dict:
    messages = []
    package_files = None
    extracted = None
    for raw in path.read_text(encoding="utf-8", errors="replace").splitlines():
        raw = raw.strip()
        if not raw.startswith("{"):
            continue
        try:
            obj = json.loads(raw)
        except json.JSONDecodeError:
            continue
        messages.append(obj)
        msg = obj.get("msg")
        # The extraction result: every dependency the managers extracted,
        # independent of whether a registry lookup later succeeded.
        if msg == "Extracted dependencies":
            found = obj.get("packageFiles")
            if isinstance(found, dict):
                extracted = found
        if msg == "packageFiles with updates":
            cfg = obj.get("config", {})
            if cfg:
                package_files = cfg
            elif package_files is None:
                package_files = cfg
        # Renovate 43 may emit extracted dependencies under a different message.
        if isinstance(obj.get("config"), dict) and "regex" in obj.get("config", {}):
            cfg = obj["config"]
            regex = cfg.get("regex")
            if isinstance(regex, list) and regex:
                first = regex[0] if isinstance(regex[0], dict) else {}
                deps = first.get("deps")
                # Only accept extracted-dep shapes (depName/currentValue), not config echoes.
                if (
                    isinstance(deps, list)
                    and deps
                    and isinstance(deps[0], dict)
                    and "depName" in deps[0]
                ):
                    package_files = cfg
        # Some versions emit `packageFiles` (list) in extraction summary.
        if isinstance(obj.get("packageFiles"), dict) and obj["packageFiles"].get("regex"):
            package_files = obj["packageFiles"]
    # Last-resort fallback: find any JSON object whose config.regex contains extracted deps.
    if package_files is None:
        for obj in messages:
            cfg = obj.get("config")
            if isinstance(cfg, dict) and isinstance(cfg.get("regex"), list) and cfg["regex"]:
                first = cfg["regex"][0]
                deps = first.get("deps") if isinstance(first, dict) else None
                if (
                    isinstance(deps, list)
                    and deps
                    and isinstance(deps[0], dict)
                    and "depName" in deps[0]
                ):
                    package_files = cfg
                    break
            if isinstance(obj.get("regex"), list) and obj["regex"]:
                first = obj["regex"][0]
                deps = first.get("deps") if isinstance(first, dict) else None
                if (
                    isinstance(deps, list)
                    and deps
                    and isinstance(deps[0], dict)
                    and "depName" in deps[0]
                ):
                    package_files = {"regex": obj["regex"]}
                    break
    return {"messages": messages, "packageFiles": package_files, "extracted": extracted}


def _gradle_property_deps(package_files: dict | None) -> list[dict]:
    if not package_files:
        return []
    deps = []
    for pkg in package_files.get("regex", []):
        package_file = pkg.get("packageFile") or ""
        if package_file == "gradle.properties" or package_file.endswith("/gradle.properties"):
            deps.extend(pkg.get("deps", []))
    # Deduplicate: Renovate can emit the same extracted dep more than once in
    # packageFiles-with-updates output depending on internal grouping.
    seen = set()
    unique = []
    for dep in deps:
        key = (
            dep.get("depName"),
            dep.get("currentValue"),
            dep.get("packageName"),
            dep.get("replaceString"),
            dep.get("newValue"),
        )
        if key in seen:
            continue
        seen.add(key)
        unique.append(dep)
    return unique


def _dep_by_name(deps: list[dict]) -> dict[str, dict]:
    by_name = {}
    for dep in deps:
        by_name[dep["depName"]] = dep
    return by_name


class RenovateGradlePropertiesManagersTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        _require_renovate_runtime()

    def test_custom_regex_extracts_only_four_gradle_properties_with_real_renovate(self) -> None:
        config = json.loads(RENOVATE_JSON.read_text(encoding="utf-8"))

        with tempfile.TemporaryDirectory() as td:
            fixture = _make_fixture_dir(td)
            _write_fixture_file(fixture / "renovate.json", json.dumps(config))
            _write_fixture_file(
                fixture / "gradle.properties",
                "\n".join(
                    [
                        "# comment should not be extracted",
                        "agpVersion=9.4.1",
                        "kspVersion=2.3.16",
                        "koinCompilerPluginVersion=1.3.0-Beta1",
                        "koverVersion=0.9.11",
                        "wireVersion=7.2.2",
                        "# agpVersion=0.0.0",
                        "otherVersion=1.2.3",
                        "kspVersionExtra=9.9.9",
                        "notAgpVersion=1.0.0",
                        "",
                    ]
                ),
            )
            _init_git_repo(fixture)

            # Extract-only mode: the proof is what the configuration extracts,
            # and extraction needs no registry. See the module docstring for
            # why the lookup mode is the wrong instrument for this claim.
            parsed = _run_renovate_local(
                fixture, enabled_managers=["custom.regex"], dry_run="extract"
            )
            package_files = parsed["extracted"]
            deps = _gradle_property_deps(package_files)

        by_dep_name = _dep_by_name(deps)
        self.assertEqual(
            set(
                EXPECTED_GRADLE_PROPERTY_MANAGERS[e]["depName"]
                for e in EXPECTED_GRADLE_PROPERTY_MANAGERS
            ),
            set(by_dep_name),
            f"unexpected extracted deps: {sorted(by_dep_name)}",
        )
        self.assertEqual(4, len(deps), f"expected exactly 4 extracted deps, got {deps}")

        expected_values = {
            "agpVersion": "9.4.1",
            "kspVersion": "2.3.16",
            "koinCompilerPluginVersion": "1.3.0-Beta1",
            "koverVersion": "0.9.11",
        }
        for prop, expected in EXPECTED_GRADLE_PROPERTY_MANAGERS.items():
            dep = by_dep_name[expected["depName"]]
            package_file = dep.get("packageFile") or ""
            # Renovate 43+ can omit packageFile on individual dep objects in
            # packageFiles-with-updates; the manager-level packageFile is asserted
            # by _gradle_property_deps() selection.
            if package_file:
                self.assertTrue(package_file.endswith("gradle.properties"), package_file)
            self.assertEqual(expected["datasource"], dep.get("datasource"))
            self.assertEqual(expected["versioning"], dep.get("versioning"))
            self.assertEqual(
                expected_values[prop], dep.get("currentValue"), f"{prop} currentValue mismatch"
            )
            if "registryUrls" in expected:
                self.assertEqual(expected["registryUrls"], dep.get("registryUrls"))
            else:
                self.assertNotIn("registryUrls", dep)
            replace = dep.get("replaceString") or ""
            self.assertIn(f"{prop}=", replace, f"replaceString must target {prop}: {dep}")
            self.assertIn(
                expected_values[prop],
                replace,
                f"replaceString must include current value for {prop}: {dep}",
            )
            self.assertNotIn("otherVersion", replace)
            self.assertNotIn("kspVersionExtra", replace)

        # Negative: decoys / unrelated properties must not be extracted.
        extracted_names = set(by_dep_name)
        self.assertNotIn("com.squareup.wire:wire", extracted_names)
        self.assertNotIn("wireVersion", extracted_names)
        self.assertTrue(all("otherVersion" not in name.lower() for name in extracted_names))
        self.assertTrue(all("kspversionextra" not in name.lower() for name in extracted_names))
        # No unrelated gradle.properties key should be targeted by replaceString.
        for dep in deps:
            replace = dep.get("replaceString") or ""
            self.assertRegex(
                replace, r"^(agpVersion|kspVersion|koinCompilerPluginVersion|koverVersion)="
            )
            # Prove point replacement shape: only the key/value token is selected.
            self.assertNotIn("\n", replace)
            self.assertLessEqual(replace.count("="), 1)
            self.assertFalse(replace.startswith("#"), replace)

        # Point-replacement proof using real Renovate output: replacing the
        # extracted replaceString changes only that property line. This proves
        # "change one property -> only that property changes" for all 4.
        original = """# comment should not be extracted
agpVersion=9.4.1
kspVersion=2.3.16
koinCompilerPluginVersion=1.3.0-Beta1
koverVersion=0.9.11
wireVersion=7.2.2
# agpVersion=0.0.0
otherVersion=1.2.3
kspVersionExtra=9.9.9
notAgpVersion=1.0.0
"""
        for prop, expected in EXPECTED_GRADLE_PROPERTY_MANAGERS.items():
            dep = by_dep_name[expected["depName"]]
            replace = dep.get("replaceString") or ""
            self.assertTrue(replace)
            self.assertEqual(
                1, original.count(replace), f"replaceString must match exactly once for {prop}"
            )
            bumped = original.replace(replace, f"{prop}=999.999.999", 1)
            self.assertNotEqual(original, bumped)
            # only the target line changes
            orig_lines = original.splitlines()
            bumped_lines = bumped.splitlines()
            self.assertEqual(len(orig_lines), len(bumped_lines))
            changed = [(o, b) for o, b in zip(orig_lines, bumped_lines) if o != b]
            self.assertEqual(1, len(changed), f"{prop} changed more than one line: {changed}")
            self.assertEqual(f"{prop}={expected_values[prop]}", changed[0][0])
            self.assertEqual(f"{prop}=999.999.999", changed[0][1])
            # other 3 target properties remain unchanged
            for other_prop, other_value in expected_values.items():
                if other_prop == prop:
                    continue
                self.assertIn(f"{other_prop}={other_value}", bumped.splitlines())

    def test_repo_renovate_config_covers_expected_managers_and_policies(self) -> None:
        config = json.loads(RENOVATE_JSON.read_text(encoding="utf-8"))
        self.assertEqual(["dev"], config.get("baseBranches"))
        self.assertEqual(["before 6am on monday"], config.get("schedule"))
        self.assertEqual(10, config.get("prConcurrentLimit"))

        managers = set(config.get("enabledManagers", []))
        for required in {
            "gradle",
            "gradle-wrapper",
            "github-actions",
            "custom.regex",
            "npm",
            "pep621",
            "mise",
        }:
            self.assertIn(required, managers)
        self.assertNotIn("pip_requirements", managers)
        self.assertNotIn("pip_setup", managers)
        self.assertNotIn("poetry", managers)
        self.assertNotIn("pipenv", managers)

        # Renovate runs via GitHub App (no self-hosted workflow/token in repo).
        self.assertTrue(RENOVATE_JSON.exists(), "renovate.json must exist for Renovate GitHub App")
        self.assertFalse((ROOT / ".github/workflows/renovate.yml").exists())

        rules = config.get("packageRules", [])
        kotlin_rule = next(
            r
            for r in rules
            if r.get("description", "").startswith(
                "Detekt 2.0.0-alpha.8 is compiled with Kotlin 2.5.0"
            )
        )
        self.assertEqual("<2.5.1", kotlin_rule.get("allowedVersions"))
        self.assertIn("gradle", kotlin_rule.get("matchManagers", []))

        toolchain_rule = next(r for r in rules if r.get("groupName") == "build toolchain")
        self.assertEqual(["gradle", "gradle-wrapper"], toolchain_rule.get("matchManagers"))

        gradle_props_rule = next(
            r
            for r in rules
            if "Gradle plugin versions stored in gradle.properties" in r.get("description", "")
        )
        self.assertEqual(["custom.regex"], gradle_props_rule.get("matchManagers"))
        self.assertEqual(["gradle.properties"], gradle_props_rule.get("matchFileNames"))
        self.assertIsNone(gradle_props_rule.get("groupName"))

        npm_rule = next(
            r
            for r in rules
            if r.get("matchManagers") == ["npm"] and r.get("groupName") == "node dependencies"
        )
        self.assertTrue(npm_rule.get("separateMajorMinor"))
        pep_rule = next(
            r
            for r in rules
            if r.get("matchManagers") == ["pep621"]
            and r.get("groupName") == "python scripts dependencies"
        )
        self.assertEqual(["scripts/src/pyproject.toml"], pep_rule.get("matchFileNames"))
        self.assertTrue(pep_rule.get("separateMajorMinor"))

        custom = config.get("customManagers", [])
        self.assertEqual(4, len(custom))
        by_dep = {m["depNameTemplate"]: m for m in custom}
        self.assertEqual(
            set(
                EXPECTED_GRADLE_PROPERTY_MANAGERS[e]["depName"]
                for e in EXPECTED_GRADLE_PROPERTY_MANAGERS
            ),
            set(by_dep),
        )
        for prop, expected in EXPECTED_GRADLE_PROPERTY_MANAGERS.items():
            manager = by_dep[expected["depName"]]
            self.assertEqual(["(^|/)gradle\\.properties$"], manager.get("fileMatch"))
            self.assertEqual("maven", manager.get("datasourceTemplate"))
            self.assertEqual("gradle", manager.get("versioningTemplate"))
            self.assertEqual(
                [f"(?m)^{prop}=(?<currentValue>[^\\s#]+)\\s*$"], manager.get("matchStrings")
            )
            if "registryUrls" in expected:
                self.assertEqual(expected["registryUrls"][0], manager.get("registryUrlTemplate"))
            else:
                self.assertNotIn("registryUrlTemplate", manager)

    def test_repo_gradle_properties_still_has_single_source_versions(self) -> None:
        props = GRADLE_PROPERTIES.read_text(encoding="utf-8")
        for key in EXPECTED_GRADLE_PROPERTY_MANAGERS:
            matches = [line for line in props.splitlines() if line.startswith(f"{key}=")]
            self.assertEqual(1, len(matches), f"{key} must exist exactly once")


class RenovateNodePythonManagersTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        _require_renovate_runtime()

    def test_npm_and_pep621_extract_real_repo_manifests(self) -> None:
        config = json.loads(RENOVATE_JSON.read_text(encoding="utf-8"))

        with tempfile.TemporaryDirectory() as td:
            fixture = _make_fixture_dir(td)
            _write_fixture_file(fixture / "renovate.json", json.dumps(config))
            # Minimal realistic fixtures copied from repo manifests/lockfiles.
            _write_fixture_file(
                fixture / "package.json", (ROOT / "package.json").read_text(encoding="utf-8")
            )
            _write_fixture_file(
                fixture / "package-lock.json",
                (ROOT / "package-lock.json").read_text(encoding="utf-8"),
            )
            _write_fixture_file(
                fixture / "scripts" / "src" / "pyproject.toml",
                (ROOT / "scripts" / "src" / "pyproject.toml").read_text(encoding="utf-8"),
            )
            _write_fixture_file(
                fixture / "scripts" / "src" / "uv.lock",
                (ROOT / "scripts" / "src" / "uv.lock").read_text(encoding="utf-8"),
            )
            # A decoy file that must not be treated as a manifest by enabled managers.
            _write_fixture_file(fixture / "gradle.properties", "agpVersion=9.4.1\n")
            _init_git_repo(fixture)

            parsed = _run_renovate_local(
                fixture, enabled_managers=["npm", "pep621"], dry_run="lookup"
            )
            package_files = parsed["packageFiles"] or {}

        npm_files = package_files.get("npm", [])
        self.assertEqual(1, len(npm_files))
        npm = npm_files[0]
        self.assertEqual("package.json", npm.get("packageFile"))
        self.assertIn("package-lock.json", npm.get("lockFiles") or [])
        npm_dep_names = {d.get("depName") for d in npm.get("deps", [])}
        for expected in {
            "@commitlint/cli",
            "@commitlint/config-conventional",
            "@semantic-release/commit-analyzer",
            "@semantic-release/github",
            "@semantic-release/release-notes-generator",
            "semantic-release",
        }:
            self.assertIn(expected, npm_dep_names)
        # node runtime is managed by mise.toml (mise manager), not npm engines.
        node_deps = [d for d in npm.get("deps", []) if d.get("depName") == "node"]
        self.assertTrue(
            all(d.get("skipReason") == "disabled" for d in node_deps),
            f"npm node dep should be disabled when present: {node_deps}",
        )

        pep_files = package_files.get("pep621", [])
        self.assertEqual(1, len(pep_files))
        pep = pep_files[0]
        self.assertEqual("scripts/src/pyproject.toml", pep.get("packageFile"))
        # Renovate 43 reports uv.lock for pep621 projects when uv.lock is present.
        lock_files = pep.get("lockFiles") or []
        self.assertTrue(
            any(lf == "uv.lock" or lf.endswith("/uv.lock") for lf in lock_files),
            f"expected uv.lock to be reported, got {lock_files}",
        )
        pep_dep_names = {d.get("depName") for d in pep.get("deps", [])}
        for expected in {"click", "loguru", "pyyaml", "pydantic", "pglast", "pillow", "GitPython"}:
            self.assertIn(expected, pep_dep_names)

        # Isolation: no Gradle/custom manager output in this run.
        self.assertNotIn("gradle", package_files)
        self.assertNotIn("regex", package_files)

    def test_npm_and_pep621_do_not_extract_gradle_properties_fixture(self) -> None:
        config = json.loads(RENOVATE_JSON.read_text(encoding="utf-8"))
        with tempfile.TemporaryDirectory() as td:
            fixture = _make_fixture_dir(td)
            _write_fixture_file(fixture / "renovate.json", json.dumps(config))
            _write_fixture_file(
                fixture / "gradle.properties",
                "agpVersion=9.4.1\nkspVersion=2.3.16\nkoinCompilerPluginVersion=1.3.0-Beta1\nkoverVersion=0.9.11\n",
            )
            _init_git_repo(fixture)
            parsed = _run_renovate_local(
                fixture, enabled_managers=["npm", "pep621"], dry_run="lookup"
            )
            package_files = parsed["packageFiles"] or {}
        self.assertEqual({}, package_files)


if __name__ == "__main__":
    unittest.main()
