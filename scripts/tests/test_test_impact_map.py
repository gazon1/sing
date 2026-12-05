"""Tests for test-impact-map.py — the map of the tests a change requires.

The map is a promise: "run these and you have run what your change can
break". A promise that is wrong in the *narrow* direction sends the developer
to a green suite that never looked at the change; a promise that is wrong in
the *wide* direction costs time and nothing else.

So the properties asserted here are about the narrow direction:

* a change in a feature maps the tests of that feature;
* a change in a class maps the tests that mention that class, wherever they
  live — a mention is a coupling, and a coupling is a way to break;
* a changed test maps itself: it may now say something different about the
  code it checks;
* a change in the gates maps no app test at all — the gate suite is what has to
  run, and the app's tests do not read the gates;
* the command the map prints names a POPULATION, not a tag list, because a
  population is declared in one place and a tag list is a second spelling of
  it that drifts;
* the command names the TASK that runs the class, and the task belongs to the
  source set: a class of `androidHostTest` does not exist under
  `:shared:jvmTest`, so naming the JVM task for it runs nothing and reports
  green;
* a class the chosen population does not select is dropped from the command and
  named in the report — a filter that names it runs nothing and reports green;
* a base reference that does not resolve is an error, not an empty selection:
  a comparison that could not be made is not a comparison that found nothing;
* an empty selection is reported on stdout, where the caller reads it.

The map is exercised against synthetic trees, so the assertions say what the
rule is and not what this repository happens to contain.
"""

import contextlib
import importlib.util
import io
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SCRIPTS / "src"))
sys.path.insert(0, str(SCRIPTS))

_spec = importlib.util.spec_from_file_location(
    "test_impact_map", SCRIPTS / "test-impact-map.py"
)
impact = importlib.util.module_from_spec(_spec)
sys.modules["test_impact_map"] = impact
_spec.loader.exec_module(impact)


def test_class(
    qualified_name: str,
    scope: str,
    body: str = '',
    module: str = 'shared',
    source: str = '',
    task: str = ':shared:jvmTest',
) -> impact.TestClass:
    """A test class that lives in the tree — the map reads its scope and its body.

    `source` is the file's whole text. The class-level `@Tag` sits ABOVE the
    declaration, so a body that starts at the declaration cannot see it — and
    the population intersection asks exactly that question.

    `task` is the Gradle task that runs the class. It is a parameter and not a
    constant because the task belongs to the SOURCE SET: `shared` carries
    `commonTest`, `jvmTest` and `androidHostTest`, and each has its own task.
    """
    return impact.TestClass(
        qualified_name=qualified_name,
        path=impact.ROOT / 'shared/src/commonTest/kotlin' / f'{qualified_name.replace(".", "/")}.kt',
        module=module,
        task=task,
        scope=scope,
        body=body,
        source=source,
    )


class ScopeTest(unittest.TestCase):
    """The scope a path belongs to."""

    def test_a_feature_path_names_the_feature(self):
        self.assertEqual(
            'feature.tasks',
            impact._scope_from_tail('kotlin/com/singularity/todo/feature/tasks/data/X.kt'),
        )

    def test_a_core_path_names_the_core_part(self):
        self.assertEqual(
            'core.database',
            impact._scope_from_tail('kotlin/com/singularity/todo/core/database/Entities.kt'),
        )

    def test_a_path_without_a_marker_has_no_scope(self):
        self.assertEqual('', impact._scope_from_tail('kotlin/com/singularity/todo/App.kt'))


class ClassDiscoveryTest(unittest.TestCase):
    """Which classes the map is willing to name."""

    def test_a_nested_class_is_not_a_test_class(self):
        text = (
            'package com.example\n'
            '\n'
            'class OuterTest {\n'
            '    @Test\n'
            '    fun aTest() = Unit\n'
            '\n'
            '    class Inner {\n'
            '    }\n'
            '}\n'
        )
        blocks = impact._class_blocks(text)
        self.assertEqual(['OuterTest'], [name for name, _ in blocks])

    def test_a_helper_class_is_not_a_test_class(self):
        text = (
            'package com.example\n'
            '\n'
            'class FakeHost {\n'
            '}\n'
            '\n'
            'class RealTest {\n'
            '    @Test\n'
            '    fun aTest() = Unit\n'
            '}\n'
        )
        names = [name for name, body in impact._class_blocks(text)
                 if 'Test' in name or impact.TEST_MEMBER.search(body)]
        self.assertEqual(['RealTest'], names)


class MapTest(unittest.TestCase):
    """The map itself."""

    def setUp(self):
        self.tests = [
            test_class(
                'com.singularity.todo.feature.tasks.TaskTest',
                'feature.tasks',
                body='class TaskTest { val x = TaskRepositoryImpl() }',
            ),
            test_class('com.singularity.todo.feature.agenda.AgendaTest', 'feature.agenda'),
            test_class(
                'com.singularity.todo.arch.GraphTest',
                'arch',
                body='class GraphTest { val y = TaskRepositoryImpl() }',
            ),
            test_class(
                'com.singularity.todo.arch.TreeWideGateTest',
                '',
                body=(
                    'class TreeWideGateTest {'
                    ' private fun kotlinFiles(): List<File> = commonMain.walkTopDown()'
                    ' }'
                ),
            ),
            test_class(
                'com.singularity.todo.feature.agenda.MentionTest',
                'feature.agenda',
                body='class MentionTest { val y = TaskRepositoryImpl() }',
            ),
            test_class(
                'com.singularity.todo.feature.genui.CorpusTest',
                'feature.genui',
                body='class CorpusTest { val z = UNIT }',
                source='class CorpusTest { val z = Files.walk(corpus).count() }',
            ),
        ]

    def map(self, paths):
        return impact.map_tests(paths, self.tests)

    def test_a_change_in_a_feature_maps_the_tests_of_that_feature(self):
        selected, _ = self.map(
            ['shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/X.kt'],
        )
        self.assertIn('com.singularity.todo.feature.tasks.TaskTest', selected)
        self.assertNotIn('com.singularity.todo.feature.agenda.AgendaTest', selected)

    def test_a_change_in_a_class_maps_the_tests_that_mention_it(self):
        selected, reasons = self.map(
            ['shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/TaskRepositoryImpl.kt'],
        )
        self.assertIn('com.singularity.todo.feature.agenda.MentionTest', selected)
        self.assertTrue(any('mentions it' in reason for reason in reasons))

    def test_a_tree_walk_outside_the_arch_suite_is_mapped_by_any_change(self):
        # A fixture-corpus test reads a directory without living in `arch/`.
        # The call in its FILE is what says so — not a mention of a class.
        selected, reasons = self.map(
            ['shared/src/commonMain/kotlin/com/singularity/todo/core/llm/X.kt'],
        )
        self.assertIn('com.singularity.todo.feature.genui.CorpusTest', selected)
        self.assertTrue(any('reads the whole tree' in reason for reason in reasons))

    def test_a_changed_test_maps_itself(self):
        selected, reasons = self.map(
            ['shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/TaskTest.kt'],
        )
        self.assertIn('com.singularity.todo.feature.tasks.TaskTest', selected)
        self.assertTrue(any('the test itself changed' in reason for reason in reasons))

    def test_a_change_in_the_gates_maps_no_app_test(self):
        selected, reasons = self.map(['scripts/check-something.py'])
        self.assertEqual([], selected)
        self.assertTrue(any('gates' in reason for reason in reasons))

    def test_a_gate_that_reads_the_whole_tree_is_mapped_by_any_change(self):
        # The gate reads every file of the root, so it can break because of any
        # change in it — a change whose scope it belongs to neither, and whose
        # classes it does not mention.
        selected, reasons = self.map(
            ['shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/X.kt'],
        )
        self.assertIn('com.singularity.todo.arch.TreeWideGateTest', selected)
        self.assertTrue(any('reads the whole tree' in reason for reason in reasons))

    def test_a_gate_that_reads_the_whole_tree_is_mapped_by_a_change_outside_its_scope(self):
        selected, _ = self.map(
            ['shared/src/commonMain/kotlin/com/singularity/todo/core/llm/X.kt'],
        )
        self.assertIn('com.singularity.todo.arch.TreeWideGateTest', selected)

    def test_a_gate_that_only_names_a_class_is_not_treated_as_tree_wide(self):
        # Naming a class is coupling, and the mention rule already covers it.
        # Treating every mention as a tree-wide read would put every test in
        # the map of every change.
        selected, _ = self.map(
            ['shared/src/commonMain/kotlin/com/singularity/todo/core/llm/X.kt'],
        )
        self.assertNotIn('com.singularity.todo.feature.agenda.MentionTest', selected)

    def test_a_non_kotlin_file_in_a_tree_a_gate_reads_maps_that_gate(self):
        # `MaestroFlowTagsTest` walks every flow and fails on one without
        # `tags:`. The Kotlin rules never see a `.yaml` change, so the gate has
        # to be selected by the tree itself.
        selected, reasons = self.map(['Maestro/flows/new-thing.yaml'])
        self.assertIn('com.singularity.todo.arch.TreeWideGateTest', selected)
        self.assertTrue(any('a tree a gate reads' in reason for reason in reasons))

    def test_a_schema_export_maps_nothing_here(self):
        # The migration tests read the exports through `applyExportedSchema(N, …)`
        # in another file and are `@Tag("slow")`, so no rule reaches them. The gap
        # is recorded in the ADR; this test keeps the omission deliberate rather
        # than letting `shared/schemas/` creep back into READ_TREES and select
        # gates that never open the file.
        selected, reasons = self.map(
            ['core-database/schemas/com.singularity.todo.core.database.AppDatabase/47.json'],
        )
        self.assertEqual([], selected)
        self.assertTrue(any('no test class claims it' in reason for reason in reasons))

    def test_a_changed_test_maps_the_gates_that_read_the_whole_test_tree(self):
        # A gate that asserts every test class carries a @Tag is broken by a
        # test class that does not — and the class that broke it is the one
        # that changed, so the gate has to run too.
        selected, reasons = self.map(
            ['shared/src/jvmTest/kotlin/com/singularity/todo/arch/SomeTest.kt'],
        )
        self.assertIn('com.singularity.todo.arch.TreeWideGateTest', selected)
        self.assertTrue(any('reads the whole tree' in reason for reason in reasons))

    def test_a_doc_change_maps_no_app_test(self):
        selected, _ = self.map(['docs/decisions/2026-10-22-something.md'])
        self.assertEqual([], selected)

    def test_every_selected_class_carries_its_reason(self):
        selected, reasons = self.map(
            ['shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/data/X.kt'],
        )
        for name in selected:
            self.assertTrue(any(reason.startswith(name) for reason in reasons))


class SourceSetTaskTest(unittest.TestCase):
    """The task that runs a class belongs to its SOURCE SET."""

    def test_every_test_source_set_names_a_task(self):
        """No source set is without a task.

        A source set without a task is a source set whose classes are named in
        a command that cannot run them.
        """
        for source_dir in impact.TEST_SOURCE_DIRS:
            self.assertIn(source_dir, impact.SOURCE_SET_TASKS)

    def test_the_android_host_source_set_has_its_own_task(self):
        """The android host classes do not run under the JVM task.

        `shared` carries three test source sets, and each of them has its own
        task. A class of `androidHostTest` does not exist under
        `:shared:jvmTest` — the filter that names it selects nothing there,
        Gradle fails a test task that ran no test, and the class never ran.
        """
        self.assertEqual(
            ':shared:testAndroidHostTest',
            impact.SOURCE_SET_TASKS['shared/src/androidHostTest'],
        )

    def test_the_task_the_map_names_is_the_task_the_build_declares(self):
        """The map and the build cannot disagree about the task's name.

        A map that names a task the build does not have runs nothing: Gradle
        fails an unknown task, and the failure says nothing about the change.
        """
        build = (impact.ROOT / 'shared/build.gradle.kts').read_text(encoding='utf-8')
        task = impact.SOURCE_SET_TASKS['shared/src/androidHostTest']
        self.assertIn(task.rsplit(':', 1)[-1], build)

    def test_an_android_host_class_is_run_by_the_android_host_task(self):
        """The command of an android host class names the task that runs it."""
        host = test_class(
            'com.singularity.todo.core.notifications.AndroidNotifierTest',
            'core.notifications',
            task=':shared:testAndroidHostTest',
        )
        commands = impact.gradle_commands([host], 'fast')
        self.assertEqual(1, len(commands))
        self.assertIn(':shared:testAndroidHostTest', commands[0])
        self.assertNotIn(':shared:jvmTest', commands[0])

    def test_two_source_sets_of_one_module_get_two_commands(self):
        """One command per task — a filter is a filter of the whole invocation.

        A `--tests` filter that names a class of another task leaves that
        task's run with nothing to run, and Gradle fails such a task.
        """
        tests = [
            test_class('com.singularity.todo.feature.tasks.TaskTest', 'feature.tasks'),
            test_class(
                'com.singularity.todo.core.notifications.AndroidNotifierTest',
                'core.notifications',
                task=':shared:testAndroidHostTest',
            ),
        ]
        commands = impact.gradle_commands(tests, 'fast')
        self.assertEqual(2, len(commands))
        self.assertEqual(
            [':shared:jvmTest', ':shared:testAndroidHostTest'],
            sorted(command[1] for command in commands),
        )

    def test_the_android_host_classes_of_this_tree_carry_their_task(self):
        """The map is exercised against the repository's own tree.

        A promise about a tree nobody looked at is a promise about a tree that
        does not exist.
        """
        host_root = impact.ROOT / 'shared/src/androidHostTest'
        classes = [
            test
            for test in impact.test_classes()
            if test.path.is_relative_to(host_root)
        ]
        self.assertTrue(classes, 'the repository has no android host test class')
        for test in classes:
            self.assertEqual(':shared:testAndroidHostTest', test.task)


class CommandTest(unittest.TestCase):
    """The commands the map prints."""

    def test_the_command_names_a_population_not_a_tag_list(self):
        """The command asks for a population the repository declares.

        A tag list is a second spelling of a thing declared in one place, and
        the two spellings drift: the map used to select the fast and the slow
        half together, so a job meant to answer in minutes measured the
        population the schedule measures.
        """
        tests = [test_class('com.singularity.todo.feature.tasks.TaskTest', 'feature.tasks')]
        commands = impact.gradle_commands(tests, 'fast')
        self.assertEqual(1, len(commands))
        self.assertIn('-Ptest.population=fast', commands[0])
        self.assertNotIn('-Ptest.tags=fast,slow', commands[0])
        self.assertFalse(any(token.startswith('-Ptest.tags=') for token in commands[0]))
        self.assertIn(':shared:jvmTest', commands[0])
        self.assertIn('--tests', commands[0])
        self.assertIn('com.singularity.todo.feature.tasks.TaskTest', commands[0])

    def test_the_population_the_command_names_is_a_declared_one(self):
        declared = impact.populations()
        self.assertIn('fast', declared)
        self.assertEqual(['fast'], declared['fast'])
        self.assertEqual('fast', impact.default_population())

    def test_an_undeclared_population_is_refused(self):
        with self.assertRaises(impact.UnknownPopulation):
            impact.population_tags('no-such-population')

    def test_the_gradle_entry_point_is_overridable(self):
        """The local recipe reaches the private wrapper, not the shared cache."""
        tests = [test_class('com.singularity.todo.feature.tasks.TaskTest', 'feature.tasks')]
        commands = impact.gradle_commands(tests, 'fast', gradle='./gw')
        self.assertEqual('./gw', commands[0][0])

    def test_a_missing_base_ref_is_refused(self):
        """A comparison that could not be made is not one that found nothing.

        The tool used to swallow the failed comparison and report an empty
        selection with exit code 0 — the same answer it gives for a change
        that genuinely touches no test.
        """
        with self.assertRaises(impact.UnresolvableBaseRef):
            impact.changed_paths('origin/no-such-base-ref')

        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            code = impact.main(['--command', '--base', 'origin/no-such-base-ref'])
        self.assertNotEqual(0, code)
        self.assertIn('origin/no-such-base-ref', stderr.getvalue())

    def test_a_class_outside_the_population_is_dropped(self):
        """A filter that names a class the population excludes runs nothing.

        The dropped class is NAMED, so the report says what did not run instead
        of reporting a green run that ran nothing.
        """
        slow = test_class(
            'com.singularity.todo.feature.tasks.SlowTask',
            'feature.tasks',
            source=(
                'package com.singularity.todo.feature.tasks\n'
                '\n'
                '@Tag("slow")\n'
                'class SlowTask {\n'
                '    @Test\n'
                '    fun aTest() = Unit\n'
                '}\n'
            ),
        )
        kept, dropped = impact.select_for_population([slow], ['fast'])
        self.assertEqual([], kept)
        self.assertEqual(1, len(dropped))
        self.assertIn('com.singularity.todo.feature.tasks.SlowTask', dropped[0])
        self.assertIn(impact.DROPPED, dropped[0])

        kept_in_full, dropped_in_full = impact.select_for_population([slow], ['fast', 'slow'])
        self.assertEqual([slow], kept_in_full)
        self.assertEqual([], dropped_in_full)

    def test_an_empty_selection_says_so(self):
        """The empty selection is reported where the caller reads it.

        The caller has to tell "this change claims no test class" apart from
        "the comparison failed": the first is an answer, the second is an
        error with a non-zero exit code.
        """
        stdout = io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(io.StringIO()):
            code = impact.main(['--command'], paths=[])
        self.assertEqual(0, code)
        self.assertIn(impact.EMPTY_SELECTION, stdout.getvalue())

    def test_no_tests_means_no_command(self):
        self.assertEqual([], impact.gradle_commands([], 'fast'))

    def test_the_run_path_switches_the_coverage_agent_off(self):
        """A run of a SUBSET of the suite must not measure coverage.

        The agent multiplies the run by about 1.6 on this tree (1241 s
        instrumented against 771 s not), and a coverage number over a subset
        describes the subset rather than the app — a number nobody can act on.
        The coverage job is where the measurement belongs.

        So the flag is added on the path that RUNS the command. The path that
        PRINTS the command leaves the decision to its caller, which is why the
        CI `quick` job adds the same flag to the command it evaluates.
        """
        ran = []

        def fake_run(command, cwd, check):
            ran.append(command)
            return type('Result', (), {'returncode': 0})()

        original = impact.subprocess.run
        impact.subprocess.run = fake_run
        try:
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                # A path in THIS repository's tree, so the selection is a real
                # one: the map reads the tree, and a synthetic path names no
                # class and the run would be empty.
                impact.main(['--run'], paths=['shared/src/commonMain/kotlin/com/singularity/todo/App.kt'])
        finally:
            impact.subprocess.run = original

        self.assertTrue(ran, 'nothing was run')
        for command in ran:
            self.assertIn(impact.COVERAGE_OFF, command)

    def test_the_printed_command_leaves_the_coverage_decision_to_its_caller(self):
        """`--command` prints the selection; the caller decides what to run it with.

        The CI `quick` job evaluates the printed command with the coverage
        agent off, and a caller that WANTS the measurement can keep it on. The
        flag therefore belongs on the run path, not on the printed command.
        """
        commands = impact.gradle_commands(
            [test_class('com.singularity.todo.feature.tasks.TaskTest', 'feature.tasks')],
            'fast',
        )
        for command in commands:
            self.assertNotIn(impact.COVERAGE_OFF, command)

    def test_each_task_gets_its_own_command(self):
        tests = [
            test_class('com.singularity.todo.feature.tasks.TaskTest', 'feature.tasks'),
            test_class(
                'com.singularity.todo.flows.DesktopTest',
                'flows',
                module='desktopApp',
                task=':desktopApp:test',
            ),
        ]
        commands = impact.gradle_commands(tests, 'fast')
        self.assertEqual(2, len(commands))
        # A `--tests` filter that names a class of another task leaves that
        # task's run with nothing to run, and Gradle fails such a task.
        for test in tests:
            carrying = [command for command in commands if command[1] == test.task]
            self.assertEqual(1, len(carrying))
            self.assertIn(test.qualified_name, carrying[0])


class TreeReadingTest(unittest.TestCase):
    """A gate that reads one tree is not selected by a change to another.

    The tree-wide rule used to be a single rule: any change to any tree
    selected every gate that reads a tree. That is safe and it is slow — 55
    classes for a change to a Maestro flow, most of which read `commonMain`
    and cannot be broken by a YAML file.

    The narrowing is only allowed in the safe direction: a gate that reads an
    unnamed tree reads everything, and a gate that names a tree is selected
    when THAT tree changes.
    """

    def _gate(self, name: str, source: str) -> impact.TestClass:
        return test_class(
            f'com.singularity.todo.arch.{name}',
            'arch',
            source=source,
            task=':shared:archTest',
        )

    def test_a_gate_that_names_no_tree_reads_everything(self):
        """The safe default: an unnamed tree is every tree."""
        gate = self._gate('UnnamedGate', 'class UnnamedGate { }')
        self.assertIsNone(impact.roots_read_by(gate))

    def test_a_gate_that_names_a_tree_reads_that_tree(self):
        gate = self._gate('FlowGate', 'val root = System.getProperty("maestro.root")')
        self.assertEqual({'maestro'}, impact.roots_read_by(gate))

    def test_a_change_to_a_flow_selects_the_gate_that_reads_the_flows(self):
        gate = self._gate('FlowGate', 'val root = System.getProperty("maestro.root")')
        selected, _ = impact.map_tests(
            ['Maestro/flows/tasks/create-task.yaml'], [gate]
        )
        self.assertIn(gate.qualified_name, selected)

    def test_a_change_to_a_flow_does_not_select_a_gate_that_reads_common_main(self):
        """A YAML file cannot break a gate that never opens it."""
        gate = self._gate(
            'MainGate',
            'val root = System.getProperty("commonMain.root")',
        )
        selected, _ = impact.map_tests(
            ['Maestro/flows/tasks/create-task.yaml'], [gate]
        )
        self.assertNotIn(gate.qualified_name, selected)

    def test_a_change_to_a_test_file_selects_the_gate_that_reads_the_tests(self):
        gate = self._gate(
            'TestTreeGate',
            'val root = System.getProperty("jvmTestSources.root")',
        )
        selected, _ = impact.map_tests(
            ['shared/src/jvmTest/kotlin/com/singularity/todo/arch/DiFacadeTest.kt'],
            [gate],
        )
        self.assertIn(gate.qualified_name, selected)

    def test_a_change_to_production_selects_every_tree_wide_gate(self):
        """The narrowing never applies to a change in the code.

        A gate can depend on production code through an IMPORT — without
        reading its source — so a change in `commonMain` selects every
        tree-wide gate, exactly as before.
        """
        gate = self._gate('MainGate', 'val root = System.getProperty("commonMain.root")')
        selected, _ = impact.map_tests(
            ['shared/src/commonMain/kotlin/com/singularity/todo/core/di/DiFacade.kt'],
            [gate],
        )
        self.assertIn(gate.qualified_name, selected)

    def test_a_gate_that_names_no_tree_is_selected_for_a_flow_change(self):
        """The narrow direction must not lose a gate that reads everything."""
        gate = self._gate('UnnamedGate', 'class UnnamedGate { }')
        selected, _ = impact.map_tests(
            ['Maestro/flows/tasks/create-task.yaml'], [gate]
        )
        self.assertIn(gate.qualified_name, selected)


class ArchTaskTest(unittest.TestCase):
    """The architecture gates run in a task of their own."""

    def test_an_arch_class_is_run_by_the_arch_task(self):
        """The split is by package, so the map has to know it.

        A command that names `:shared:jvmTest` for an arch class runs nothing:
        the class is excluded from that task, and the command reports green.
        """
        self.assertEqual(
            ':shared:archTest',
            impact._task_for('shared/src/jvmTest', 'com.singularity.todo.arch.DiFacadeTest'),
        )

    def test_a_class_outside_the_arch_package_keeps_its_source_set_task(self):
        self.assertEqual(
            ':shared:jvmTest',
            impact._task_for('shared/src/jvmTest', 'com.singularity.todo.feature.tasks.TaskTest'),
        )

    def test_the_build_declares_the_arch_task(self):
        """The map and the build cannot disagree about the task's name."""
        build = (impact.ROOT / 'shared/build.gradle.kts').read_text(encoding='utf-8')
        self.assertIn('archTest', build)


class BaseContainsHeadTest(unittest.TestCase):
    """A change that is already in the base is a THIRD answer.

    After a push the branch IS the base, so there is no difference left to
    measure. The map used to answer "this change claims no test class", which
    reads like a verdict about a change that touches no test — and the caller
    that read it printed a green line about tests it never ran.
    """

    def _sandbox(self) -> pathlib.Path:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = pathlib.Path(tmp.name)
        subprocess.run(['git', 'init', '-q'], cwd=root, check=True)
        (root / 'config').mkdir()
        shutil.copy(
            impact.ROOT / 'config' / 'test-populations.properties',
            root / 'config' / 'test-populations.properties',
        )
        (root / 'a.txt').write_text('one\n', encoding='utf-8')
        subprocess.run(['git', 'add', '-A'], cwd=root, check=True)
        subprocess.run(
            ['git', '-c', 'user.email=t@example.com', '-c', 'user.name=test',
             'commit', '-qm', 'first'],
            cwd=root, check=True,
        )
        return root

    def _map(self, root: pathlib.Path, *args: str) -> tuple[int, str]:
        old_root = impact.ROOT
        impact.ROOT = root
        out = io.StringIO()
        try:
            with contextlib.redirect_stdout(out):
                code = impact.main(['--command', '--population', 'fast', *args])
        finally:
            impact.ROOT = old_root
        return code, out.getvalue()

    def test_a_change_already_in_the_base_is_reported_as_such(self):
        root = self._sandbox()
        code, output = self._map(root, '--base', 'HEAD')
        self.assertEqual(code, 0)
        self.assertIn(
            impact.BASE_CONTAINS_HEAD,
            output,
            "a change that is already inside the base is not a change that "
            "claims no test class",
        )

    def test_a_dirty_tree_is_not_that_answer(self):
        """An uncommitted change IS a difference, and the map answers about it."""
        root = self._sandbox()
        (root / 'b.txt').write_text('two\n', encoding='utf-8')
        code, output = self._map(root, '--base', 'HEAD')
        self.assertEqual(code, 0)
        self.assertNotIn(impact.BASE_CONTAINS_HEAD, output)
        self.assertIn(impact.EMPTY_SELECTION, output)

    def test_the_two_answers_are_different_lines(self):
        """A caller reads stdout by its line, so the two must not collide."""
        self.assertNotEqual(impact.BASE_CONTAINS_HEAD, impact.EMPTY_SELECTION)
        self.assertTrue(impact.BASE_CONTAINS_HEAD.startswith('test-impact-map:'))
        self.assertTrue(impact.EMPTY_SELECTION.startswith('test-impact-map:'))


class MviLibraryRootsTest(unittest.TestCase):
    """The library's platform source roots are production roots of the map.

    The library publishes ONE surface to every target it is compiled for, so a
    public declaration written in `jvmMain` or `androidMain` is published just
    as a `commonMain` one is. A map that does not know the platform root does
    not select the gate that pins the surface — and the gate that would have
    said "this is broken" is the one that did not run.
    """

    PLATFORM_SOURCE_SETS = ('jvmMain', 'androidMain')

    def _path(self, source_set: str) -> str:
        return f'mvi/src/{source_set}/kotlin/com/singularity/todo/core/ui/Platform.kt'

    def _surface_gate(self) -> impact.TestClass:
        """The gate that pins the published surface, taken from this repository.

        The gate is the repository's own, not a synthetic one: the promise this
        test makes is about the gate that actually runs.
        """
        gates = [
            test
            for test in impact.test_classes()
            if test.qualified_name.endswith('ConsumerApiVisibilityTest')
        ]
        self.assertTrue(gates, 'the repository has no gate that pins the published surface')
        return gates[0]

    def test_a_platform_source_root_of_the_library_is_production(self):
        """A source set that holds production code ends in `Main`.

        The rule is the name, so a platform added tomorrow is covered the day
        it appears; a list written down today would go stale the day a
        platform is added, and a stale list is a map that quietly stopped
        looking.
        """
        for source_set in self.PLATFORM_SOURCE_SETS:
            path = self._path(source_set)
            self.assertTrue(
                impact._is_production(path),
                f'{path} is production code',
            )
            self.assertEqual(
                {'commonMain'},
                impact._roots_for_path(path),
                f'{path} belongs to the tree of the module\'s commonMain — it is the same '
                'production code, and a gate that reads one can be broken by the other',
            )

    def test_a_change_in_a_platform_source_root_selects_the_surface_gate(self):
        """The gate that pins the published surface has to run.

        A public declaration added to a platform source set is published to
        every consumer, and the gate that says so is the one that has to run.
        """
        gate = self._surface_gate()
        self.assertEqual(':mvi-consumer:jvmTest', gate.task)

        for source_set in self.PLATFORM_SOURCE_SETS:
            path = self._path(source_set)
            selected, reasons = impact.map_tests([path], [gate])
            self.assertIn(
                gate.qualified_name,
                selected,
                f'a change in {path} must select the gate that pins the published surface',
            )
            self.assertTrue(
                any('reads the whole tree' in reason for reason in reasons),
                f'the reason says why the gate was selected: {reasons}',
            )

    def test_a_test_source_set_of_the_library_is_not_production(self):
        """A source set that holds tests ends in `Test`."""
        path = 'mvi/src/commonTest/kotlin/com/singularity/todo/core/ui/MviViewModelTest.kt'
        self.assertFalse(
            impact._is_production(path),
            f'{path} holds tests, not production code',
        )


class BuildFileTest(unittest.TestCase):
    """A build file is a build file at any depth.

    The `buildFiles` tree covered the root `build.gradle.kts` and
    `settings.gradle.kts` and not a module's own build script, so a change to
    `shared/build.gradle.kts` selected NOTHING — while the module-level plan
    selected eleven tasks for the same path. The two strategies disagreed
    exactly where a build file changed, and a false empty is indistinguishable
    from a change that breaks nothing.
    """

    def test_a_module_build_file_selects_the_build_file_tree(self):
        """The module's build script is the same tree as the root's.

        The assertion is against the repository's own tree: a promise about a
        tree nobody looked at is a promise about a tree that does not exist.
        """
        tests = impact.test_classes()
        root, _ = impact.map_tests(['build.gradle.kts'], tests)
        module, _ = impact.map_tests(['shared/build.gradle.kts'], tests)
        self.assertTrue(module, 'a module build file selects no test class')
        self.assertEqual(root, module)

    def test_the_settings_script_is_a_build_file(self):
        """The root's own build scripts are the tree they always were."""
        self.assertEqual({'buildFiles'}, impact._roots_for_path('settings.gradle.kts'))
        self.assertEqual({'buildFiles'}, impact._roots_for_path('build.gradle.kts'))

    def test_a_build_area_is_a_build_file(self):
        """The wrapper, the properties, the catalogue and the build logic.

        The module-level plan calls these the build areas and says that a
        change in one of them affects everything downstream. The map said that
        nothing claims them — the same false empty the module's own build
        script produced.
        """
        for path in (
            'gradle.properties',
            'gradle/libs.versions.toml',
            'gradle/wrapper/gradle-wrapper.properties',
            'build-logic/build.gradle.kts',
            'gradlew',
        ):
            self.assertEqual({'buildFiles'}, impact._roots_for_path(path), path)

    def test_the_rule_is_the_name_of_the_file(self):
        """The build script of every module is a build file.

        A source file that happens to carry a similar name is not one: the
        rule is the name the build gives the file, not the shape of it.
        """
        self.assertEqual(
            {'buildFiles'},
            impact._roots_for_path('core-base/build.gradle.kts'),
        )
        self.assertIsNone(
            impact._roots_for_path('docs/BuildFileNames.kt'),
        )


class SourceRootsInventoryTest(unittest.TestCase):
    """The production roots are written down once, and the build agrees.

    The inventory is `config/source-roots.properties`: one file the selector
    reads, instead of a list in the selector that can disagree with the build.
    A module that is missing from it is a module the map does not know, and a
    change in it selects nothing.
    """

    def _included_modules(self) -> set[str]:
        build = (impact.ROOT / 'settings.gradle.kts').read_text(encoding='utf-8')
        return {
            module.lstrip(':')
            for module in re.findall(r'include\("([^"]+)"\)', build)
        }

    def test_the_inventory_is_not_empty(self):
        self.assertTrue(impact.production_roots())

    def test_every_root_in_the_inventory_exists(self):
        """A root that is not on disk is a typo, and a typo is a silent hole."""
        for module, root in impact.production_roots().items():
            self.assertTrue(
                (impact.ROOT / root).is_dir(),
                f'{module} names the root {root}, which does not exist',
            )

    def test_every_module_in_the_inventory_is_a_module_of_the_build(self):
        """The inventory cannot name a module the build does not have."""
        included = self._included_modules()
        for module in impact.production_roots():
            self.assertIn(module, included, f'{module} is not a module of the build')

    def test_every_kmp_module_of_the_build_is_in_the_inventory(self):
        """A new KMP module without a registered root fails here.

        A module the inventory does not name is a module the map does not
        know: a change in it selects nothing, and nothing says so.
        """
        included = self._included_modules()
        for module in sorted(included):
            if not (impact.ROOT / module / 'src' / 'commonMain').is_dir():
                continue
            self.assertIn(
                module,
                impact.production_roots(),
                f'{module} holds production code and is not in the inventory',
            )

    def test_a_root_in_the_inventory_is_production(self):
        """The map recognises the roots the inventory names."""
        for module, root in impact.production_roots().items():
            path = f'{root}/kotlin/com/singularity/todo/X.kt'
            self.assertTrue(impact._is_production(path), f'{path} is production code')

    def test_the_inventory_feeds_the_common_main_tree(self):
        """The tree of `commonMain` is the inventory, not a second list."""
        for module, root in impact.production_roots().items():
            if not root.endswith('commonMain'):
                continue
            self.assertIn(f'{root}/', impact.TREE_PATHS['commonMain'])


if __name__ == '__main__':
    unittest.main()
