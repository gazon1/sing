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
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(SCRIPTS / "src"))
sys.path.insert(0, str(SCRIPTS))

import source_roots  # noqa: E402 — the path entry above is the reason for the late import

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

    def test_the_android_device_source_set_has_its_own_task(self):
        self.assertEqual('shared', impact.TEST_SOURCE_DIRS['shared/src/androidDeviceTest'])
        self.assertEqual(
            ':shared:connectedAndroidDeviceTest',
            impact.SOURCE_SET_TASKS['shared/src/androidDeviceTest'],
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
        # The map answers on stdout, and the answer over this repository is
        # thousands of lines long: a test that prints it drowns the runner's
        # own output — and the gate reads that output to see that the file ran
        # its tests. The answer is not what these tests assert on.
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(stderr):
            code = impact.main(['--command', '--base', 'origin/no-such-base-ref'])
        self.assertNotEqual(0, code)
        self.assertIn('origin/no-such-base-ref', stderr.getvalue())

    def test_an_empty_base_ref_is_refused(self):
        with self.assertRaises(impact.UnresolvableBaseRef):
            impact.changed_paths('')

        stderr = io.StringIO()
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(stderr):
            code = impact.main(['--command', '--base', ''])
        self.assertNotEqual(0, code)
        self.assertIn('does not resolve', stderr.getvalue())

    def test_the_zero_revision_falls_back_to_the_default_base_and_says_so(self):
        """The first push of a branch has no previous revision.

        The zero SHA names no commit: it is the absence of a baseline, not a
        comparison that found nothing. The map says so and falls back to the
        default base branch instead of reporting the zero SHA as a base it
        could not resolve.
        """
        stderr = io.StringIO()
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(stderr):
            impact.main(['--command', '--base', '0' * 40])
        self.assertIn('zero revision', stderr.getvalue())
        self.assertNotIn('0' * 40, stderr.getvalue())

    def test_a_broken_populations_file_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            (root / 'config').mkdir()
            (root / 'config' / 'test-populations.properties').write_text(
                'fast=fast\nfast=fast,slow\n',
                encoding='utf-8',
            )
            original_root = impact.ROOT
            impact.ROOT = root
            try:
                with self.assertRaises(impact.UnknownPopulation):
                    impact.populations()
                code = impact.main(['--command'])
            finally:
                impact.ROOT = original_root
        self.assertEqual(2, code)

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


class AppConfigRoutingTest(unittest.TestCase):
    """A Pkl change is a change to the application, not to the gates.

    `config/app-config/` holds the modules the build evaluates into the
    Kotlin that `commonMain` compiles. The map used to treat every file under
    `config/` as gate configuration, so a Pkl edit selected no consumer test —
    and a map that selects nothing is a map that says a broken build is fine.
    """

    def _tests(self) -> list[impact.TestClass]:
        return [
            test_class('com.singularity.todo.core.config.AppConfigValuesTest', 'core.config'),
            test_class('com.singularity.todo.core.config.AppConfigSourceTest', 'core.config'),
            test_class('com.singularity.todo.feature.tasks.TaskTest', 'feature.tasks'),
        ]

    def test_a_change_in_the_root_module_selects_the_tests_of_the_consumers(self):
        selected, _ = impact.map_tests(['config/app-config/AppConfig.pkl'], self._tests())

        self.assertIn('com.singularity.todo.core.config.AppConfigValuesTest', selected)
        self.assertIn('com.singularity.todo.feature.tasks.TaskTest', selected)

    def test_a_change_in_a_nested_module_selects_the_same_coverage(self):
        selected, _ = impact.map_tests(['config/app-config/parts/Deep.pkl'], self._tests())

        self.assertIn('com.singularity.todo.core.config.AppConfigValuesTest', selected)

    def test_the_allowlist_of_the_evaluation_selects_the_same_coverage(self):
        selected, _ = impact.map_tests(
            ['config/app-config/approved-environment.tsv'], self._tests()
        )

        self.assertIn('com.singularity.todo.core.config.AppConfigValuesTest', selected)

    def test_the_selection_is_never_empty_for_a_configuration_change(self):
        for path in (
            'config/app-config/AppConfig.pkl',
            'config/app-config/parts/Deep.pkl',
            'config/app-config/approved-environment.tsv',
        ):
            with self.subTest(path=path):
                selected, _ = impact.map_tests([path], self._tests())

                self.assertTrue(selected)

    def test_an_unrelated_config_file_selects_no_app_test(self):
        """The other files under `config/` are the tools' own — gate-only still holds."""
        selected, _ = impact.map_tests(['config/detekt/detekt.yml'], self._tests())

        self.assertEqual([], selected)

    def test_a_tree_wide_gate_is_selected_for_a_configuration_change(self):
        gate = test_class(
            'com.singularity.todo.arch.UnnamedGate',
            'arch',
            source='class UnnamedGate { }',
            task=':shared:archTest',
        )
        selected, _ = impact.map_tests(['config/app-config/AppConfig.pkl'], [gate])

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


class PlatformSourceRootsTest(unittest.TestCase):
    """A module's platform source roots are production roots of the map.

    A module publishes ONE surface to every target it is compiled for, so a
    public declaration written in `jvmMain` or `androidMain` is published just
    as a `commonMain` one is. A map that does not know the platform root does
    not select the gate that pins the surface — and the gate that would have
    said "this is broken" is the one that did not run.

    The roots are the inventory's now (`config/source-roots.tsv`), and the
    Gradle task checks that inventory against the build — so a platform root
    that appears tomorrow is a missing entry the build reports, and not a
    change the map silently stops seeing.
    """

    def _platform_roots(self) -> list[tuple[str, str]]:
        """The platform roots of the inventory: (module, source set)."""
        return [
            (root.module, root.source_set)
            for root in impact.INVENTORY.roots
            if root.source_set not in ('commonMain', 'main')
        ]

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

    def test_the_platform_roots_are_written_down(self):
        """A platform source set of a module is in the inventory.

        The rule that used to cover them — "a source set whose name ends in
        `Main` is production" — covered the platforms of today and said
        nothing about a module the rule never reached.
        """
        self.assertTrue(
            self._platform_roots(),
            'the inventory names no platform source set at all',
        )

    def test_a_platform_source_root_is_production(self):
        """A source set that holds production code is a production root."""
        for module, source_set in self._platform_roots():
            path = f'{module.lstrip(":")}/src/{source_set}/kotlin/com/singularity/todo/X.kt'
            self.assertTrue(
                impact._is_production(path),
                f'{path} is production code',
            )
            # The trees of a root are the INVENTORY's fact, not a rule of this
            # test: a platform source set of a KMP module belongs to the tree
            # of the module's commonMain (it is the same production code, and
            # a gate that reads one can be broken by the other), while a root
            # that names no tree belongs to none of them — and then the map
            # does not know what the file is for, so every tree-wide gate is
            # a candidate.
            trees = impact._roots_for_path(path)
            root = next(
                root
                for root in impact.INVENTORY.roots
                if root.module == module and root.source_set == source_set
            )
            if root.trees:
                self.assertEqual(
                    set(root.trees),
                    trees,
                    f'{path} belongs to the trees the inventory names for it',
                )
            else:
                self.assertIsNone(
                    trees,
                    f'{path} belongs to no tree of the inventory',
                )

    def test_a_change_in_a_platform_source_root_selects_the_surface_gate(self):
        """The gate that pins the published surface has to run.

        A public declaration added to a platform source set is published to
        every consumer, and the gate that says so is the one that has to run.
        """
        gate = self._surface_gate()
        self.assertEqual(':mvi-consumer:jvmTest', gate.task)

        path = 'shared/src/androidMain/kotlin/com/singularity/todo/core/backup/AndroidBackupCodec.kt'
        self.assertTrue(
            (impact.ROOT / path).is_file(),
            f'{path} is a file of the repository — the promise is about a real root',
        )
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
        """A source set that holds tests is not a production root."""
        path = 'mvi/src/commonTest/kotlin/com/singularity/todo/core/ui/MviViewModelTest.kt'
        self.assertFalse(
            impact._is_production(path),
            f'{path} holds tests, not production code',
        )


class AffectedTestCategoriesTest(unittest.TestCase):
    """A change in a root selects a CATEGORY of tests, and the category is
    the root's.

    The inventory says which directory holds production code. It does not say
    what a change there selects — and that is the promise that matters: a
    change in `androidMain` has to select what a change in `commonMain`
    selects, a change in an ordinary `src/main` selects the gates of the
    build and nothing of its own, and a change in a test source set selects
    the test itself and the gates that read the test tree.

    A root in the wrong category is a hole the inventory does not show: the
    file is covered, and the tests that would have caught it are not.
    """

    #: A production source set of a KMP module and the common code of the
    #: same scope — the platform set is the same production code.
    PLATFORM_CASES = (
        (
            'shared/src/androidMain/kotlin/com/singularity/todo/core/backup/AndroidBackupCodec.kt',
            'shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupCodec.kt',
        ),
        (
            'shared/src/jvmMain/kotlin/com/singularity/todo/core/auth/oauth/JvmOAuthBrowser.kt',
            'shared/src/commonMain/kotlin/com/singularity/todo/core/auth/oauth/OAuthBrowser.kt',
        ),
        (
            'shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/ui/components/SheetRestore.kt',
            'shared/src/commonMain/kotlin/com/singularity/todo/core/ui/components/SheetRestore.kt',
        ),
    )

    #: An ordinary `src/main` — the Android application and the MCP server.
    PLAIN_MAIN_CASES = (
        'androidApp/src/main/kotlin/com/singularity/todo/MainActivity.kt',
        'mcp-server/src/main/kotlin/com/singularity/todo/mcp/Main.kt',
    )

    #: The test source sets of the repository.
    TEST_CASES = (
        'shared/src/commonTest/kotlin/com/singularity/todo/core/ai/AiToolFiltersTest.kt',
        'mvi/src/commonTest/kotlin/com/singularity/todo/core/ui/mvi/EventBusContractTest.kt',
        'shared/src/androidDeviceTest/kotlin/com/singularity/todo/core/adk/graph/AdkGraphPrototypeDeviceTest.kt',
    )

    def setUp(self) -> None:
        self.tests = impact.test_classes()
        self.tree_wide = [test for test in self.tests if impact._is_tree_wide(test)]
        self.gates = {test.qualified_name for test in self.tree_wide}

    def _select(self, path: str) -> set[str]:
        """The tests a change in that path selects."""
        self.assertTrue(
            (impact.ROOT / path).is_file(),
            f'{path} is a file of the repository — the promise is about a real root',
        )
        selected, _ = impact.map_tests([path], self.tests)
        return set(selected)

    def _scope_of(self, path: str) -> str:
        """The scope the map reads from the path of that root."""
        return impact._scope_from_tail(path.split('/src/', 1)[-1])

    def _scope_tests(self, scope: str) -> set[str]:
        """The tests of that scope."""
        return {test.qualified_name for test in self.tests if test.scope == scope}

    def _assert_selects_the_gates(self, path: str, selected: set[str]) -> None:
        """The gates that read the whole tree are selected."""
        self.assertTrue(
            self.gates <= selected,
            f'a change in {path} leaves a gate that reads the whole tree out',
        )

    def test_a_change_in_a_common_main_root_selects_the_gates_and_its_scope(self):
        """A production source set selects the gates of the tree and the tests of its scope."""
        path = 'shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupCodec.kt'
        selected = self._select(path)
        self.assertTrue(impact._is_production(path), f'{path} is production code')
        self.assertEqual({'commonMain'}, impact._roots_for_path(path), path)
        self._assert_selects_the_gates(path, selected)
        scope = self._scope_of(path)
        scope_tests = self._scope_tests(scope)
        self.assertTrue(scope_tests, f'the repository has no test of the {scope} scope')
        self.assertTrue(
            scope_tests <= selected,
            f'a change in {path} leaves a test of the {scope} scope out',
        )

    def test_a_change_in_a_platform_root_selects_what_the_common_code_selects(self):
        """A platform source set is the same production code as `commonMain`.

        The rule that used to cover the platforms — "a source set whose name
        ends in `Main` is production" — covered them without anybody saying
        what a change there selects. The inventory says which directory holds
        the code; the map says what that code can break.
        """
        for platform, common in self.PLATFORM_CASES:
            with self.subTest(root=platform):
                selected = self._select(platform)
                self.assertTrue(impact._is_production(platform), f'{platform} is production code')
                self.assertEqual({'commonMain'}, impact._roots_for_path(platform), platform)
                self._assert_selects_the_gates(platform, selected)
                scope = self._scope_of(platform)
                self.assertEqual(scope, self._scope_of(common), 'the same scope as the common code')
                scope_tests = self._scope_tests(scope)
                self.assertTrue(scope_tests, f'the repository has no test of the {scope} scope')
                self.assertTrue(
                    scope_tests <= selected,
                    f'a change in {platform} selects less than a change in the common code',
                )

    def test_a_change_in_an_ordinary_main_root_selects_the_gates_of_the_build(self):
        """An ordinary `src/main` is production code in no tree of the map.

        The Android application and the MCP server keep their code in
        `src/main`, and that directory belongs to no tree: a change there
        selects the gates that read the whole build — and nothing of a scope
        of its own, because the map names no scope for it.
        """
        for path in self.PLAIN_MAIN_CASES:
            with self.subTest(root=path):
                selected = self._select(path)
                self.assertTrue(impact._is_production(path), f'{path} is production code')
                self.assertIsNone(impact._roots_for_path(path), f'{path} belongs to no tree')
                self._assert_selects_the_gates(path, selected)
                self.assertTrue(
                    selected <= self.gates,
                    f'{path} selects a test of its own: {sorted(selected - self.gates)}',
                )

    def test_a_change_in_a_test_source_set_selects_the_test_and_the_test_tree(self):
        """A test source set is not production code: the test itself runs.

        A test source set that the map called production would make every
        test of the tree a candidate for every change in the code — and the
        map would say so with a straight face.
        """
        for path in self.TEST_CASES:
            with self.subTest(root=path):
                selected = self._select(path)
                self.assertFalse(impact._is_production(path), f'{path} holds tests, not production code')
                itself = [test for test in self.tests if impact._relative(test.path) == path]
                self.assertEqual(1, len(itself), f'{path} is a test class of the repository')
                self.assertIn(
                    itself[0].qualified_name,
                    selected,
                    'a changed test is a test that has to run',
                )
                test_tree_gates = {
                    test.qualified_name
                    for test in self.tree_wide
                    if 'testSources' in (impact.roots_read_by(test) or set())
                }
                self.assertTrue(test_tree_gates, 'the repository has no gate that reads the test tree')
                self.assertTrue(
                    test_tree_gates <= selected,
                    f'a change in {path} leaves a gate that reads the test tree out',
                )


class ProductionFallbackTest(unittest.TestCase):
    """Production code the selector cannot read — the conservative fallback.

    A Java file, a resource, a properties file: production code that the
    Kotlin rules cannot narrow. The map does not parse Java to find the
    classes it declares, so the selection falls back to the tests of the
    module that owns the file and of the modules that compile against it.

    The failure this refuses: a change in a Java file selects the gates of a
    tree and NOTHING else — and the report says the change breaks no test,
    while the test that knows the class never ran.
    """

    #: A Java file in a production root of the KMP library.
    JAVA_FILE = (
        'shared/src/jvmMain/java/com/singularity/todo/core/auth/oauth/SomeService.java'
    )

    #: A resource in a production root — the strings of the shared module.
    RESOURCE_FILE = 'shared/src/commonMain/composeResources/values/strings.xml'

    #: A Kotlin file in the same root: the precise strategy still applies.
    KOTLIN_FILE = (
        'shared/src/jvmMain/kotlin/com/singularity/todo/core/auth/oauth/JvmOAuthBrowser.kt'
    )

    #: A file that is not production code at all.
    DOCUMENT = 'docs/decisions/2026-12-07-something.md'

    #: A file that is not production code and that a tree of the map reads —
    #: a flow of the maestro suite.
    FLOW = 'Maestro/flows/tasks/create-task.yaml'

    def setUp(self):
        self.tests = [
            test_class(
                'com.singularity.todo.feature.tasks.TaskTest',
                'feature.tasks',
                module='shared',
            ),
            test_class(
                'com.singularity.todo.feature.agenda.AgendaTest',
                'feature.agenda',
                module='shared',
            ),
            test_class(
                'com.singularity.todo.arch.TreeWideGateTest',
                '',
                body=(
                    'class TreeWideGateTest {'
                    ' private fun files(): List<File> = commonMain.walkTopDown()'
                    ' }'
                ),
                module='shared',
            ),
            test_class(
                'com.singularity.todo.desktop.DesktopTest',
                'desktop',
                module='desktopApp',
                task=':desktopApp:test',
            ),
            test_class(
                'com.singularity.todo.core.ui.EventBusTest',
                'core.ui',
                module='mvi',
                task=':mvi:jvmTest',
            ),
        ]

    def _fallback_expected(self, path: str) -> list[str]:
        """The rule, applied to the test classes of this test.

        The tests of the module that owns the file and of the modules that
        compile against it, plus the gates that read a whole tree.
        """
        module = impact.INVENTORY.module_of(path)
        reach = impact._reach_of(module) if module else set()
        return sorted(
            test.qualified_name
            for test in self.tests
            if test.module in reach or impact._is_tree_wide(test)
        )

    def _gates(self) -> list[str]:
        """The gates that read a whole tree — the narrowest selection there is."""
        return sorted(
            test.qualified_name
            for test in self.tests
            if impact._is_tree_wide(test)
        )

    def test_a_java_file_selects_the_tests_of_the_module_and_not_only_the_gates(self):
        """A Java file is production code, and the map reads it as such."""
        selected, reasons = impact.map_tests([self.JAVA_FILE], self.tests)
        self.assertEqual(selected, self._fallback_expected(self.JAVA_FILE))
        self.assertIn(
            'com.singularity.todo.feature.tasks.TaskTest',
            selected,
            'the test of the module that owns the Java file has to run',
        )
        self.assertNotEqual(selected, self._gates(), 'the selection is the gates and nothing else')
        self.assertTrue(
            any('the conservative fallback' in reason for reason in reasons),
            f'the fallback is not reported: {reasons}',
        )

    def test_a_module_the_change_does_not_reach_is_left_out(self):
        """The fallback is the reach of the module, and not the whole suite."""
        selected, _ = impact.map_tests([self.JAVA_FILE], self.tests)
        self.assertNotIn(
            'com.singularity.todo.core.ui.EventBusTest',
            selected,
            'a module that does not compile against the changed one is left out',
        )

    def test_a_resource_in_a_production_root_selects_the_tests_of_the_module(self):
        """A resource is production code too, and it can change the behaviour."""
        selected, reasons = impact.map_tests([self.RESOURCE_FILE], self.tests)
        self.assertEqual(selected, self._fallback_expected(self.RESOURCE_FILE))
        self.assertIn(
            'com.singularity.todo.feature.tasks.TaskTest',
            selected,
            'the test of the module that owns the resource has to run',
        )
        self.assertTrue(
            any('the conservative fallback' in reason for reason in reasons),
            f'the fallback is not reported: {reasons}',
        )

    def test_a_kotlin_file_keeps_the_precise_strategy(self):
        """The Kotlin rules still say WHICH tests of the module can break."""
        selected, _ = impact.map_tests([self.KOTLIN_FILE], self.tests)
        self.assertEqual(selected, self._gates())
        self.assertNotIn(
            'com.singularity.todo.feature.tasks.TaskTest',
            selected,
            'a Kotlin file is not widened to the whole module',
        )

    def test_a_file_outside_the_production_roots_selects_no_extra_test(self):
        """The fallback is for production code and for nothing else."""
        selected, reasons = impact.map_tests([self.DOCUMENT], self.tests)
        self.assertEqual(selected, [])
        self.assertTrue(any('gates' in reason for reason in reasons))

        selected, reasons = impact.map_tests([self.FLOW], self.tests)
        self.assertEqual(
            selected,
            self._gates(),
            'a flow selects the gates that read a tree and nothing else',
        )
        self.assertNotIn(
            'com.singularity.todo.feature.tasks.TaskTest',
            selected,
            'a file outside the production roots does not select the tests of a module',
        )

    def test_a_module_the_graph_does_not_name_selects_every_test(self):
        """An unknown reach is not a narrow one: the answer is everything."""
        old = impact.REACH
        impact.REACH = {}
        try:
            selected, reasons = impact.map_tests([self.JAVA_FILE], self.tests)
        finally:
            impact.REACH = old
        self.assertEqual(
            selected,
            sorted(test.qualified_name for test in self.tests),
            'a module nobody can name a reach for selects the whole population',
        )
        self.assertTrue(any('every test' in reason for reason in reasons))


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

    def test_a_look_alike_of_a_build_file_is_not_a_build_file(self):
        """A file that LOOKS like a build file is not one.

        The rule matches the exact path of a root file and the exact
        directory of a build area, and a prefix match is not a path match:
        `gradlew-wrapper` is not the wrapper, and `gradle.properties.backup`
        is not the properties file. A look-alike in the build tree widens the
        selection for a file that changes nothing.
        """
        for path in (
            'gradlew-wrapper',
            'gradlew2',
            'gradle.properties.backup',
            'gradlew.bat.bak',
            'gradle-wrapper/libs.versions.toml',
            'gradle-wrapper-backup/gradle-wrapper.properties',
            'build-logic-extra/src/main/kotlin/X.kt',
            'build-logic-old/src/main/kotlin/X.kt',
            'docs/gradle.properties',
        ):
            self.assertFalse(impact._is_build_file(path), path)
            self.assertIsNone(impact._roots_for_path(path), path)

    def test_a_settings_script_of_a_nested_build_is_a_build_file(self):
        """A build script is a build script wherever it sits.

        A nested build has a settings script of its own, and a change to it
        changes a build — the same tree as the root script's.
        """
        for path in (
            'settings.gradle.kts',
            'core-base/settings.gradle.kts',
            'tools/unwritten-properties/settings.gradle.kts',
        ):
            self.assertEqual({'buildFiles'}, impact._roots_for_path(path), path)


class SourceRootsInventoryTest(unittest.TestCase):
    """The production roots are written down once, and the build agrees.

    The inventory is `config/source-roots.tsv`: one file the selector reads,
    instead of a list in the selector that can disagree with the build. A
    module that is missing from it is a module the map does not know, and a
    change in it selects nothing.

    The Gradle task checks the inventory against the build — the model of the
    real project and source sets — and the judge of that task has its own
    tests (`scripts/tests/test_check_source_roots.py`). What is asserted
    here is what the SELECTOR needs of the inventory: that it loads, that
    every root it names is a real root of the module it names, and that no
    production source set of a mapped module is missing from it.
    """

    def test_the_inventory_loads_without_problems(self):
        """The inventory of this repository is a readable one."""
        self.assertEqual((), impact.INVENTORY_PROBLEMS)

    def test_the_inventory_is_not_empty(self):
        self.assertTrue(impact.INVENTORY.roots)

    def test_every_root_in_the_inventory_exists(self):
        """A root that is not on disk is a typo, and a typo is a silent hole."""
        for source_root in impact.INVENTORY.roots:
            self.assertTrue(
                (impact.ROOT / source_root.path).is_dir(),
                f'{source_root.label} names the root {source_root.path}, which does not exist',
            )

    def test_a_root_in_the_inventory_is_production(self):
        """The map recognises the roots the inventory names."""
        for source_root in impact.INVENTORY.roots:
            path = f'{source_root.path}/kotlin/com/singularity/todo/X.kt'
            self.assertTrue(impact._is_production(path), f'{path} is production code')

    def test_the_inventory_feeds_the_common_main_tree(self):
        """The tree of `commonMain` is the inventory, not a second list."""
        for source_root in impact.INVENTORY.roots:
            if 'commonMain' not in source_root.trees:
                continue
            self.assertIn(f'{source_root.path}/', impact.TREE_PATHS['commonMain'])

    def test_the_modules_the_selector_does_not_map_are_written_down(self):
        """"Not covered" is a fact, and it is written down.

        A module that is in neither file is a module the build has and the
        inventory does not know — and the Gradle task says so. The modules
        the selector does not map are in the exclusion file, each with the
        reason a reader needs to judge it.
        """
        excluded = {exclusion.module for exclusion in impact.INVENTORY.excluded}
        self.assertTrue(excluded, 'the inventory excludes no module at all')
        for exclusion in impact.INVENTORY.excluded:
            self.assertTrue(exclusion.reason, f'{exclusion.module} is excluded without a reason')


class InventoryValidationTest(unittest.TestCase):
    """A broken inventory is a loud failure, not a smaller selection.

    The selector reads the inventory on its hot path, and a line it cannot
    read is a root the map does not know — a change there selects fewer
    tests, and nothing says so. So the loader is strict: it refuses the
    inventory and names EVERY problem it found, and the map refuses to answer
    over a broken one.
    """

    def _tree(
        self,
        roots: tuple[tuple[str, str, str, str], ...] = (),
        excluded: tuple[tuple[str, str, str], ...] = (),
        directories: tuple[str, ...] = ('app/src/commonMain',),
        write_roots: bool = True,
    ) -> pathlib.Path:
        """A checkout with an inventory in it."""
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = pathlib.Path(tmp.name)
        (root / 'config').mkdir()
        if write_roots:
            (root / 'config' / 'source-roots.tsv').write_text(
                ''.join('\t'.join(entry) + '\n' for entry in roots),
                encoding='utf-8',
            )
        (root / 'config' / 'source-roots-excluded.tsv').write_text(
            ''.join('\t'.join(entry) + '\n' for entry in excluded),
            encoding='utf-8',
        )
        for directory in directories:
            (root / directory).mkdir(parents=True, exist_ok=True)
        return root

    def _problems(self, root: pathlib.Path) -> tuple[str, ...]:
        """The problems of the inventory of that checkout."""
        with self.assertRaises(source_roots.InventoryError) as caught:
            source_roots.load(root)
        return caught.exception.problems

    def _assert_says(self, root: pathlib.Path, expected: str) -> None:
        problems = self._problems(root)
        self.assertTrue(
            any(expected in problem for problem in problems),
            f'no problem says {expected!r}: {problems}',
        )

    def test_a_valid_inventory_loads(self):
        """The fixture of the other tests is a readable inventory."""
        root = self._tree(
            roots=((':app', 'commonMain', 'app/src/commonMain', 'commonMain'),),
            excluded=((':other', 'not mapped by decision', 'a command line tool'),),
        )
        inventory = source_roots.load(root)
        self.assertEqual(1, len(inventory.roots))
        self.assertEqual(1, len(inventory.excluded))

    def test_a_module_declared_twice_is_refused(self):
        """Two entries for one source set are two answers to one question."""
        root = self._tree(roots=(
            (':app', 'commonMain', 'app/src/commonMain', 'commonMain'),
            (':app', 'commonMain', 'app/src/commonMain', '-'),
        ))
        self._assert_says(root, 'is declared twice')

    def test_a_root_declared_twice_is_refused(self):
        """The same directory under two modules is one root, not two."""
        root = self._tree(
            roots=(
                (':app', 'commonMain', 'app/src/commonMain', 'commonMain'),
                (':other', 'commonMain', 'app/src/commonMain', 'commonMain'),
            ),
            excluded=(),
        )
        self._assert_says(root, 'is declared twice')

    def test_a_malformed_entry_is_refused(self):
        """A line that is not four fields is not a root."""
        root = self._tree(roots=(
            (':app', 'commonMain', 'app/src/commonMain', 'commonMain'),
            (':app', 'jvmMain', 'app/src/jvmMain'),
        ))
        self._assert_says(root, 'expected 4 tab-separated fields')

    def test_an_unknown_module_is_refused(self):
        """A module that is not a Gradle path names no module of the build."""
        root = self._tree(roots=(
            ('app', 'commonMain', 'app/src/commonMain', 'commonMain'),
        ))
        self._assert_says(root, 'must be a Gradle path')

    def test_the_loader_leaves_the_ownership_of_a_root_to_the_build(self):
        """Who owns a root is a fact of the build, and not of the loader.

        The model carries the directory of every module, and the judge
        compares the root with it (`scripts/tests/test_source_roots_model.py`).
        A loader that spelled the directory out of the module name would
        decide a build's fact by a convention — and a module whose project
        directory is not the one its name spells out would be refused.
        """
        root = self._tree(roots=(
            (':app', 'commonMain', 'other/src/commonMain', 'commonMain'),
        ), directories=('other/src/commonMain',))
        inventory = source_roots.load(root)
        self.assertEqual(1, len(inventory.roots))

    def test_the_loader_does_not_guess_from_the_name_of_a_source_set(self):
        """The NAME of a source set says nothing about production code.

        The build says what is production — the judge compares the inventory
        with the model of the build — so the loader does not refuse a source
        set whose name looks like a test one. A name can be production in
        another build, and a rule in Python that guessed it would forbid a
        real root.
        """
        root = self._tree(roots=(
            (':app', 'commonTest', 'app/src/commonTest', 'commonMain'),
        ), directories=('app/src/commonTest',))
        inventory = source_roots.load(root)
        self.assertEqual(1, len(inventory.roots))

    def test_a_root_that_does_not_exist_is_refused(self):
        """A root that is not on disk is a typo, and a typo is a silent hole."""
        root = self._tree(roots=(
            (':app', 'jvmMain', 'app/src/jvmMain', 'commonMain'),
        ))
        self._assert_says(root, 'which does not exist')

    def test_an_absolute_root_is_refused(self):
        """A root outside the repository is a root of another checkout."""
        root = self._tree(roots=(
            (':app', 'commonMain', '/etc/app', 'commonMain'),
        ))
        self._assert_says(root, 'must be relative to the repository root')

    def test_a_root_with_a_comma_is_refused(self):
        """The model of the build lists the directories comma-separated.

        A root with a comma in it cannot be named in the model, so it cannot
        be compared with the directories the build compiles from.
        """
        root = self._tree(roots=(
            (':app', 'commonMain', 'app/src/common,Main', 'commonMain'),
        ), directories=('app/src/common,Main',))
        self._assert_says(root, 'must not contain a comma')

    def test_a_root_that_leaves_the_repository_is_refused(self):
        """A `..` in the root points the map at a directory that is not here."""
        root = self._tree(roots=(
            (':app', 'commonMain', 'app/../other', 'commonMain'),
        ))
        self._assert_says(root, 'must not leave the repository')

    def test_a_deleted_inventory_is_refused(self):
        """An inventory nobody wrote is not an empty inventory."""
        root = self._tree(write_roots=False)
        self._assert_says(root, 'config/source-roots.tsv is missing')

    def test_a_deleted_exclusion_file_is_refused(self):
        """"Not covered" is a fact, and it is written down in a file too."""
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = pathlib.Path(tmp.name)
        (root / 'config').mkdir()
        self._assert_says(root, 'config/source-roots-excluded.tsv is missing')

    def test_an_exclusion_with_an_unknown_category_is_refused(self):
        """A category nobody knows is a category nobody checks."""
        root = self._tree(excluded=((':app', 'left out', 'because'),))
        self._assert_says(root, 'is excluded with the category `left out`')

    def test_an_exclusion_without_a_category_is_refused(self):
        """The category is what makes the exclusion checkable."""
        root = self._tree(excluded=((':app', '', 'because'),))
        self._assert_says(root, ':app is excluded without a category')

    def test_an_exclusion_without_a_reason_is_refused(self):
        """A reader has to be able to judge the decision."""
        root = self._tree(excluded=((':app', 'not mapped by decision', ''),))
        self._assert_says(root, ':app is excluded without a reason')
    def test_a_module_that_is_mapped_and_excluded_is_refused(self):
        """A module cannot be covered and uncovered at the same time."""
        root = self._tree(
            roots=((':app', 'commonMain', 'app/src/commonMain', 'commonMain'),),
            excluded=((':app', 'not mapped by decision', 'not mapped'),),
        )
        self._assert_says(root, 'is in the inventory and :app is excluded')

    def test_every_problem_is_reported_at_once(self):
        """A reader that stops at the first problem makes the author come
        back for the next one."""
        root = self._tree(roots=(
            (':app', 'commonMain', 'app/src/commonMain', 'commonMain'),
            (':app', 'commonMain', 'app/src/commonMain', '-'),
            (':app', 'jvmMain', 'app/src/jvmMain'),
        ))
        problems = self._problems(root)
        self.assertGreaterEqual(len(problems), 2, problems)


class SelectorRefusesBrokenInventoryTest(unittest.TestCase):
    """The map does not answer over an inventory it could not read.

    An empty selection and a broken input look the same to a caller: both
    are "nothing to run". One of them is an answer, and the other is a
    failure — so the failure exits with a code of its own and says what is
    wrong.
    """

    def test_the_map_refuses_to_answer_over_a_broken_inventory(self):
        old = impact.INVENTORY_PROBLEMS
        impact.INVENTORY_PROBLEMS = ('config/source-roots.tsv is missing',)
        errors = io.StringIO()
        try:
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(errors):
                code = impact.main([])
        finally:
            impact.INVENTORY_PROBLEMS = old
        self.assertEqual(2, code)
        self.assertIn('config/source-roots.tsv is missing', errors.getvalue())


class RealGitDiffTest(unittest.TestCase):
    """The map over a REAL git diff — the comparison CI makes.

    The rules above are exercised against synthetic trees: the paths are
    handed to the map, and the map answers. What they do not exercise is the
    part BETWEEN the checkout and the rules: the diff itself, the paths it
    names, and the command the map prints from it.

    So the fixture here is a real repository with real commits, and the map
    is asked the question CI asks. A changed test file that maps to no class
    is the failure this class exists to prevent: the CI step reads "the
    change selects no test class", the job is green, and the tests the change
    touched never ran.
    """

    FAST_TEST = (
        'package com.singularity.todo.core.probe\n\n'
        'import org.junit.jupiter.api.Tag\n'
        'import org.junit.jupiter.api.Test\n\n'
        '@Tag("fast")\n'
        'class FastProbeTest {\n'
        '    @Test\n'
        '    fun probe() {}\n'
        '}\n'
    )

    SLOW_TEST = (
        'package com.singularity.todo.core.probe\n\n'
        'import org.junit.jupiter.api.Tag\n'
        'import org.junit.jupiter.api.Test\n\n'
        '@Tag("slow")\n'
        'class SlowProbeTest {\n'
        '    @Test\n'
        '    fun probe() {}\n'
        '}\n'
    )

    def setUp(self):
        self.real_root = impact.ROOT
        self.repo = pathlib.Path(tempfile.mkdtemp(prefix='impact-map-git-'))
        self.addCleanup(shutil.rmtree, self.repo, ignore_errors=True)
        # The git environment of a hook names ANOTHER repository: a fixture
        # that inherits GIT_DIR commits into the repository the hook is about.
        self.env = {key: value for key, value in os.environ.items()
                    if not key.startswith('GIT_')}
        self.env.update({
            'GIT_AUTHOR_NAME': 'impact map',
            'GIT_AUTHOR_EMAIL': 'impact@example.invalid',
            'GIT_COMMITTER_NAME': 'impact map',
            'GIT_COMMITTER_EMAIL': 'impact@example.invalid',
        })
        self.git('init', '--quiet', '-b', 'main')
        # The populations are declared in ONE file, and the map reads the same
        # one the build reads — so the fixture carries the repository's file.
        (self.repo / 'config').mkdir(parents=True, exist_ok=True)
        shutil.copy(
            self.real_root / 'config/test-populations.properties',
            self.repo / 'config/test-populations.properties',
        )

    def tearDown(self):
        impact.ROOT = self.real_root

    def git(self, *args: str) -> str:
        result = subprocess.run(
            ['git', *args],
            cwd=self.repo,
            capture_output=True,
            text=True,
            check=True,
            env=self.env,
        )
        return result.stdout.strip()

    def write(self, relative: str, text: str) -> pathlib.Path:
        path = self.repo / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding='utf-8')
        return path

    def commit(self, message: str) -> str:
        self.git('add', '-A')
        self.git('commit', '--quiet', '-m', message)
        return self.git('rev-parse', 'HEAD')

    def run_map(self, base: str) -> tuple[int, str, str]:
        """The map's own answer, over the fixture repository."""
        impact.ROOT = self.repo
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = impact.main(['--command', '--population', 'fast', '--base', base])
        return code, out.getvalue(), err.getvalue()

    def _base(self) -> str:
        """A repository that holds one fast test and one slow test."""
        self.write('shared/src/jvmTest/kotlin/com/singularity/todo/core/probe/FastProbeTest.kt',
                   self.FAST_TEST)
        self.write('shared/src/jvmTest/kotlin/com/singularity/todo/core/probe/SlowProbeTest.kt',
                   self.SLOW_TEST)
        return self.commit('the tests')

    def test_a_changed_jvm_test_selects_its_class(self):
        """A changed test is a test that has to run.

        The file is changed, committed, and the map is asked over the real
        diff — the question CI asks.
        """
        base = self._base()
        self.write('shared/src/jvmTest/kotlin/com/singularity/todo/core/probe/FastProbeTest.kt',
                   self.FAST_TEST + '\n// a change\n')
        self.commit('the change')

        code, out, _ = self.run_map(base)

        self.assertEqual(0, code)
        self.assertNotIn(impact.EMPTY_SELECTION, out)
        self.assertIn(':shared:jvmTest', out)
        self.assertIn('--tests com.singularity.todo.core.probe.FastProbeTest', out)

    def test_a_new_jvm_test_selects_its_class(self):
        """A test file that did not exist a moment ago is a test that has to run."""
        base = self._base()
        self.write('shared/src/jvmTest/kotlin/com/singularity/todo/core/probe/NewProbeTest.kt',
                   self.FAST_TEST.replace('FastProbeTest', 'NewProbeTest'))
        self.commit('the new test')

        code, out, _ = self.run_map(base)

        self.assertEqual(0, code)
        self.assertNotIn(impact.EMPTY_SELECTION, out)
        self.assertIn('--tests com.singularity.todo.core.probe.NewProbeTest', out)

    def test_the_command_names_the_task_of_the_source_set(self):
        """The command names the task that runs the class — the JVM task."""
        base = self._base()
        self.write('shared/src/jvmTest/kotlin/com/singularity/todo/core/probe/FastProbeTest.kt',
                   self.FAST_TEST + '\n// a change\n')
        self.commit('the change')

        _, out, _ = self.run_map(base)

        self.assertIn('./gradlew :shared:jvmTest -Ptest.population=fast', out)

    def test_a_slow_test_is_not_run_by_the_fast_population(self):
        """The fast population runs the fast class and names the slow one as dropped."""
        base = self._base()
        self.write('shared/src/jvmTest/kotlin/com/singularity/todo/core/probe/FastProbeTest.kt',
                   self.FAST_TEST + '\n// a change\n')
        self.write('shared/src/jvmTest/kotlin/com/singularity/todo/core/probe/SlowProbeTest.kt',
                   self.SLOW_TEST + '\n// a change\n')
        self.commit('the change')

        code, out, err = self.run_map(base)

        self.assertEqual(0, code)
        self.assertIn('--tests com.singularity.todo.core.probe.FastProbeTest', out)
        self.assertNotIn('SlowProbeTest', out)
        self.assertIn('dropped: com.singularity.todo.core.probe.SlowProbeTest', err)

    def test_a_doc_change_may_select_nothing(self):
        """A change that touches no app test keeps the right to select nothing.

        The empty selection is an answer for a change that genuinely needs no
        app test — banning it would make every documentation change run the
        whole suite.
        """
        base = self._base()
        self.write('docs/decisions/2026-12-17-a-probe.md', '# a probe\n')
        self.commit('a document')

        code, out, _ = self.run_map(base)

        self.assertEqual(0, code)
        self.assertIn(impact.EMPTY_SELECTION, out)

    def test_a_base_that_does_not_resolve_is_an_error(self):
        """A comparison that could not be made is not a comparison that found nothing.

        The exit code is the error the CI step turns into a failed job: a
        selection that failed and a selection that found nothing must not look
        the same to the caller.
        """
        self._base()

        code, out, err = self.run_map('no-such-base-ref')

        self.assertEqual(2, code)
        self.assertNotIn(impact.EMPTY_SELECTION, out)
        self.assertIn('no-such-base-ref', err)


class RepositoryTestSourceSetsTest(unittest.TestCase):
    """Every test source set of the repository is known to the map.

    A source set the map does not know is a test file the map cannot place:
    the change reads as "this change claims no test class", the CI job is
    green, and the tests the change touched never ran. The set is therefore
    the repository's, and this test holds the map to it — a new module with
    tests cannot be added without the map learning where they live.

    The instrumented source sets are outside the map's answer: they run on a
    device, in their own lane. The fixture trees are outside it too: they
    are not the repository's modules.
    """

    #: The directories that are not the repository's modules.
    #:
    #: `build-logic` holds an INCLUDED build — the Pkl codegen plugin (#3798)
    #: is a Gradle build of its own, and the root build reaches its tests
    #: through the bridge task `:pklPluginTest`. That task is not a test task
    #: of this build: it takes no `--tests` filter, and the filter is how this
    #: map narrows a run. The map cannot place the plugin's classes, and it
    #: does not have to: a change under `build-logic/` is a change to the BUILD
    #: (`BUILD_AREAS`), and the plugin's tests run in their own CI lane on
    #: every change that touches the build.
    NOT_A_MODULE = ('build-investigation', 'build-logic', 'scripts')

    #: The instrumented source sets — they run on a device, in their own lane.
    INSTRUMENTED = 'androidTest'

    def _test_source_sets(self) -> set[str]:
        root = impact.ROOT
        found: set[str] = set()
        for dirpath, dirnames, _ in os.walk(root):
            relative = pathlib.Path(dirpath).relative_to(root)
            parts = relative.parts
            if any(part in {'build', '.git', '.gradle', 'node_modules'}
                   for part in parts):
                dirnames[:] = []
                continue
            if any(part in self.NOT_A_MODULE for part in parts):
                dirnames[:] = []
                continue
            if not parts or parts[-1] != 'src':
                continue
            for name in list(dirnames):
                if name.endswith('Test') or name == 'test':
                    found.add((relative / name).as_posix())
        return found

    def test_every_test_source_set_of_the_repository_is_known(self):
        unknown = sorted(
            source_set
            for source_set in self._test_source_sets()
            if self.INSTRUMENTED not in source_set
            and source_set not in impact.CONDITIONAL_SOURCE_SETS
            and source_set not in impact.TEST_SOURCE_DIRS
        )
        self.assertEqual([], unknown)

    def test_a_conditional_source_set_is_not_in_the_map(self):
        """A source set whose module is not in the default build stays out.

        The map names a Gradle task, and the task has to exist in the build
        that runs it: a command that named `:pro:testDebugUnitTest` in the
        default build would fail on a task that is not there.
        """
        for source_set in impact.CONDITIONAL_SOURCE_SETS:
            self.assertNotIn(source_set, impact.TEST_SOURCE_DIRS)

    def test_every_known_source_set_has_a_task(self):
        missing = sorted(
            source_set
            for source_set in impact.TEST_SOURCE_DIRS
            if source_set not in impact.SOURCE_SET_TASKS
        )
        self.assertEqual([], missing)


if __name__ == '__main__':
    unittest.main()
