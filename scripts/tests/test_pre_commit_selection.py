"""The pre-commit steps lint the INDEX, and nothing else.

The declaration in `hk.pkl` says the Kotlin step takes the staged `*.kt` and
`*.kts` files. A declaration is a promise; this file is the proof that the
real `hk` keeps it.

The promise has three parts that a reader of the configuration alone cannot
check:

  - a file that is only UNSTAGED is not linted, and neither is an UNTRACKED
    one: a commit judges the index, and a dirty worktree is not the index;
  - a path with a SPACE or a non-ASCII character in it reaches the linter as
    ONE argument — a path that arrives in two pieces is a path that is not
    found, and a lint that silently checks nothing is not a lint;
  - the markdown step sees the staged Markdown and nothing else.

The real `hk` runs here, because the selection is hk's: `{{files}}` is what
hk resolves, and a test that reimplemented it would prove the test. The
linters themselves are stand-ins that write down what they were handed,
because what is under test is WHICH files they were handed.

`hk` reads its configuration through `pkl`, which resolves the pinned
configuration package over the network the first time. A machine without the
pinned toolchain has no way to run this test, so it skips and says so — a
skip is never reported as a pass.

The fixture is a WHOLE checkout, not just a directory with `hk.pkl` in it:
the root `mise.toml` travels with it. In CI `hk` is reached through the mise
SHIM, and the shim resolves the version of `hk` (and of the `pkl` that reads
`hk.pkl`) from the configuration of the directory it is called in. A fixture
without `mise.toml` has no version to resolve, and the shim answers
`mise ERROR No version is set for shim: hk` — the tests would then pass
without ever handing a file to a linter. The copied file keeps the REAL pins,
so the fixture runs the same `hk` and the same `pkl` as the repository does.

The fixture lives in a temporary directory, and mise refuses to read a
configuration it does not trust; `MISE_TRUSTED_CONFIG_PATHS` trusts the
fixture for the run of the test, without touching the trust store of the
machine.
"""

from __future__ import annotations

import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
HK_PKL = REPO_ROOT / 'hk.pkl'
#: The toolchain file of the repository. The fixture copies it, so that the mise
#: shim resolves the same `hk` and `pkl` versions inside the fixture.
MISE_TOML = REPO_ROOT / 'mise.toml'

#: The stand-in for `heavy`: the queue in front of the linter. It forwards the
#: command it is given, so the test sees what the linter would have seen.
FAKE_HEAVY = """#!/usr/bin/env bash
while [ "$1" = "--timeout" ] || [ "$1" = "--on-timeout" ]; do shift 2; done
if [ "$1" = "run" ]; then shift; fi
if [ "$1" = "--" ]; then shift; fi
exec "$@"
"""

#: The stand-in for the Kotlin lint: it writes down the arguments it was given.
FAKE_KTLINT = """#!/usr/bin/env python3
import pathlib
import sys

pathlib.Path('ktlint-args.txt').write_text('\\n'.join(sys.argv[1:]), encoding='utf-8')
pathlib.Path('ktlint-contents.txt').write_text(
    ''.join(pathlib.Path(path).read_text(encoding='utf-8') for path in sys.argv[2:]), encoding='utf-8',
)
"""

#: The stand-in for the Markdown lint: the same, for the Markdown step.
FAKE_RUMDL = """#!/usr/bin/env bash
printf '%s\\n' "$@" > "$RUMDL_ARGS"
exit 0
"""

#: A staged Kotlin file whose path carries a space and a non-ASCII character.
ODD_PATH = 'shared/src/main/kotlin/dir with space/Ünïcode Name.kt'


def _hk_available() -> bool:
    """The pinned `hk` and `pkl` are on this machine, and they START.

    A mise SHIM on the PATH is not a toolchain: without a configuration that
    pins the tool, the shim answers `mise ERROR No version is set for shim:
    hk` and exits non-zero. Such a machine cannot run the test, so it skips
    and says so — a skip is never reported as a pass.
    """
    if shutil.which('hk') is None or shutil.which('pkl') is None:
        return False
    for tool in ('hk', 'pkl'):
        try:
            result = subprocess.run(
                [tool, '--version'], capture_output=True, text=True, timeout=120,
            )
        except (OSError, subprocess.SubprocessError):
            return False
        if result.returncode != 0:
            return False
    return True


@unittest.skipUnless(_hk_available(), 'the pinned hk and pkl do not run here')
class PreCommitSelectionTest(unittest.TestCase):
    """What the linters are handed, when the real hk resolves the files."""

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='pre-commit-selection-'))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.repo = self.tmp / 'repo'
        self.repo.mkdir()
        self._git('init', '-q', '-b', 'main')
        self._git('config', 'user.email', 'selection@example.com')
        self._git('config', 'user.name', 'Selection Test')
        self._git('config', 'commit.gpgsign', 'false')
        # The real declaration, in the real place: hk reads ./hk.pkl.
        (self.repo / 'hk.pkl').write_text(HK_PKL.read_text(encoding='utf-8'), encoding='utf-8')
        # The real toolchain file, in the real place: the mise shim resolves
        # `hk` and `pkl` from the configuration of the directory it runs in.
        (self.repo / 'mise.toml').write_text(MISE_TOML.read_text(encoding='utf-8'), encoding='utf-8')
        self._write('scripts/ktlint-files.py', FAKE_KTLINT, executable=True)
        self._write('README.md', 'seed\n')
        self._git('add', '-A')
        self._git('commit', '-q', '-m', 'seed')

        self.bin = self.tmp / 'bin'
        self.bin.mkdir()
        self._write_bin('heavy', FAKE_HEAVY)
        self._write_bin('rumdl', FAKE_RUMDL)

    def _git(self, *args: str) -> subprocess.CompletedProcess[str]:
        return subprocess.run(
            ['git', *args], cwd=self.repo, capture_output=True, text=True, check=True,
        )

    def _write(self, relative: str, content: str, *, executable: bool = False) -> pathlib.Path:
        path = self.repo / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding='utf-8')
        if executable:
            path.chmod(0o755)
        return path

    def _write_bin(self, name: str, content: str) -> None:
        path = self.bin / name
        path.write_text(content, encoding='utf-8')
        path.chmod(0o755)

    def _run_hk(self) -> subprocess.CompletedProcess[str]:
        env = dict(os.environ)
        env['PATH'] = f'{self.bin}{os.pathsep}{env["PATH"]}'
        env['RUMDL_ARGS'] = str(self.tmp / 'rumdl-args.txt')
        # The fixture is a temporary directory, so mise does not trust its
        # configuration by default; trusting it for this run keeps the real
        # `hk` running instead of failing on the trust check.
        trusted = [path for path in (env.get('MISE_TRUSTED_CONFIG_PATHS'), str(self.repo)) if path]
        env['MISE_TRUSTED_CONFIG_PATHS'] = os.pathsep.join(trusted)
        return subprocess.run(
            ['hk', 'run', 'pre-commit'],
            cwd=self.repo,
            capture_output=True,
            text=True,
            env=env,
        )

    def _ktlint_args(self) -> list[str]:
        marker = self.repo / 'ktlint-args.txt'
        if not marker.is_file():
            return []
        return [line for line in marker.read_text(encoding='utf-8').split('\n') if line]

    def _rumdl_args(self) -> list[str]:
        marker = self.tmp / 'rumdl-args.txt'
        if not marker.is_file():
            return []
        return [line for line in marker.read_text(encoding='utf-8').split('\n') if line]

    def _stage_the_change(self) -> None:
        """Staged Kotlin, Kotlin script, Markdown and Python files."""
        staged = self._write(ODD_PATH, 'package example\n\nclass Example\n')
        plain = self._write('shared/src/main/kotlin/Plain.kt', 'package example\n\nclass Plain\n')
        script = self._write('scripts/probe.gradle.kts', 'val probe = 1\n')
        note = self._write('docs/architecture/Note.md', '# Note\n')
        helper = self._write('scripts/helper.py', 'VALUE = 1\n')
        self._git('add', '--', str(staged.relative_to(self.repo)), str(plain.relative_to(self.repo)),
                  str(script.relative_to(self.repo)), str(note.relative_to(self.repo)),
                  str(helper.relative_to(self.repo)))

    def test_only_the_staged_kotlin_files_reach_the_linter(self):
        self._stage_the_change()

        result = self._run_hk()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(
            sorted([
                '--',
                ODD_PATH,
                'shared/src/main/kotlin/Plain.kt',
                'scripts/probe.gradle.kts',
            ]),
            sorted(self._ktlint_args()),
            'the Kotlin step linted something other than the staged Kotlin files',
        )

    def test_a_path_with_a_space_and_a_non_ascii_character_arrives_as_one_argument(self):
        self._stage_the_change()

        result = self._run_hk()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        args = self._ktlint_args()
        self.assertIn(ODD_PATH, args, 'the odd path was dropped or arrived in pieces')
        # The halves of the path, each on its own: a path that arrives in two
        # pieces is a path that names nothing, and a lint over nothing is not a
        # lint.
        self.assertNotIn('shared/src/main/kotlin/dir with space', args, 'the odd path was split')
        self.assertNotIn('Ünïcode Name.kt', args, 'the odd path was split')


    def test_an_unstaged_and_an_untracked_kotlin_file_are_not_linted(self):
        # A tracked file with an unstaged change: the commit does not carry it.
        self._write('shared/src/main/kotlin/Tracked.kt', 'package example\n\nclass Tracked\n')
        self._git('add', '-A')
        self._git('commit', '-q', '-m', 'tracked')
        self._write('shared/src/main/kotlin/Tracked.kt', 'package example\n\nclass TrackedAgain\n')
        self._stage_the_change()
        # A file nobody staged at all, written after the staging.
        self._write('shared/src/main/kotlin/Untracked.kt', 'package example\n\nclass Untracked\n')

        result = self._run_hk()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertNotIn('shared/src/main/kotlin/Tracked.kt', self._ktlint_args())
        self.assertNotIn('shared/src/main/kotlin/Untracked.kt', self._ktlint_args())

    def test_the_same_file_is_read_from_the_index(self):
        self._stage_the_change()
        self._write(ODD_PATH, 'package example\n\nclass UnstagedVersion\n')
        result = self._run_hk()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        contents = (self.repo / 'ktlint-contents.txt').read_text(encoding='utf-8')
        self.assertIn('class Example', contents)
        self.assertNotIn('class UnstagedVersion', contents)
        self.assertIn('class UnstagedVersion', (self.repo / ODD_PATH).read_text(encoding='utf-8'))

    def test_only_the_staged_markdown_reaches_the_markdown_step(self):
        self._stage_the_change()
        self._write('docs/architecture/Unstaged.md', '# Unstaged\n')
        self._write('docs/architecture/Untracked.md', '# Untracked\n')

        result = self._run_hk()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertEqual(['check', 'docs/architecture/Note.md'], self._rumdl_args())

    def test_the_markdown_step_does_not_block_the_commit(self):
        self._stage_the_change()
        # The stand-in reports findings and still fails, the way rumdl does.
        self._write_bin('rumdl', '#!/usr/bin/env bash\nprintf \'%s\\n\' "$@" > "$RUMDL_ARGS"\nexit 1\n')

        result = self._run_hk()

        self.assertEqual(0, result.returncode, result.stdout + result.stderr)


if __name__ == '__main__':
    unittest.main()
