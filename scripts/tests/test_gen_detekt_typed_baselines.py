#!/usr/bin/env python3
"""Tests for gen-detekt-typed-baselines.py.

The script merges the baselines the per-compilation create-baseline tasks
wrote into one baseline per module. The list of modules AND the list of tasks
come from the build, and the failure modes that matter are all silent when
they happen:

  * a finding the committed file does not cover is not detected, so the gate
    keeps running against a baseline that no longer describes the tree;
  * an entry of the committed file that the run does not report is a finding
    of another tree, and a file that treats it as a drift is a file that
    refuses the tree it is written for;
  * a file the build did not name is read as if it were evidence, so a
    leftover of an earlier build decides what the baseline holds;
  * a module the build declares and the script does not know about is not
    written at all, so the gate judges it against the findings of an older
    tree.

So the tests here plant a file that does not cover the findings and a leftover
file, and assert that the script says so; and they run the generator the way
the build does — the build names the module and the tasks, so a module that
joins the build needs nothing written here.

The check asks ONE question, and it is the question that holds for every tree:
does the committed baseline cover every finding of the fresh run? A finding
the file does not cover is a finding the analysis reports and the build fails
on. An entry of the file that the run does not report is a finding of ANOTHER
tree (CI checks out the MERGE RESULT of a pull request, and the file describes
the branch it was written on): it hides nothing, it is reported, and the
ratchet governs the size of the file.
"""

import importlib.util
import pathlib
import tempfile
import unittest

from click.testing import CliRunner

SCRIPT = (
    pathlib.Path(__file__).resolve().parent.parent / 'gen-detekt-typed-baselines.py'
)

_spec = importlib.util.spec_from_file_location('gen_detekt_typed_baselines', SCRIPT)
gen = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gen)

#: A baseline with a hand-written `ManuallySuppressedIssues` section — the
#: shape a maintainer writes when a finding is suppressed on purpose.
HAND_WRITTEN_BASELINE = """<?xml version="1.0" ?>
<SmellBaseline>
  <ManuallySuppressedIssues>
    <!--
      The debug source set was added on 2026-10-05; these two are
      the tool doing its job, and they are written by hand.
    -->
    <ID>MagicNumber:DebugSeedActivity.kt:DebugSeedActivity$seed</ID>
  </ManuallySuppressedIssues>
  <CurrentIssues>
    <ID>UseOrEmpty:B.kt:B$fn</ID>
  </CurrentIssues>
</SmellBaseline>
"""


class GenDetektTypedBaselinesTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = pathlib.Path(self._tmp.name)
        self._original_root = gen.ROOT
        self._original_config = gen.CONFIG_DIR
        gen.ROOT = self.root
        gen.CONFIG_DIR = self.root / 'config' / 'detekt'
        self.addCleanup(self._restore)

    def _restore(self):
        gen.ROOT = self._original_root
        gen.CONFIG_DIR = self._original_config

    def _write(self, module, task, ids):
        directory = self.root / module / 'build' / 'detekt-baselines' / module / 'typed'
        directory.mkdir(parents=True, exist_ok=True)
        body = '\n'.join(f'    <ID>{entry}</ID>' for entry in ids)
        (directory / f'{task}.xml').write_text(
            '<?xml version="1.0" ?>\n<SmellBaseline>\n  <ManuallySuppressedIssues/>\n'
            '  <CurrentIssues>\n' + body + '\n  </CurrentIssues>\n</SmellBaseline>\n',
            encoding='utf-8',
        )
        return directory

    def test_union_merges_the_compilations_of_a_module(self):
        self._write('shared', 'detektBaselineMainJvm', ['UnusedPrivateFunction:A.kt:A$fn'])
        self._write(
            'shared',
            'detektBaselineTestJvm',
            ['UnusedPrivateFunction:A.kt:A$fn', 'UseOrEmpty:B.kt:B$fn'],
        )
        self.assertEqual(
            [
                'UnusedPrivateFunction:A.kt:A$fn',
                'UseOrEmpty:B.kt:B$fn',
            ],
            gen.union_of(
                'shared', ('detektBaselineMainJvm', 'detektBaselineTestJvm')
            ),
        )

    def test_a_task_that_found_nothing_contributes_nothing(self):
        # detekt writes no baseline file for a run without findings, so the
        # file of that task is simply not there. The other tasks still count.
        self._write('shared', 'detektBaselineMainJvm', ['UseOrEmpty:B.kt:B$fn'])
        self.assertEqual(
            ['UseOrEmpty:B.kt:B$fn'],
            gen.union_of(
                'shared', ('detektBaselineMainJvm', 'detektBaselineTestJvm')
            ),
        )

    def test_a_file_the_build_did_not_name_is_not_read(self):
        # A leftover of an earlier build is not evidence about this one: only
        # the tasks the build names are read.
        self._write('shared', 'detektBaselineMainJvm', ['UseOrEmpty:B.kt:B$fn'])
        self._write('shared', 'detektBaselineOfAnOlderBuild', ['LongMethod:C.kt:C$fn'])
        self.assertEqual(
            ['UseOrEmpty:B.kt:B$fn'],
            gen.union_of('shared', ('detektBaselineMainJvm',)),
        )

    def test_render_is_a_detekt_baseline(self):
        rendered = gen.render(['RuleName:File.kt:Fqcn$fn'])
        self.assertIn('<ID>RuleName:File.kt:Fqcn$fn</ID>', rendered)
        self.assertTrue(rendered.startswith('<?xml version="1.0" ?>'))
        self.assertTrue(rendered.endswith('</SmellBaseline>\n'))

    def test_a_module_without_findings_gets_an_empty_baseline(self):
        # A module whose compilations are clean has no baseline file to read,
        # and its baseline says so — an empty file, not a missing one.
        (self.root / 'shared').mkdir(parents=True)
        result = CliRunner().invoke(
            gen.cli,
            ['--module', 'shared', '--task', 'detektBaselineMainJvm'],
        )
        self.assertEqual(0, result.exit_code, result.output)
        baseline = self.root / 'config' / 'detekt' / 'baseline-shared-typed.xml'
        self.assertTrue(baseline.is_file())
        self.assertIn('<CurrentIssues>', baseline.read_text(encoding='utf-8'))

    def test_an_entry_with_markup_is_read_as_the_text_it_stands_for(self):
        # A finding's signature holds a `&` and a `<`, and the baseline file
        # holds them escaped. Read with a parser, the entry is the text; read
        # as text, it would be the markup, and the finding would come back as
        # a new one.
        self._write(
            'shared',
            'detektBaselineMainJvm',
            ['ComplexCondition:QueryTokenizer.kt:pos &lt; input.length &amp;&amp; x'],
        )
        self.assertEqual(
            ['ComplexCondition:QueryTokenizer.kt:pos < input.length && x'],
            gen.union_of('shared', ('detektBaselineMainJvm',)),
        )

    def test_every_module_the_build_names_gets_a_baseline(self):
        # The list of modules comes from the build, so a module that joins the
        # build joins the baseline pipeline with it — and nothing here has to
        # be updated when it does.
        modules = ('shared', 'desktopApp', 'newly-added-module')
        for module in modules:
            self._write(module, f'detektBaseline{module}', [f'Rule:{module}.kt:Fqcn$fn'])

        for module in modules:
            result = CliRunner().invoke(
                gen.cli,
                [
                    '--module',
                    module,
                    '--task',
                    f'detektBaseline{module}',
                ],
            )
            self.assertEqual(0, result.exit_code, result.output)

        for module in modules:
            baseline = self.root / 'config' / 'detekt' / f'baseline-{module}-typed.xml'
            self.assertTrue(baseline.is_file(), f'{module} has no typed baseline')
            self.assertIn(f'Rule:{module}.kt:Fqcn$fn', baseline.read_text(encoding='utf-8'))

    def test_the_generator_does_not_guess_the_modules(self):
        # The list of modules is the build's answer. A generator that guessed
        # it would write a baseline for a module that has no detekt task, and
        # skip a module that has one.
        result = CliRunner().invoke(gen.cli, ['--task', 'detektBaselineMainJvm'])
        self.assertNotEqual(0, result.exit_code)

    def test_a_module_the_build_does_not_declare_is_an_error(self):
        # The build names the module, so a module that is not in the tree is a
        # mistake in the build, and the script says so instead of writing a
        # baseline into a directory of a module that does not exist.
        result = CliRunner().invoke(
            gen.cli,
            ['--module', 'no-such-module', '--task', 'detektBaselineMainJvm'],
        )
        self.assertNotEqual(0, result.exit_code)
        self.assertIn('unknown module', result.output)

    def test_a_hand_written_suppression_survives_the_regeneration(self):
        # The `ManuallySuppressedIssues` section is written BY HAND: it carries
        # the comment that says why the entry is there. The generator owns the
        # findings and NOT the suppressions, so a regeneration keeps the
        # section as it is - a generator that replaces it would silently drop
        # a suppression, and a dropped suppression is a finding that comes
        # back with no explanation.
        self._write('shared', 'detektBaselineMainJvm', ['UseOrEmpty:B.kt:B$fn'])
        baseline = self.root / 'config' / 'detekt' / 'baseline-shared-typed.xml'
        baseline.parent.mkdir(parents=True, exist_ok=True)
        baseline.write_text(HAND_WRITTEN_BASELINE, encoding='utf-8')

        result = CliRunner().invoke(
            gen.cli,
            ['--module', 'shared', '--task', 'detektBaselineMainJvm'],
        )
        self.assertEqual(0, result.exit_code, result.output)

        written = baseline.read_text(encoding='utf-8')
        self.assertIn('MagicNumber:DebugSeedActivity.kt', written)
        self.assertIn('written by hand', written)
        self.assertIn('UseOrEmpty:B.kt:B$fn', written)

    def test_a_hand_written_suppression_does_not_make_the_check_fail(self):
        # The check compares FINDINGS with findings: a hand-written
        # suppression is not a finding of a run, and a file that counts it as
        # one reports a drift that is not there.
        self._write('shared', 'detektBaselineMainJvm', ['UseOrEmpty:B.kt:B$fn'])
        baseline = self.root / 'config' / 'detekt' / 'baseline-shared-typed.xml'
        baseline.parent.mkdir(parents=True, exist_ok=True)
        baseline.write_text(HAND_WRITTEN_BASELINE, encoding='utf-8')

        result = CliRunner().invoke(
            gen.cli,
            ['--module', 'shared', '--task', 'detektBaselineMainJvm', '--check'],
        )
        self.assertEqual(0, result.exit_code, result.output)

    def test_a_finding_the_committed_baseline_does_not_cover_is_an_error(self):
        # The committed file does not name a finding of the fresh run: the
        # analysis reports that finding and the build fails on it, and the
        # check says which finding it is.
        self._write('shared', 'detektBaselineMainJvm', ['UseOrEmpty:B.kt:B$fn'])
        baseline = self.root / 'config' / 'detekt' / 'baseline-shared-typed.xml'
        baseline.parent.mkdir(parents=True, exist_ok=True)
        baseline.write_text(gen.render(['LongMethod:C.kt:C$fn']), encoding='utf-8')

        result = CliRunner().invoke(
            gen.cli,
            ['--module', 'shared', '--task', 'detektBaselineMainJvm', '--check'],
        )
        self.assertNotEqual(0, result.exit_code)
        self.assertIn('not in', result.output)
        self.assertIn('UseOrEmpty:B.kt:B$fn', result.output)

    def test_an_entry_the_run_does_not_report_is_reported_and_is_not_an_error(self):
        # The committed file holds a finding of ANOTHER tree — CI checks out
        # the MERGE RESULT of a pull request, and the file describes the
        # branch it was written on. Such an entry hides nothing: the finding
        # it was written for does not exist, and a finding that does exist is
        # either covered by the file or reported by the analysis. It is
        # REPORTED here, so the debt stays visible — and the ratchet is what
        # governs the size of the file.
        self._write('shared', 'detektBaselineMainJvm', ['UseOrEmpty:B.kt:B$fn'])
        baseline = self.root / 'config' / 'detekt' / 'baseline-shared-typed.xml'
        baseline.parent.mkdir(parents=True, exist_ok=True)
        baseline.write_text(
            gen.render(['UseOrEmpty:B.kt:B$fn', 'LongMethod:C.kt:C$fn']),
            encoding='utf-8',
        )

        result = CliRunner().invoke(
            gen.cli,
            ['--module', 'shared', '--task', 'detektBaselineMainJvm', '--check'],
        )
        self.assertEqual(0, result.exit_code, result.output)
        self.assertIn('all covered', result.output)
        self.assertIn('LongMethod:C.kt:C$fn', result.output)

    def test_a_missing_committed_baseline_is_an_error(self):
        # A module with a detekt task has a typed baseline, and the file says
        # so even when the findings are none: a file that is not there is a
        # gate that reads nothing.
        self._write('shared', 'detektBaselineMainJvm', ['UseOrEmpty:B.kt:B$fn'])

        result = CliRunner().invoke(
            gen.cli,
            ['--module', 'shared', '--task', 'detektBaselineMainJvm', '--check'],
        )
        self.assertNotEqual(0, result.exit_code)
        self.assertIn('does not exist', result.output)

    def test_a_fresh_run_that_found_nothing_is_reported_and_is_not_an_error(self):
        # A tree with no findings of the typed rules is a legitimate state —
        # the base branch fixed them — and the committed file is then out of
        # date, not a gate that measured nothing. The check says so, and the
        # ratchet is what shrinks the file. The ANALYSIS is what fails on a
        # finding the baseline does not cover, over the same sources in the
        # same job — so nothing hides behind this case.
        (self.root / 'shared').mkdir(parents=True)
        baseline = self.root / 'config' / 'detekt' / 'baseline-shared-typed.xml'
        baseline.parent.mkdir(parents=True, exist_ok=True)
        baseline.write_text(gen.render(['UseOrEmpty:B.kt:B$fn']), encoding='utf-8')

        result = CliRunner().invoke(
            gen.cli,
            ['--module', 'shared', '--task', 'detektBaselineMainJvm', '--check'],
        )
        self.assertEqual(0, result.exit_code, result.output)
        self.assertIn('found nothing', result.output)

    def test_the_paths_the_build_names_are_the_paths_that_are_used(self):
        # The build knows where the create-baseline tasks wrote and where the
        # baseline goes. The generator does not derive the paths from the
        # module's name: a module that is not named after its directory would
        # be read from a directory that does not exist, and the findings of
        # the run would be lost.
        directory = self.root / 'somewhere' / 'typed'
        directory.mkdir(parents=True)
        (directory / 'detektBaselineMainJvm.xml').write_text(
            '<?xml version="1.0" ?>\n<SmellBaseline>\n  <ManuallySuppressedIssues/>\n'
            '  <CurrentIssues>\n    <ID>UseOrEmpty:B.kt:B$fn</ID>\n  </CurrentIssues>\n'
            '</SmellBaseline>\n',
            encoding='utf-8',
        )
        target = self.root / 'elsewhere' / 'baseline.xml'

        result = CliRunner().invoke(
            gen.cli,
            [
                '--module',
                'a-module-that-is-not-a-directory',
                '--task',
                'detektBaselineMainJvm',
                '--source-dir',
                str(directory),
                '--target',
                str(target),
            ],
        )

        self.assertEqual(0, result.exit_code, result.output)
        self.assertTrue(target.is_file())
        self.assertIn('UseOrEmpty:B.kt:B$fn', target.read_text(encoding='utf-8'))


if __name__ == '__main__':
    unittest.main()
