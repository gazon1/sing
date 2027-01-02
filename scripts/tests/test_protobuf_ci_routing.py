"""CI routes the Protobuf inputs to the lanes that read them.

The Protobuf work has two kinds of input, and both of them used to arrive
at a lane by accident:

* the CONTRACT — `proto/**` and the rules that judge it in `buf.yaml` — is
  read by the structural gate, which runs in the static lane;
* the PROOF — the fixtures under `tools/buf-fixtures/**` — is read by the
  same gate, because the gate runs the fixtures on every invocation, and the
  SPIKE — `spike/protobuf/**` — is compiled and tested by Gradle.

The filters are the routing, and a filter that does not name an input is a
gate that is never run on a change to it. The test reads the workflow's own
text and asks the filter the same way the action does.
"""

import pathlib
import re
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent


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


class ProtobufRoutingTest(unittest.TestCase):
    """Every input of the Protobuf work reaches the lane that reads it."""

    @classmethod
    def setUpClass(cls):
        cls.workflow_text = (ROOT / '.github/workflows/ci.yml').read_text()
        cls.filters = _filters(cls.workflow_text)
        cls.document = yaml.safe_load(cls.workflow_text)

    def _selects(self, filter_name: str, path: str) -> bool:
        return any(_matches(glob, path) for glob in self.filters[filter_name])

    def test_the_workflow_declares_the_filters_the_routing_reads(self):
        for name in ('proto', 'build'):
            self.assertIn(name, self.filters)

    def test_the_fixtures_reach_the_structural_gate(self):
        """The fixtures are the proof that the rules work — they have to run."""
        for path in (
            'tools/buf-fixtures/baseline/buf/fixture/v1/fixture.proto',
            'tools/buf-fixtures/variants/safe-additive/buf/fixture/v1/fixture.proto',
            'tools/buf-fixtures/README.md',
        ):
            with self.subTest(path=path):
                self.assertTrue(
                    self._selects('proto', path),
                    f'{path} does not select the structural gate in CI',
                )

    def test_the_contract_still_reaches_the_structural_gate(self):
        for path in ('proto/sync/v1/sync.proto', 'proto/backup/v1/backup.proto', 'buf.yaml', 'scripts/check-buf-breaking.py'):
            with self.subTest(path=path):
                self.assertTrue(self._selects('proto', path))

    def test_the_structural_gate_runs_when_the_contract_or_the_fixtures_change(self):
        """The filter is only useful if the lane that reads it waits for it."""
        static = self.document['jobs']['static']
        condition = static.get('if', '')
        self.assertIn("needs.changes.outputs.proto == 'true'", condition)

    def test_both_schema_trees_reach_the_gradle_lane(self):
        for path in ('proto/sync/v1/sync.proto', 'proto/backup/v1/backup.proto'):
            with self.subTest(path=path):
                self.assertTrue(self._selects('build', path))

    def test_sync_contract_runs_on_both_gradle_targets(self):
        self.assertIn(':sync-proto:jvmTest', self.workflow_text)
        self.assertIn(':sync-proto:testAndroidHostTest', self.workflow_text)

    def test_ingress_and_sync_contract_reach_the_affected_test_lane(self):
        for path in (
            'sync-ingress/src/test/kotlin/SyncIngressTest.kt',
            'sync-proto/src/commonTest/kotlin/SyncContractTest.kt',
            'proto/sync/v1/sync.proto',
        ):
            with self.subTest(path=path):
                self.assertTrue(self._selects('sync_database', path))
        steps = self.document['jobs']['quick']['steps']
        step = next(step for step in steps if step.get('name') == 'Run the sync contract and ingress tests')
        self.assertIn("needs.changes.outputs.sync_database != 'false'", step['if'])
        for task in (':sync-proto:jvmTest', ':sync-proto:testAndroidHostTest', ':sync-ingress:test'):
            self.assertIn(task, step['run'])

    def test_the_live_database_lane_runs_for_changes_to_its_inputs(self):
        for path in (
            'infra/supabase/migrations/20261218000000_sync.sql',
            'infra/supabase/tests/2026-12-28-sync-batch-rollback.sql',
            'docs/sync-server-integration-test.sql',
            'infra/supabase/tests/upgrades/upgrade.sql',
            'gw',
            'integration-tests/src/test/kotlin/com/singularity/todo/integration/SyncDatabaseEnvironment.kt',
            'integration-tests/src/test/kotlin/com/singularity/todo/sync/integration/PostgrestAuthorizationIntegrationTest.kt',
            'shared/src/commonMain/kotlin/com/singularity/todo/core/sync/engine/SupabaseSyncTransport.kt',
            'shared/src/commonMain/kotlin/com/singularity/todo/core/error/AppError.kt',
            'core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/engine/RoomSyncStorage.kt',
            'core-database/src/jvmMain/kotlin/com/singularity/todo/core/database/AppDatabaseFactoryJvm.kt',
            'core-database/src/jvmMain/kotlin/com/singularity/todo/core/database/contract/SqlDriverFactory.jvm.kt',
            '.github/pkl/lib/CiPathFilters.pkl',
            '.github/actions/setup-jvm-gradle/action.yml',
            '.github/workflows/ci.yml',
            'config/docs/gradle-memory-budget.properties',
            'config/app-config/parts/Sync.pkl',
            'scripts/setup-gradle-home.py',
            'core-base/src/jvmMain/kotlin/com/singularity/todo/core/process/ProcessRunner.kt',
        ):
            with self.subTest(path=path):
                self.assertTrue(self._selects('sync_database', path))

    def test_live_verification_also_consumes_the_build_classification(self):
        for path in (
            'gradle/libs.versions.toml',
            'build-logic/src/main/kotlin/BuildTests.kt',
            'settings.gradle.kts',
            'shared/build.gradle.kts',
        ):
            with self.subTest(path=path):
                self.assertTrue(self._selects('build', path))
        self.assertIn("needs.changes.outputs.build != 'false'", self.document['jobs']['sync-database']['if'])

    def test_docs_and_issue_templates_do_not_need_the_live_database(self):
        for path in (
            'docs/architecture/navigation.md',
            '.github/ISSUE_TEMPLATE/bug_report.yml',
            'shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/NoteScreen.kt',
        ):
            with self.subTest(path=path):
                self.assertFalse(self._selects('sync_database', path))
                self.assertFalse(self._selects('build', path))

    def test_the_spike_reaches_the_gradle_lane(self):
        """The spike is compiled and tested like any other module."""
        for path in (
            'spike/protobuf/src/commonMain/proto/spike/v1/spike.proto',
            'spike/protobuf/src/commonTest/kotlin/com/singularity/todo/spike/protobuf/SpikeProtobufTest.kt',
            'spike/protobuf/build.gradle.kts',
        ):
            with self.subTest(path=path):
                self.assertTrue(
                    self._selects('build', path),
                    f'{path} does not select the Gradle lane in CI',
                )

    def test_the_spike_is_in_the_population_the_gradle_lane_runs(self):
        """The lane runs the tests of the profile — the spike has to be in it."""
        profiles = (ROOT / 'config/test-profiles.properties').read_text()
        for line in profiles.splitlines():
            if line.startswith('fast='):
                self.assertIn('spike:protobuf:jvmTest', line)
                self.assertIn('spike:protobuf:testAndroidHostTest', line)
                return
        self.fail('the fast profile does not exist')

    def test_an_unrelated_change_selects_neither_lane(self):
        """The routing is narrow on purpose: a PR outside these areas pays nothing."""
        path = 'shared/src/commonMain/kotlin/com/singularity/todo/core/ids/Ids.kt'

        self.assertFalse(self._selects('proto', path))
        self.assertFalse(self._selects('build', path))


if __name__ == '__main__':
    unittest.main()
