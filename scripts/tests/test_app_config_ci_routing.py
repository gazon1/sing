"""CI routes the application configuration to the consumers of it.

The local selector (`scripts/changed-modules.py`) and CI's path filter
(`dorny/paths-filter` in `.github/workflows/ci.yml`) answer the same question
in two places: which checks does a change need. The local one was fixed for
`config/app-config/**`; CI was not — and CI is the lane everybody reads as
"the build passed".

The test reads the workflow's own text: a filter is a list of globs in a
YAML file, and the test asserts that the list contains the path. It does not
guess the filter's semantics — it asks the filter itself, with the same
matching the action uses.
"""

import importlib.util
import pathlib
import re
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPTS = ROOT / 'scripts'


def _load(name: str, filename: str):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


changed = _load('changed_modules', 'changed-modules.py')


def _filters(workflow: str) -> dict[str, list[str]]:
    """The path filters of the workflow, as the action reads them.

    The filters live in one step of the workflow. The step is found by the
    action it belongs to, and the filters are read out of it — the workflow
    is the configuration, and a filter that is somewhere else in the file is
    not a filter of this step.
    """
    document = yaml.safe_load(workflow)
    for job in document.get('jobs', {}).values():
        for step in job.get('steps', []) or []:
            if not isinstance(step, dict):
                continue
            uses = step.get('uses', '')
            if 'dorny/paths-filter' not in uses:
                continue
            filters = (step.get('with') or {}).get('filters')
            if isinstance(filters, str) and filters.strip():
                return _parse_filters(filters)
            if isinstance(filters, dict) and filters:
                return {name: list(globs) for name, globs in filters.items()}
    raise AssertionError('the workflow declares no path filters')


def _parse_filters(block: str) -> dict[str, list[str]]:
    """The filter block: a name, and the globs under it."""
    filters: dict[str, list[str]] = {}
    current: str | None = None
    for line in block.splitlines():
        if not line.strip() or line.lstrip().startswith('#'):
            continue
        name = re.match(r'^([A-Za-z0-9_-]+):\s*$', line)
        if name:
            current = name.group(1)
            filters[current] = []
            continue
        glob = re.match(r"^\s+-\s+'?([^'\s]+)'?\s*$", line)
        if glob and current:
            filters[current].append(glob.group(1))
    return filters


def _matches(glob: str, path: str) -> bool:
    """The glob syntax dorny/paths-filter uses: `**` crosses directories."""
    pattern = re.escape(glob).replace(r'\*\*', '\x00').replace(r'\*', '[^/]*')
    pattern = pattern.replace('\x00', '.*')
    return re.fullmatch(pattern, path) is not None


class CiRoutingTest(unittest.TestCase):
    """The workflow routes a Pkl change to the lane that compiles it."""

    @classmethod
    def setUpClass(cls):
        cls.workflow = (ROOT / '.github/workflows/ci.yml').read_text()
        cls.filters = _filters(cls.workflow)

    def test_the_workflow_declares_the_filters_the_routing_reads(self):
        for name in ('shared', 'gates', 'android'):
            self.assertIn(name, self.filters)

    def test_a_change_in_the_application_configuration_selects_the_shared_lane(self):
        """The generated Kotlin is compiled by `commonMain` — the lane has to run."""
        for path in (
            'config/app-config/AppConfig.pkl',
            'config/app-config/approved-environment.tsv',
            'config/app-config/parts/Deep.pkl',
        ):
            with self.subTest(path=path):
                self.assertTrue(
                    any(_matches(glob, path) for glob in self.filters['shared']),
                    f'{path} does not select the shared lane in CI',
                )

    def test_a_change_in_the_application_configuration_still_selects_the_gates(self):
        """The gate coverage of `config/**` is not traded for the module coverage."""
        for path in (
            'config/app-config/AppConfig.pkl',
            'config/detekt/detekt.yml',
        ):
            with self.subTest(path=path):
                self.assertTrue(
                    any(_matches(glob, path) for glob in self.filters['gates']),
                    f'{path} does not select the gate lane in CI',
                )

    def test_the_local_selector_and_ci_agree_on_the_production_input(self):
        """The local plan selects a consumer; CI has to select the same lane.

        The two selectors live in different files and are read by different
        tools. They agree today because both name the same directory — and
        the test is what says so out loud when one of them stops.
        """
        path = 'config/app-config/AppConfig.pkl'
        tasks, _reasons = changed.plan([path])

        self.assertIn(':shared:jvmTest', tasks)
        self.assertTrue(any(_matches(glob, path) for glob in self.filters['shared']))

    def test_an_unrelated_config_file_does_not_select_the_shared_lane(self):
        """The CI rule is narrow on purpose, exactly like the local one."""
        path = 'config/detekt/detekt.yml'

        self.assertFalse(any(_matches(glob, path) for glob in self.filters['shared']))


if __name__ == '__main__':
    unittest.main()
