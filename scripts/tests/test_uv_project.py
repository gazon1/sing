"""The repository's Python tools are one reproducible uv project.

The lockfile is the dependency source. A built wheel must carry every runtime
package and the traceability scenarios, because editable installs hide missing
subpackages and package data that a released wheel does not contain.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import tomllib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
PROJECT = ROOT / 'scripts' / 'src'
PYPROJECT = PROJECT / 'pyproject.toml'
PACKAGE_ROOTS = ('emulator', 'scanners', 'sgate', 'traceability')


def _runtime_packages() -> tuple[str, ...]:
    """Every package the wheel declares, derived from the source package tree."""
    packages = []
    for root_name in PACKAGE_ROOTS:
        root = PROJECT / root_name
        for init in root.rglob('__init__.py'):
            packages.append('.'.join(init.parent.relative_to(PROJECT).parts))
    return tuple(sorted(packages))


RUNTIME_PACKAGES = _runtime_packages()
PROJECT_SCRIPTS = tuple(tomllib.loads(PYPROJECT.read_text(encoding='utf-8'))['project']['scripts'])


class UvProjectTest(unittest.TestCase):
    def setUp(self) -> None:
        self.assertTrue(shutil.which('uv'), 'uv is required to verify the Python project')

    def test_the_lockfile_matches_pyproject(self) -> None:
        result = subprocess.run(
            ['uv', 'lock', '--check', '--project', str(PROJECT)],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=False,
        )

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_documentation_dependencies_are_a_project_group(self) -> None:
        data = tomllib.loads(PYPROJECT.read_text(encoding='utf-8'))

        self.assertEqual(['ruamel.yaml==0.19.1'], data['dependency-groups']['docs'])
        self.assertFalse(
            (ROOT / 'scripts' / 'documentation' / 'requirements.txt').exists(),
            'documentation dependencies have a second, unlocked source',
        )

    def test_just_is_the_human_command_surface(self) -> None:
        """Setup and project commands are recipes over standard tools."""
        for recipe in ('setup', 'setup-hooks', 'sgate', 'maestro', 'emulator', 'trace'):
            with self.subTest(recipe=recipe):
                result = subprocess.run(
                    ['just', '--show', recipe],
                    cwd=ROOT,
                    capture_output=True,
                    text=True,
                    check=False,
                )
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)

        setup = subprocess.run(
            ['just', '--show', 'setup'],
            cwd=ROOT,
            capture_output=True,
            text=True,
            check=True,
        ).stdout
        self.assertIn('mise install', setup)
        self.assertIn('uv sync --project scripts/src --group docs --locked', setup)

    def test_the_legacy_python_wrappers_are_gone(self) -> None:
        legacy = (
            'sg',
            'rm',
            'scripts/checkout-entry.py',
            'scripts/setup-worktree.py',
            'scripts/doctor.py',
            'scripts/ci/setup-local-tools.py',
            'scripts/ci/preflight-gate-tools.py',
            'scripts/check-git-environment.py',
        )

        self.assertEqual([], [path for path in legacy if (ROOT / path).exists()])

    def test_a_built_wheel_installs_every_package_entry_point_and_scenario(self) -> None:
        with tempfile.TemporaryDirectory(prefix='uv-project-wheel-') as tmp:
            temp = pathlib.Path(tmp)
            project = temp / 'project'
            shutil.copytree(
                PROJECT,
                project,
                ignore=shutil.ignore_patterns(
                    '.venv', 'build', 'dist', '*.egg-info', '__pycache__'
                ),
            )
            dist = temp / 'dist'
            build = subprocess.run(
                [
                    'uv',
                    'build',
                    '--project',
                    str(project),
                    '--wheel',
                    '--out-dir',
                    str(dist),
                ],
                cwd=ROOT,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(0, build.returncode, build.stdout + build.stderr)

            wheels = sorted(dist.glob('*.whl'))
            self.assertEqual(1, len(wheels), f'expected one wheel, got {wheels}')

            venv = temp / 'venv'
            create = subprocess.run(
                ['uv', 'venv', '--python', sys.executable, str(venv)],
                cwd=ROOT,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(0, create.returncode, create.stdout + create.stderr)

            python = venv / 'bin' / 'python'
            # The wheel's metadata is the dependency source, and uv resolves it
            # the same way it resolves any other install. A system purelib on
            # PYTHONPATH would hide a dependency the wheel failed to declare.
            install = subprocess.run(
                ['uv', 'pip', 'install', '--strict', '--python', str(python), str(wheels[0])],
                cwd=ROOT,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(0, install.returncode, install.stdout + install.stderr)

            env = dict(os.environ)
            env.pop('PYTHONPATH', None)
            env.pop('PYTHONHOME', None)
            env['VIRTUAL_ENV'] = str(venv)

            probe = (
                'import importlib.metadata, importlib.resources, pathlib\n'
                f'packages = {RUNTIME_PACKAGES!r}\n'
                f'expected_entry_points = {PROJECT_SCRIPTS!r}\n'
                'for name in packages:\n'
                '    module = __import__(name, fromlist=["*"])\n'
                '    origin = pathlib.Path(module.__file__).resolve()\n'
                '    assert "scripts/src" not in origin.parts, (name, origin)\n'
                f'    assert pathlib.Path({str(venv)!r}).resolve() in origin.parents, (name, origin)\n'
                '    print(name, origin)\n'
                'assert "sgate.gatekit" in packages, packages\n'
                'scenario = importlib.resources.files("traceability") / "scenarios/tasks/TASK-01.yaml"\n'
                'assert scenario.is_file(), scenario\n'
                'scenario_text = scenario.read_text(encoding="utf-8")\n'
                'assert "TASK-01" in scenario_text, scenario_text[:200]\n'
                'distribution = importlib.metadata.distribution("singularity-repo-tools")\n'
                'entry_points = {ep.name for ep in distribution.entry_points if ep.group == "console_scripts"}\n'
                'assert entry_points == set(expected_entry_points), (entry_points, expected_entry_points)\n'
            )
            imports = subprocess.run(
                [str(python), '-c', probe],
                cwd=temp,
                capture_output=True,
                text=True,
                env=env,
                check=False,
            )
            self.assertEqual(0, imports.returncode, imports.stdout + imports.stderr)

            commands = [
                [str(venv / 'bin' / name), '--help'] for name in PROJECT_SCRIPTS
            ] + [[str(python), '-m', 'traceability', '--help']]
            for command in commands:
                with self.subTest(command=command[0]):
                    result = subprocess.run(
                        command,
                        cwd=temp,
                        capture_output=True,
                        text=True,
                        env=env,
                        check=False,
                    )
                    self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == '__main__':
    unittest.main()
