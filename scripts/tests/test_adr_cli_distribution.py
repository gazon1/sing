"""Tests for the ADR CLI distribution path (#3646).

The wrapper is gone. What is left is a distribution Gradle builds and one way to
reach it: a developer's `just adr`. CI does not install the distribution
as a corpus gate. These contracts cover the build, invocation and corpus
reading behavior:

  * no launcher remains that judges the binary's freshness with mtimes or a diff;
  * the developer's recipe builds with Gradle and then runs the built binary, so a
    clean checkout with no distribution yet is an ordinary case, not a special one;
  * CI does not install the distribution or run the removed corpus gates;
  * a freshly installed binary can read the checkout's corpus.
"""

import json
import os
import pathlib
import shutil
import subprocess
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
JUSTFILE = ROOT / 'justfile'
CI_WORKFLOW = ROOT / '.github' / 'workflows' / 'ci.yml'
ADR_CLI = ROOT / 'adr-cli' / 'src' / 'main' / 'kotlin' / 'com' / 'singularity' / 'todo' / 'adr' / 'cli'
DISTRIBUTION = 'adr-cli/build/install/singularity-adr/bin/singularity-adr'

#: The behavioral control is skipped unless this is set to `1` — the same
#: trade-off the gate suite documents for its Gradle-backed checks.
GRADLE_ENV = 'ADR_CLI_DISTRIBUTION_GRADLE'


def _just_recipe(name: str) -> str:
    """The body of one `just` recipe.

    @param name the recipe name.
    @return the recipe's lines, or an empty string when it is absent.
    """
    lines = JUSTFILE.read_text(encoding='utf-8').splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith(f'{name} ')), None)
    if start is None:
        return ''
    body: list[str] = []
    for line in lines[start + 1:]:
        if line and not line.startswith((' ', '\t', '#')):
            break
        body.append(line)
    return '\n'.join(body)


class NoLauncherTest(unittest.TestCase):
    """Nothing decides freshness without Gradle."""

    def test_the_wrapper_launcher_is_gone(self):
        self.assertFalse((ROOT / '.githooks' / 'singularity-adr').exists())

    def test_no_staleness_judgement_survives(self):
        """The wrapper's own freshness rule must not live on under another name."""
        for path in list((ROOT / 'scripts').rglob('*.py')) + list((ROOT / '.githooks').glob('*')):
            if not path.is_file() or path == pathlib.Path(__file__):
                continue
            text = path.read_text(encoding='utf-8', errors='replace')
            self.assertNotIn('def decide_staleness', text, f'{path} still judges staleness')
            self.assertNotIn('needs_build', text, f'{path} still judges staleness')

    def test_the_cli_has_no_upgrade_command(self):
        """`upgrade` rebuilt the binary it ran from; Gradle owns that job."""
        surface = (ADR_CLI / 'AdrSurface.kt').read_text(encoding='utf-8')
        self.assertNotIn('"upgrade"', surface)
        self.assertFalse((ADR_CLI / 'AdrUpgrade.kt').exists())


class DeveloperInvocationTest(unittest.TestCase):
    """`just adr` builds with Gradle and runs the distribution."""

    def test_the_recipe_builds_the_distribution_with_gradle(self):
        recipe = _just_recipe('adr')
        self.assertIn(':adr-cli:installDist', recipe)
        self.assertIn(DISTRIBUTION, recipe)

    def test_the_recipe_builds_before_it_runs(self):
        """A clean checkout has no binary to run, so the build comes first."""
        recipe = _just_recipe('adr')
        self.assertLess(recipe.index(':adr-cli:installDist'), recipe.index(DISTRIBUTION))

    def test_the_recipe_does_not_judge_staleness_itself(self):
        recipe = _just_recipe('adr')
        for marker in ('mtime', 'git diff', 'st_mtime', 'stat -c'):
            self.assertNotIn(marker, recipe, f'the recipe judges freshness by {marker}')

    def test_the_recipe_forwards_the_arguments_whole(self):
        """An argument with a space is one argument: a title, not two words."""
        recipe = _just_recipe('adr')
        self.assertIn('"$@"', recipe)

    def test_just_passes_arguments_as_positional_parameters(self):
        """Without this, `just` drops the recipe's arguments on the floor."""
        self.assertIn('set positional-arguments := true', JUSTFILE.read_text(encoding='utf-8'))

    def test_the_cli_recipe_is_not_a_second_build_system(self):
        """The recipe runs Gradle; it does not shell out to a freshness helper."""
        recipe = _just_recipe('adr')
        self.assertIn('./gw', recipe)
        self.assertNotRegex(recipe, r'compile-changed')


class CiDistributionTest(unittest.TestCase):
    """CI does not depend on the local ADR distribution.

    The `adr-gate` job installed the Kotlin distribution to run
    `singularity-adr validate`, and that install was the step that failed. The
    corpus gates that lived in `scripts/` are gone, so CI has no ADR-corpus step
    left: the distribution stays a developer's tool.
    """

    def test_ci_runs_no_deleted_corpus_script(self):
        workflow = CI_WORKFLOW.read_text(encoding='utf-8')
        for script in (
            'check_adr_status.py',
            'check-adr-references.py',
            'check-doc-dead-refs.py',
        ):
            with self.subTest(script=script):
                self.assertNotIn(script, workflow)

    def test_ci_does_not_install_the_distribution(self):
        """The distribution is a developer's tool; CI does not build it."""
        workflow = CI_WORKFLOW.read_text(encoding='utf-8')
        self.assertNotIn(':adr-cli:installDist', workflow)
        self.assertNotIn(DISTRIBUTION, workflow)

    def test_ci_does_not_run_the_installed_binary(self):
        workflow = CI_WORKFLOW.read_text(encoding='utf-8')
        self.assertNotRegex(workflow, r'(?m)^\s*run: singularity-adr validate\s*$')

    def test_ci_does_not_use_a_wrapper(self):
        workflow = CI_WORKFLOW.read_text(encoding='utf-8')
        self.assertNotIn('.githooks/singularity-adr', workflow)


class CleanCheckoutDistributionTest(unittest.TestCase):
    """The distribution works when the checkout has never built one.

    Everything above reads text. The claim that matters is a behaviour: a
    checkout with no distribution in it builds one with Gradle and the binary
    that comes out lists the real corpus in its documented JSON format. That is
    what `just adr list --json` does for a developer.

    Skipped unless ``ADR_CLI_DISTRIBUTION_GRADLE=1``; see the module
    docstring of `scripts/tests/test_inspector_release_boundary.py` for why,
    and `hk.pkl` for where it is set.
    """

    @unittest.skipUnless(
        os.environ.get(GRADLE_ENV) == '1',
        f'set {GRADLE_ENV}=1 to run the Gradle-backed distribution control',
    )
    def test_gradle_builds_the_distribution_and_it_lists_the_corpus(self):
        installed = ROOT / 'adr-cli' / 'build' / 'install'
        shutil.rmtree(installed, ignore_errors=True)
        self.assertFalse(
            (ROOT / DISTRIBUTION).exists(),
            'the distribution was not removed — this control would prove nothing',
        )

        build = subprocess.run(
            ['./gw', '-q', ':adr-cli:installDist'],
            cwd=ROOT,
            capture_output=True,
            text=True,
            timeout=1800,
            check=False,
        )
        self.assertEqual(
            0,
            build.returncode,
            f':adr-cli:installDist failed. Output:\n{(build.stdout + build.stderr)[-4000:]}',
        )

        binary = ROOT / DISTRIBUTION
        self.assertTrue(binary.is_file(), 'Gradle did not install the distribution')

        listed = subprocess.run(
            [str(binary), 'list', '--json'],
            cwd=ROOT,
            capture_output=True,
            text=True,
            timeout=600,
            check=False,
        )
        self.assertEqual(
            0,
            listed.returncode,
            'the distribution built from a clean checkout cannot list the corpus. '
            f'Output:\n{(listed.stdout + listed.stderr)[-4000:]}',
        )

        rows = json.loads(listed.stdout)['adrs']
        slug = '2026-12-15-the-adr-cli-is-built-by-gradle-and-run-by-just'
        self.assertIn(slug, {row['slug'] for row in rows})
        self.assertTrue(next(row['title'] for row in rows if row['slug'] == slug))


if __name__ == '__main__':
    unittest.main()
