"""Tests for scripts/git_layout.py — the layout of the checkout the caller stands in.

The layout is the fact two shell scripts both need and neither may re-derive:
scripts/doctor.py judges a checkout and scripts/setup-worktree.py repairs one,
and they read the same answer from this module. The properties pinned here are
the ones a rewrite would break first:

  - the three layouts git can be in — an ordinary checkout whose .git is a
    directory, a linked worktree whose .git is a FILE that names its git dir,
    and the bare repository's own main entry, whose directory IS the git dir —
    each resolve to the facts they should;
  - the answer does not depend on where the caller stands: the same checkout
    resolves the same way from its root and from a subdirectory;
  - git's own ceiling (GIT_CEILING_DIRECTORIES) stops the upward walk, so the
    resolution stops where git's would;
  - a layout the module does not understand is REFUSED — a message and a
    non-zero exit — and never guessed, because a silent wrong answer is worse
    than no answer: the wrong answer gets acted upon.

The fixtures are plain directories: the resolution reads files, not git, so no
repository is created and no git command is run.
"""

from __future__ import annotations

import importlib.util
import os
import pathlib
import shlex
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
MODULE = REPO_ROOT / 'scripts' / 'git_layout.py'

_spec = importlib.util.spec_from_file_location('git_layout', MODULE)
assert _spec is not None and _spec.loader is not None
git_layout = importlib.util.module_from_spec(_spec)
# The module is registered before it runs: a dataclass looks its own
# module up in sys.modules while it is being created.
sys.modules['git_layout'] = git_layout
_spec.loader.exec_module(git_layout)


def make_git_dir(path: pathlib.Path) -> pathlib.Path:
    """Make a directory that IS a git dir: HEAD, objects/ and refs/.

    @param path: the directory to fill.
    @return: the directory.
    """
    path.mkdir(parents=True, exist_ok=True)
    (path / 'HEAD').write_text('ref: refs/heads/main\n', encoding='utf-8')
    (path / 'objects').mkdir(exist_ok=True)
    (path / 'refs').mkdir(exist_ok=True)
    return path


def make_checkout(root: pathlib.Path) -> pathlib.Path:
    """Make an ordinary checkout: its .git IS the git dir.

    @param root: the checkout root to create.
    @return: the checkout root.
    """
    root.mkdir(parents=True, exist_ok=True)
    make_git_dir(root / '.git')
    return root


def make_linked_worktree(
    worktree: pathlib.Path,
    git_dir: pathlib.Path,
    common_dir: pathlib.Path,
) -> pathlib.Path:
    """Make a linked worktree: its .git is a FILE that names its git dir.

    @param worktree: the worktree root to create.
    @param git_dir: the worktree's own git dir.
    @param common_dir: the common dir the git dir names in its commondir file.
    @return: the worktree root.
    """
    worktree.mkdir(parents=True, exist_ok=True)
    (worktree / '.git').write_text(f'gitdir: {git_dir}\n', encoding='utf-8')
    git_dir.mkdir(parents=True, exist_ok=True)
    (git_dir / 'commondir').write_text(f'{common_dir}\n', encoding='utf-8')
    return worktree


class LayoutFixture(unittest.TestCase):
    """A throwaway tree to resolve layouts in."""

    def setUp(self) -> None:
        """Make the throwaway tree the tests resolve in."""
        self._temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self._temporary.cleanup)
        self.tmp = pathlib.Path(self._temporary.name)


class OrdinaryCheckoutTest(LayoutFixture):
    """A checkout whose .git is a directory: the git dir and the common dir."""

    def setUp(self) -> None:
        """Make the checkout and resolve it."""
        super().setUp()
        self.checkout = make_checkout(self.tmp / 'checkout')
        self.layout = git_layout.resolve_layout(self.checkout)

    def test_the_root_is_the_checkout(self) -> None:
        """The checkout root is the work tree root."""
        self.assertEqual(self.checkout, self.layout.root)

    def test_the_git_dir_is_the_dot_git_directory(self) -> None:
        """The git dir is the directory the .git entry names."""
        self.assertEqual(self.checkout / '.git', self.layout.git_dir)

    def test_the_common_dir_is_the_git_dir(self) -> None:
        """Without a commondir file, the common dir IS the git dir."""
        self.assertEqual(self.layout.git_dir, self.layout.common_dir)

    def test_the_configs_are_named_after_their_directories(self) -> None:
        """The shared config sits in the common dir, the worktree one in the git dir."""
        self.assertEqual(self.layout.common_dir / 'config', self.layout.shared_config)
        self.assertEqual(self.layout.git_dir / 'config.worktree', self.layout.worktree_config)

    def test_the_main_root_is_the_checkout_itself(self) -> None:
        """The main root is the PARENT of the common dir."""
        self.assertEqual(self.checkout, self.layout.main_root)

    def test_the_canonical_roots_name_the_checkout(self) -> None:
        """The shell version listed the checkout twice here, and so does this."""
        self.assertEqual((self.checkout, self.checkout), self.layout.canonical_roots)

    def test_the_root_is_not_the_git_dir(self) -> None:
        """An ordinary checkout's root is NOT its git dir: it has a work tree."""
        self.assertFalse(self.layout.root_is_git_dir)

    def test_a_subdirectory_resolves_to_the_same_checkout(self) -> None:
        """The answer does not depend on where the caller stands."""
        nested = self.checkout / 'a' / 'b'
        nested.mkdir(parents=True)
        self.assertEqual(self.layout, git_layout.resolve_layout(nested))

    def test_a_dot_git_symlink_that_points_at_a_git_dir_is_resolved(self) -> None:
        """A link that points somewhere real is a layout, not a damage."""
        holder = self.tmp / 'holder'
        holder.mkdir()
        (holder / '.git').symlink_to(self.checkout / '.git')
        layout = git_layout.resolve_layout(holder)
        self.assertEqual(holder, layout.root)


class LinkedWorktreeTest(LayoutFixture):
    """A linked worktree: its .git is a FILE that names its git dir."""

    def setUp(self) -> None:
        """Make the canonical checkout and the worktree linked to it."""
        super().setUp()
        self.canonical = make_checkout(self.tmp / 'canonical')
        self.git_dir = self.canonical / '.git' / 'worktrees' / 'feature'
        self.worktree = make_linked_worktree(
            self.tmp / 'worktree', self.git_dir, self.canonical / '.git'
        )
        self.layout = git_layout.resolve_layout(self.worktree)

    def test_the_root_is_the_worktree(self) -> None:
        """The checkout root is the work tree root."""
        self.assertEqual(self.worktree, self.layout.root)

    def test_the_git_dir_is_the_one_the_git_file_names(self) -> None:
        """The .git FILE names the worktree's own git dir."""
        self.assertEqual(self.git_dir, self.layout.git_dir)

    def test_the_common_dir_is_named_by_the_commondir_file(self) -> None:
        """The commondir file names the dir every worktree shares."""
        self.assertEqual(self.canonical / '.git', self.layout.common_dir)

    def test_the_main_root_is_the_directory_that_holds_the_common_dir(self) -> None:
        """The main root is the PARENT of the common dir."""
        self.assertEqual(self.canonical, self.layout.main_root)

    def test_the_canonical_root_is_the_main_root(self) -> None:
        """The canonical checkout is the one that holds the shared .git."""
        self.assertEqual((self.canonical,), self.layout.canonical_roots)

    def test_the_worktree_config_belongs_to_the_worktree(self) -> None:
        """The per-worktree config sits in the worktree's own git dir."""
        self.assertEqual(self.git_dir / 'config.worktree', self.layout.worktree_config)

    def test_the_root_is_not_the_git_dir(self) -> None:
        """A linked worktree has a work tree, so its root is not the git dir."""
        self.assertFalse(self.layout.root_is_git_dir)

    def test_a_relative_gitdir_line_is_read_against_the_checkout_root(self) -> None:
        """A relative path in the .git file is relative to the worktree root."""
        worktree = self.tmp / 'relative'
        worktree.mkdir()
        (worktree / '.git').write_text(
            'gitdir: ../canonical/.git/worktrees/feature\n', encoding='utf-8'
        )
        layout = git_layout.resolve_layout(worktree)
        self.assertEqual(self.git_dir, layout.git_dir)

    def test_a_relative_commondir_is_read_against_the_git_dir(self) -> None:
        """A relative path in the commondir file is relative to the git dir."""
        worktree = self.tmp / 'relative-common'
        git_dir = self.canonical / '.git' / 'worktrees' / 'other'
        git_dir.mkdir(parents=True)
        (git_dir / 'commondir').write_text('../..\n', encoding='utf-8')
        worktree.mkdir()
        (worktree / '.git').write_text(f'gitdir: {git_dir}\n', encoding='utf-8')
        layout = git_layout.resolve_layout(worktree)
        self.assertEqual(self.canonical / '.git', layout.common_dir)


class SeparateGitDirTest(LayoutFixture):
    """A separate git dir beside the checkout: …/checkout.git and …/checkout."""

    def setUp(self) -> None:
        """Make the checkout and the git dir that sits beside it."""
        super().setUp()
        self.parent = self.tmp / 'holder'
        self.parent.mkdir()
        self.checkout = make_checkout(self.parent / 'checkout')
        self.git_dir = make_git_dir(self.parent / 'checkout.git')
        self.worktree = make_linked_worktree(
            self.parent / 'linked', self.git_dir, self.git_dir
        )
        self.layout = git_layout.resolve_layout(self.worktree)

    def test_the_common_dir_is_the_separate_git_dir(self) -> None:
        """The common dir is the git dir the checkout's own does not hold."""
        self.assertEqual(self.git_dir, self.layout.common_dir)

    def test_the_main_root_holds_both(self) -> None:
        """The main root is the directory that holds the common dir."""
        self.assertEqual(self.parent, self.layout.main_root)

    def test_the_checkout_beside_the_git_dir_is_offered(self) -> None:
        """The common dir sits BESIDE the checkout: the checkout is a candidate."""
        self.assertEqual(
            (self.parent, self.parent / 'checkout', self.worktree),
            self.layout.canonical_roots,
        )


class BareMainEntryTest(LayoutFixture):
    """The bare repository's own main entry: the directory IS the git dir."""

    def setUp(self) -> None:
        """Make the entry and resolve it."""
        super().setUp()
        self.entry = make_git_dir(self.tmp / 'repository.git')
        self.layout = git_layout.resolve_layout(self.entry)

    def test_the_root_is_the_entry_itself(self) -> None:
        """The entry has no .git of its own, so the entry is the root."""
        self.assertEqual(self.entry, self.layout.root)

    def test_the_root_is_the_git_dir(self) -> None:
        """This is the one layout whose root IS the git dir."""
        self.assertTrue(self.layout.root_is_git_dir)
        self.assertEqual(self.entry, self.layout.git_dir)

    def test_the_common_dir_is_the_git_dir(self) -> None:
        """The entry's own main git dir is the common dir."""
        self.assertEqual(self.entry, self.layout.common_dir)

    def test_the_main_root_is_the_directory_that_holds_the_entry(self) -> None:
        """The main root is the PARENT of the common dir."""
        self.assertEqual(self.tmp, self.layout.main_root)

    def test_the_canonical_roots_offer_the_checkout_beside_the_entry(self) -> None:
        """repository.git sits BESIDE repository/ — the checkout that goes with it."""
        self.assertEqual(
            (self.tmp, self.tmp / 'repository', self.entry),
            self.layout.canonical_roots,
        )

    def test_an_entry_without_the_dot_git_suffix_offers_only_its_directory(self) -> None:
        """Only a .git-suffixed name promises a checkout beside it."""
        entry = make_git_dir(self.tmp / 'plain')
        layout = git_layout.resolve_layout(entry)
        self.assertEqual((self.tmp, entry), layout.canonical_roots)


class CeilingTest(LayoutFixture):
    """Git's own ceiling stops the upward walk, as it stops git's."""

    def setUp(self) -> None:
        """Make a checkout with a directory below it."""
        super().setUp()
        self.checkout = make_checkout(self.tmp / 'checkout')
        self.below = self.checkout / 'below'
        self.below.mkdir()

    def test_the_ceiling_stops_the_walk_before_the_checkout(self) -> None:
        """The repository above the ceiling is another one: it is not the answer."""
        with self.assertRaises(git_layout.LayoutError):
            git_layout.resolve_layout(self.below, ceilings=(str(self.checkout),))

    def test_the_ceiling_list_is_colon_separated(self) -> None:
        """The ceiling is a list, and every entry of it counts."""
        with self.assertRaises(git_layout.LayoutError):
            git_layout.resolve_layout(
                self.below,
                ceilings=(str(self.tmp / 'nowhere'), str(self.checkout)),
            )

    def test_a_checkout_below_the_ceiling_is_still_found(self) -> None:
        """The ceiling stops the walk upwards, not downwards."""
        inner = make_checkout(self.below / 'inner')
        deep = inner / 'deep'
        deep.mkdir()
        layout = git_layout.resolve_layout(deep, ceilings=(str(self.checkout),))
        self.assertEqual(inner, layout.root)

    def test_the_ceiling_comes_from_the_environment(self) -> None:
        """The ceiling is read from GIT_CEILING_DIRECTORIES when none is given."""
        original = os.environ.get('GIT_CEILING_DIRECTORIES')
        os.environ['GIT_CEILING_DIRECTORIES'] = str(self.checkout)
        try:
            with self.assertRaises(git_layout.LayoutError):
                git_layout.resolve_layout(self.below)
        finally:
            if original is None:
                del os.environ['GIT_CEILING_DIRECTORIES']
            else:
                os.environ['GIT_CEILING_DIRECTORIES'] = original

    def test_the_ceiling_list_is_split_on_colons(self) -> None:
        """The list is read as a colon-separated list, and empty entries are dropped."""
        ceilings = git_layout.ceilings_from_env(
            {'GIT_CEILING_DIRECTORIES': 'a::b:'}
        )
        self.assertEqual(('a', 'b'), ceilings)

    def test_no_ceiling_is_no_ceiling(self) -> None:
        """An unset ceiling stops nothing."""
        self.assertEqual((), git_layout.ceilings_from_env({}))


class RefusalTest(LayoutFixture):
    """A layout the module does not understand is refused, never guessed."""

    def test_a_tree_without_a_checkout_above_it_is_refused(self) -> None:
        """No .git here and none above: the answer is a refusal."""
        plain = self.tmp / 'plain'
        plain.mkdir()
        with self.assertRaises(git_layout.LayoutError) as caught:
            git_layout.resolve_layout(plain, ceilings=(str(self.tmp),))
        self.assertIn('no .git here', str(caught.exception))

    def test_a_git_file_without_a_gitdir_line_is_refused(self) -> None:
        """A .git file that names nothing is not a layout."""
        root = self.tmp / 'broken'
        root.mkdir()
        (root / '.git').write_text('nothing to see here\n', encoding='utf-8')
        with self.assertRaises(git_layout.LayoutError) as caught:
            git_layout.resolve_layout(root)
        self.assertIn('does not name a git directory', str(caught.exception))

    def test_a_git_file_that_names_a_missing_git_dir_is_refused(self) -> None:
        """A .git file that names a directory that is not there is not a layout."""
        root = self.tmp / 'missing'
        root.mkdir()
        (root / '.git').write_text(f'gitdir: {self.tmp / "nowhere"}\n', encoding='utf-8')
        with self.assertRaises(git_layout.LayoutError) as caught:
            git_layout.resolve_layout(root)
        self.assertIn('names a git dir that does not exist', str(caught.exception))

    def test_a_commondir_that_names_a_missing_directory_is_refused(self) -> None:
        """A commondir file that names nothing is not a layout."""
        canonical = make_checkout(self.tmp / 'canonical')
        git_dir = canonical / '.git' / 'worktrees' / 'feature'
        git_dir.mkdir(parents=True)
        (git_dir / 'commondir').write_text('/nowhere/at/all\n', encoding='utf-8')
        worktree = self.tmp / 'worktree'
        worktree.mkdir()
        (worktree / '.git').write_text(f'gitdir: {git_dir}\n', encoding='utf-8')
        with self.assertRaises(git_layout.LayoutError) as caught:
            git_layout.resolve_layout(worktree)
        self.assertIn('does not exist', str(caught.exception))

    def test_a_broken_dot_git_symlink_does_not_resolve_to_the_checkout_above(self) -> None:
        """A damaged checkout is refused — it must not become the checkout above.

        `Path.exists()` follows a symlink, so a link that points nowhere reads
        as "there is no .git here" and the walk carries on into the parent
        repository. Every command that follows would then run against a
        repository the caller never asked about.
        """
        parent = make_checkout(self.tmp / 'parent')
        nested = parent / 'nested'
        nested.mkdir()
        (nested / '.git').symlink_to(self.tmp / 'nowhere')
        with self.assertRaises(git_layout.LayoutError) as caught:
            git_layout.resolve_layout(nested)
        self.assertIn('broken symlink', str(caught.exception))

    def test_a_start_that_is_not_a_directory_is_refused(self) -> None:
        """The walk starts in a directory, or it starts nowhere."""
        with self.assertRaises(git_layout.LayoutError) as caught:
            git_layout.resolve_layout(self.tmp / 'nowhere')
        self.assertIn('is not a directory', str(caught.exception))


class ExportsTest(LayoutFixture):
    """The facts as shell assignments — the contract with the shell callers."""

    def test_every_fact_is_exported(self) -> None:
        """The shell callers read these eight names."""
        checkout = make_checkout(self.tmp / 'checkout')
        lines = git_layout.resolve_layout(checkout).exports()
        expected = [
            f'GIT_LAYOUT_ROOT={shlex.quote(str(checkout))}',
            f'GIT_LAYOUT_GIT_DIR={shlex.quote(str(checkout / ".git"))}',
            f'GIT_LAYOUT_COMMON_DIR={shlex.quote(str(checkout / ".git"))}',
            f'GIT_LAYOUT_SHARED_CONFIG={shlex.quote(str(checkout / ".git" / "config"))}',
            f'GIT_LAYOUT_WORKTREE_CONFIG={shlex.quote(str(checkout / ".git" / "config.worktree"))}',
            f'GIT_LAYOUT_MAIN_ROOT={shlex.quote(str(checkout))}',
            'GIT_LAYOUT_CANONICAL_ROOTS=('
            + f'{shlex.quote(str(checkout))} {shlex.quote(str(checkout))}'
            + ')',
            'GIT_LAYOUT_ROOT_IS_GIT_DIR=false',
        ]
        self.assertEqual(expected, lines)

    def test_the_canonical_roots_are_an_array(self) -> None:
        """The shell callers walk them in order, so they are an array."""
        checkout = make_checkout(self.tmp / 'checkout')
        lines = git_layout.resolve_layout(checkout).exports()
        array_line = next(
            line for line in lines if line.startswith('GIT_LAYOUT_CANONICAL_ROOTS=')
        )
        self.assertTrue(array_line.startswith('GIT_LAYOUT_CANONICAL_ROOTS=('))
        self.assertTrue(array_line.endswith(')'))

    def test_the_root_is_git_dir_is_true_for_the_bare_entry(self) -> None:
        """The shell compares it with the string true."""
        entry = make_git_dir(self.tmp / 'repository.git')
        lines = git_layout.resolve_layout(entry).exports()
        self.assertIn('GIT_LAYOUT_ROOT_IS_GIT_DIR=true', lines)


class CommandLineTest(LayoutFixture):
    """The one-shot CLI the shell callers use."""

    def _run(
        self,
        *arguments: str,
        cwd: pathlib.Path | None = None,
        env: dict[str, str] | None = None,
    ) -> subprocess.CompletedProcess[str]:
        """Run the module as a command.

        @param arguments: the command-line arguments.
        @param cwd: the directory to run in.
        @param env: the environment to run with.
        @return: the finished command.
        """
        return subprocess.run(
            [sys.executable, str(MODULE), *arguments],
            capture_output=True,
            text=True,
            cwd=str(cwd) if cwd else None,
            env=env,
            check=False,
        )

    def test_the_command_prints_the_assignments_and_exits_zero(self) -> None:
        """A resolved layout is printed on stdout and exits 0."""
        checkout = make_checkout(self.tmp / 'checkout')
        result = self._run('--exports', '--start', str(checkout), cwd=self.tmp)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(f'GIT_LAYOUT_ROOT={checkout}', result.stdout)
        self.assertIn('GIT_LAYOUT_CANONICAL_ROOTS=(', result.stdout)

    def test_the_command_resolves_from_the_current_directory(self) -> None:
        """Without a start directory, the current one is the checkout to judge."""
        checkout = make_checkout(self.tmp / 'checkout')
        result = self._run('--exports', cwd=checkout)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(f'GIT_LAYOUT_ROOT={checkout}', result.stdout)

    def test_the_command_refuses_and_says_why(self) -> None:
        """A refusal is a message on stderr and a non-zero exit — never a guess."""
        plain = self.tmp / 'plain'
        plain.mkdir()
        env = dict(os.environ)
        env['GIT_CEILING_DIRECTORIES'] = str(self.tmp)
        result = self._run('--exports', '--start', str(plain), cwd=self.tmp, env=env)
        self.assertNotEqual(0, result.returncode)
        self.assertIn('ERROR: no .git here', result.stderr)
        self.assertEqual('', result.stdout)


class ShellContractTest(LayoutFixture):
    """The exports survive eval in a shell — that is the whole contract."""

    READ = (
        'eval "$(python3 "$1" --exports --start "$2")"\n'
        'echo "$GIT_LAYOUT_ROOT"\n'
        'echo "$GIT_LAYOUT_ROOT_IS_GIT_DIR"\n'
        'echo "$GIT_LAYOUT_COMMON_DIR"\n'
        'echo "${GIT_LAYOUT_CANONICAL_ROOTS[0]}"\n'
        'echo "${#GIT_LAYOUT_CANONICAL_ROOTS[@]}"\n'
    )

    def _read_in_shell(self, checkout: pathlib.Path) -> list[str]:
        """Read the facts back in a shell, the way the callers do.

        @param checkout: the checkout to resolve.
        @return: the lines the shell printed.
        """
        result = subprocess.run(
            ['bash', '-c', self.READ, 'bash', str(MODULE), str(checkout)],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.splitlines()

    def test_a_shell_reads_the_facts_back(self) -> None:
        """The assignments survive eval, and the canonical roots are an array."""
        checkout = make_checkout(self.tmp / 'checkout')
        lines = self._read_in_shell(checkout)
        self.assertEqual(str(checkout), lines[0])
        self.assertEqual('false', lines[1])
        self.assertEqual(str(checkout / '.git'), lines[2])
        self.assertEqual(str(checkout), lines[3])
        self.assertEqual('2', lines[4])

    def test_a_path_with_a_space_survives_the_export(self) -> None:
        """Every value is quoted, so a space in the path is not a syntax error."""
        checkout = make_checkout(self.tmp / 'with space')
        lines = self._read_in_shell(checkout)
        self.assertEqual(str(checkout), lines[0])
        self.assertEqual(str(checkout / '.git'), lines[2])
