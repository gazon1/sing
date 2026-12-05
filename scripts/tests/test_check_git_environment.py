"""Tests for check-git-environment.py — a git command that reads a tree must not inherit
GIT_DIR, and a git config write must land in a file of its own choosing.

Git exports `GIT_DIR` (and `GIT_WORK_TREE`, `GIT_INDEX_FILE`,
`GIT_COMMON_DIR`) to every hook it runs, and those variables override the
directory a git command was pointed at. A digest computed that way is a
digest of a tree nobody asked for, and the gate that reports it is green
about the wrong tree.

Measured on 2026-10-23, and it was not a theoretical damage: one run of the
test suite, with `GIT_DIR` exported, wrote four values into the shared
repository config — the SSH command, the hooks path, the user identity and
the remote URL.

The second rule is the same damage seen from the other side: a plain
`git config <key> <value>` always lands in the SHARED config — the common
directory's `config` — whichever worktree ran it. This repository is one
clone with ~20 worktrees, so one such write changes all of them.

These tests hold the gate to its own claims:

  - a script that reads another tree and does not neutralise the variables
    is a violation;
  - a script that neutralises them is not — and so is a script that calls the
    shared helper, which is where the answer now lives;
  - a script that reads its OWN checkout's root is not a violation — the
    variables name that tree too;
  - a rule that finds nothing proves nothing, so the gate fails when it does;
  - a script that writes a git config value with `--file` or `--worktree` is
    not a violation, and one that writes it plainly is — naming the script,
    the line and the key;
  - a script that only READS a git config (`--get`) is not a violation, and
    that is the case that must not regress;
  - the real repository passes.
"""

import importlib.util
import pathlib
import tempfile
import textwrap
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
MODULE_PATH = ROOT / 'scripts' / 'check-git-environment.py'
HELPER_FILE = (ROOT / 'scripts' / 'git-env.sh').read_text(encoding='utf-8')
spec = importlib.util.spec_from_file_location('check_git_environment', MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)


VIOLATING = """\
#!/usr/bin/env python3
import subprocess

def digest(repo):
    return subprocess.run(
        ["git", "ls-files"], cwd=repo, capture_output=True, text=True, check=False,
    )
"""

COMPLIANT = """\
#!/usr/bin/env python3
import subprocess

from sgate.gatekit.gitenv import tree_env

def digest(repo):
    return subprocess.run(
        ["git", "ls-files"], cwd=repo, capture_output=True, text=True, check=False,
        env=tree_env(),
    )
"""

OWN_TREE = """\
#!/usr/bin/env python3
import subprocess

ROOT = pathlib.Path(__file__).resolve().parent.parent

def listing():
    return subprocess.run(
        ["git", "ls-files"], cwd=ROOT, capture_output=True, text=True, check=False,
    )
"""

CONFIG_WITH_FILE = """\
#!/usr/bin/env python3
import subprocess

def set_value(path, key, value):
    return subprocess.run(
        ["git", "config", "--file", path, key, value], check=False,
    )
"""

CONFIG_WITH_WORKTREE = """\
#!/usr/bin/env python3
import subprocess

def set_value(key, value):
    return subprocess.run(
        ["git", "config", "--worktree", key, value], check=False,
    )
"""

CONFIG_PLAIN = """\
#!/usr/bin/env python3
import subprocess

def set_value(key, value):
    return subprocess.run(
        ["git", "config", key, value], check=False,
    )
"""

CONFIG_READ = """\
#!/usr/bin/env python3
import subprocess

def read_value(key):
    return subprocess.run(
        ["git", "config", "--get", key], check=False,
    )
"""

CONFIG_MARKED = """\
#!/usr/bin/env python3
import subprocess

def set_value(key, value):
    # git-config-shared: the throwaway clone has no worktree to damage
    return subprocess.run(
        ["git", "config", key, value], check=False,
    )
"""

SHELL_WITH_FILE = """\
#!/usr/bin/env bash
git config --file "$1" "$2" "$3"
"""

SHELL_WITH_WORKTREE = """\
#!/usr/bin/env bash
git config --worktree "$1" "$2"
"""

SHELL_PLAIN = """\
#!/usr/bin/env bash
git config "$1" "$2"
"""

SHELL_READ = """\
#!/usr/bin/env bash
git config --get "$1"
"""

SHELL_MARKED = """\
#!/usr/bin/env bash
# git-config-shared: the CI clone has no worktree to damage
git config user.email "bot@example.com"
"""

SHELL_CONTINUED = """\
#!/usr/bin/env bash
git config \\
  core.bare false
"""

SHELL_SUBSTITUTION = """\
#!/usr/bin/env bash
value="$(git config core.bare false)"
"""

SHELL_GLOBAL = """\
#!/usr/bin/env bash
git config --global user.name "someone"
"""

# A config write behind a runner seam: the script spells the command out and
# hands it to a runner of its own. The seam hides the CALL, not the command.
CONFIG_BEHIND_A_SEAM = """\
#!/usr/bin/env python3
import subprocess

def run(args, cwd=None):
    return subprocess.run(list(args), cwd=cwd, capture_output=True, text=True, check=False)

def set_value(key, value, cwd):
    run(['git', 'config', key, value], cwd=cwd)
"""

# The same write, declared.
CONFIG_BEHIND_A_SEAM_MARKED = """\
#!/usr/bin/env python3
import subprocess

def run(args, cwd=None):
    return subprocess.run(list(args), cwd=cwd, capture_output=True, text=True, check=False)

def set_value(key, value, cwd):
    # git-config-shared: the CI clone has one checkout and no worktree to damage
    run(['git', 'config', key, value], cwd=cwd)
"""

# The same command, spelled out in a tuple rather than a list. The shape is
# not the point: the command is what the rule reads.
CONFIG_AS_A_TUPLE = """\
#!/usr/bin/env python3
def run(args):
    return args

def set_value(key, value):
    run(('git', 'config', key, value))
"""

# The same command, spelled out inside a call that is itself inside a call.
CONFIG_IN_A_NESTED_CALL = """\
#!/usr/bin/env python3
def run(args, cwd=None):
    return args

def set_value(key, value):
    return run(run(['git', 'config', key, value]))
"""

# A command assembled at run time: the tool name is in a variable, so the
# source does not say what the command is.
CONFIG_ASSEMBLED_AT_RUN_TIME = """\
#!/usr/bin/env python3
import subprocess

def set_value(tool, key, value):
    command = [tool, 'config', key, value]
    return subprocess.run(command, check=False)
"""

# Lists that are not git commands at all.
ORDINARY_LISTS = """\
#!/usr/bin/env python3
import subprocess

def list_files(directory):
    return subprocess.run(['ls', '-la', directory], check=False)

TOOLS = ['actionlint', 'shellcheck', 'yamllint']
"""

# A shell script that drops the environment through the sanctioned helper. The
# helper is in scripts/git-env.sh, and the script sources it.
SHELL_VIA_HELPER = """\
#!/usr/bin/env bash
. "$(dirname "$0")/git-env.sh"
cd "$1"
without_hook_git_env git ls-files
"""

# The same script without the helper being available to it: the call is there,
# and nothing answers it.
SHELL_CALLS_A_MISSING_HELPER = """\
#!/usr/bin/env bash
cd "$1"
without_hook_git_env git ls-files
"""

# The helper, defined in the script itself.
SHELL_WITH_ITS_OWN_HELPER = """\
#!/usr/bin/env bash
without_hook_git_env() {
    env -u GIT_DIR -u GIT_WORK_TREE -u GIT_INDEX_FILE -u GIT_COMMON_DIR "$@"
}
cd "$1"
without_hook_git_env git ls-files
"""

# A script that drops one of the four names.
SHELL_DROPS_ONE_NAME = """\
#!/usr/bin/env bash
cd "$1"
env -u GIT_DIR git ls-files
"""

# A script that defines a helper which removes nothing at all.
SHELL_WITH_AN_EMPTY_HELPER = """\
#!/usr/bin/env bash
without_hook_git_env() {
    env "$@"
}
cd "$1"
without_hook_git_env git ls-files
"""

# A script that defines a helper which removes one of the four names.
SHELL_WITH_A_PARTIAL_HELPER = """\
#!/usr/bin/env bash
without_hook_git_env() {
    env -u GIT_DIR "$@"
}
cd "$1"
without_hook_git_env git ls-files
"""


class GitEnvironmentRuleTest(unittest.TestCase):
    """The rule, on trees built for it."""

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='check-git-environment-'))
        self.addCleanup(self._remove)
        (self.tmp / 'scripts').mkdir()

    def _remove(self) -> None:
        import shutil
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _write(self, name: str, source: str) -> pathlib.Path:
        path = self.tmp / 'scripts' / name
        path.write_text(textwrap.dedent(source), encoding='utf-8')
        return path

    def test_a_script_that_reads_another_tree_without_neutralising_is_a_violation(self):
        self._write('reads.py', VIOLATING)
        violations, sensitive = mod.scan(self.tmp)
        self.assertEqual(1, len(violations), violations)
        self.assertIn('reads.py', violations[0])
        self.assertTrue(sensitive)

    def test_a_script_that_neutralises_the_variables_is_not_a_violation(self):
        self._write('reads.py', COMPLIANT)
        violations, sensitive = mod.scan(self.tmp)
        self.assertEqual([], violations)
        self.assertTrue(sensitive, 'the site is still a site — it just controls its environment')

    def test_a_script_that_calls_the_shared_helper_is_not_a_violation(self):
        """The helper is the one place the answer is written down."""
        self._write('reads.py', COMPLIANT)
        violations, _sensitive = mod.scan(self.tmp)
        self.assertEqual([], violations)

    def test_a_shell_script_that_uses_the_sanctioned_helper_is_not_a_violation(self):
        """The helper is where the answer lives, and it carries no copy of it.

        The helper reads the names from the canon at run time, so the script
        that calls it writes nothing down — and the old form, which recognised
        the names spelled out, does not match it.
        """
        self._write('reads.sh', SHELL_VIA_HELPER)
        self._write('git-env.sh', HELPER_FILE)
        violations, sensitive = mod.scan(self.tmp)
        self.assertEqual([], violations)
        self.assertTrue(sensitive, 'the site is still a site — it just controls its environment')

    def test_a_shell_script_that_defines_the_helper_itself_is_not_a_violation(self):
        self._write('reads.sh', SHELL_WITH_ITS_OWN_HELPER)
        violations, _sensitive = mod.scan(self.tmp)
        self.assertEqual([], violations)

    def test_a_shell_script_that_calls_a_helper_nobody_defined_is_a_violation(self):
        """A call of a helper that is not there controls nothing.

        The gate that believes it does is worse than a gate that says nothing:
        the script reads the wrong tree and the gate says the tree is fine.
        """
        self._write('reads.sh', SHELL_CALLS_A_MISSING_HELPER)
        violations, _sensitive = mod.scan(self.tmp)
        self.assertEqual(1, len(violations), violations)
        self.assertIn('reads.sh', violations[0])

    def test_a_helper_that_removes_nothing_is_a_violation(self):
        """A helper that removes nothing controls nothing.

        The gate believes that a call of the sanctioned helper drops the four
        names. A helper whose body does not drop them is a name and nothing
        more, and the script reads the tree the hook inherited.
        """
        self._write('reads.sh', SHELL_WITH_AN_EMPTY_HELPER)
        violations, _sensitive = mod.scan(self.tmp)
        self.assertEqual(1, len(violations), violations)
        self.assertIn('reads.sh', violations[0])

    def test_a_helper_that_removes_one_name_is_a_violation(self):
        """Three of the four names are not the four names."""
        self._write('reads.sh', SHELL_WITH_A_PARTIAL_HELPER)
        violations, _sensitive = mod.scan(self.tmp)
        self.assertEqual(1, len(violations), violations)
        self.assertIn('reads.sh', violations[0])

    def test_a_shell_script_that_drops_one_of_the_names_is_a_violation(self):
        """Three of the four names are not the four names.

        The tree is read through the index that was left behind, and the
        command reports about a tree nobody pushed.
        """
        self._write('reads.sh', SHELL_DROPS_ONE_NAME)
        violations, _sensitive = mod.scan(self.tmp)
        self.assertEqual(1, len(violations), violations)
        self.assertIn('reads.sh', violations[0])

    def test_a_script_that_reads_its_own_checkout_is_not_a_violation(self):
        self._write('own.py', OWN_TREE)
        violations, _sensitive = mod.scan(self.tmp)
        self.assertEqual([], violations)

    def test_a_tree_with_nothing_to_read_is_reported_as_proving_nothing(self):
        """The gate fails when the rule finds nothing — a rule that finds nothing proves nothing."""
        self._write('quiet.py', "print('nothing to read')\n")
        violations, sensitive = mod.scan(self.tmp)
        self.assertEqual([], violations)
        self.assertLess(len(sensitive), mod.MIN_SITES)


class SharedConfigWriteRuleTest(unittest.TestCase):
    """The second rule: a config write must land in a file of its own choosing.

    Every fixture is a throwaway file in a temporary directory. Nothing here
    runs git, and nothing here writes into any real git config.
    """

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='check-git-config-'))
        self.addCleanup(self._remove)
        (self.tmp / 'scripts').mkdir()

    def _remove(self) -> None:
        import shutil
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _write(self, name: str, source: str) -> pathlib.Path:
        path = self.tmp / 'scripts' / name
        path.write_text(textwrap.dedent(source), encoding='utf-8')
        return path

    def _violations(self) -> list[str]:
        violations, _sites = mod.scan_config_writes(self.tmp)
        return violations

    def test_a_write_with_file_names_its_destination(self):
        """`--file <path>` writes exactly that file — the shared config is unreachable."""
        self._write('writes.py', CONFIG_WITH_FILE)
        self.assertEqual([], self._violations())

    def test_a_write_with_worktree_names_its_destination(self):
        """`--worktree` writes this worktree's own config."""
        self._write('writes.py', CONFIG_WITH_WORKTREE)
        self.assertEqual([], self._violations())

    def test_a_plain_write_is_a_violation_and_names_the_script_the_line_and_the_key(self):
        self._write('writes.py', CONFIG_PLAIN)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        message = violations[0]
        self.assertIn('scripts/writes.py', message)
        self.assertIn(':5:', message)  # the line the call sits on
        self.assertIn('key', message)
        self.assertIn('SHARED', message)

    def test_a_read_is_not_a_violation(self):
        """`git config --get key` reads. It must stay exactly as it was."""
        self._write('reads.py', CONFIG_READ)
        self.assertEqual([], self._violations())

    def test_a_write_behind_a_runner_seam_is_a_write(self):
        """A seam hides the CALL, not the command.

        A script that hands its command to a runner of its own still says
        what that command is, and a write the gate cannot read is a write the
        gate cannot keep out of the shared config.
        """
        self._write('writes.py', CONFIG_BEHIND_A_SEAM)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        self.assertIn('scripts/writes.py', violations[0])

    def test_a_marked_write_behind_a_runner_seam_is_declared(self):
        """The marker is the declaration, wherever the command is run."""
        self._write('writes.py', CONFIG_BEHIND_A_SEAM_MARKED)
        self.assertEqual([], self._violations())

    def test_a_shell_write_with_file_names_its_destination(self):
        self._write('writes.sh', SHELL_WITH_FILE)
        self.assertEqual([], self._violations())

    def test_a_shell_write_with_worktree_names_its_destination(self):
        self._write('writes.sh', SHELL_WITH_WORKTREE)
        self.assertEqual([], self._violations())

    def test_a_plain_shell_write_is_a_violation(self):
        self._write('writes.sh', SHELL_PLAIN)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        self.assertIn('scripts/writes.sh', violations[0])
        self.assertIn(':2:', violations[0])

    def test_a_shell_read_is_not_a_violation(self):
        self._write('reads.sh', SHELL_READ)
        self.assertEqual([], self._violations())

    def test_a_marker_comment_declares_a_shared_write_on_purpose(self):
        """The marker is the declaration, in the script that does the write."""
        self._write('writes.sh', SHELL_MARKED)
        self.assertEqual([], self._violations())

    def test_a_marker_comment_above_a_python_call_declares_it_too(self):
        self._write('writes.py', CONFIG_MARKED)
        self.assertEqual([], self._violations())

    def test_the_only_escape_is_the_marker_next_to_the_write(self):
        """A shared write with no marker is reported, whatever else says so.

        The rule used to have a second escape — a registry of "scripts that
        write the shared config on purpose" inside the gate file. That list is
        somebody else's writes kept in a file those writers do not touch, so it
        drifts from the scripts it describes; the marker lives next to the
        write and cannot.
        """
        self.assertFalse(hasattr(mod, 'SHARED_CONFIG_WRITES'),
                         'the registry escape is gone: one escape, one place')
        self._write('writes.sh', SHELL_PLAIN)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)

    def test_a_write_split_across_two_lines_is_a_write(self):
        """A command continued with a backslash is ONE command.

        The reader that split the text first saw `git config \\` — a command
        with no key and no value — and the key on the next line, which names
        nothing. The write was real, and the rule missed it.
        """
        self._write('writes.sh', SHELL_CONTINUED)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        self.assertIn('core.bare', violations[0])

    def test_a_write_inside_a_command_substitution_is_a_write(self):
        """`$(git config key value)` writes as much as `git config key value`."""
        self._write('writes.sh', SHELL_SUBSTITUTION)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        self.assertIn('core.bare', violations[0])

    def test_a_write_to_the_users_own_config_is_not_a_shared_write(self):
        """`--global` writes `~/.gitconfig` and `--system` the system's.

        Neither is the shared config of this clone, so neither is what this
        rule is about — and reporting them with the explanation "every
        worktree of this repository reads it" would be reporting the wrong
        file with the wrong reason.
        """
        self._write('writes.sh', SHELL_GLOBAL)
        self.assertEqual([], self._violations())

    def test_the_gate_fails_on_a_shared_config_write(self):
        """The violation reaches the gate's own report, not only the scanner."""
        self._write('writes.py', CONFIG_PLAIN)
        violations, _sensitive = mod.scan(self.tmp)
        self.assertTrue(any('SHARED' in violation for violation in violations), violations)

    def test_a_config_read_is_not_a_tree_read_violation_either(self):
        """The first rule must not start reporting `git config --get`."""
        self._write('reads.py', CONFIG_READ)
        violations, _sensitive = mod.scan_tree_reads(self.tmp)
        self.assertEqual([], violations)


class SpelledCommandRuleTest(unittest.TestCase):
    """The command a script spells out is read, whatever runs it.

    A runner seam hides the CALL, not the command. The rule reads the command
    a file writes down — a literal list or tuple whose first element is
    `git` — so a write the gate cannot read is not a write the gate can keep
    out of the shared config.

    And the limit stays where it is: a command assembled at run time is not
    read. The source does not say what the command is, and the rule does not
    pretend to see it.
    """

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix='check-git-spelled-'))
        self.addCleanup(self._remove)
        (self.tmp / 'scripts').mkdir()

    def _remove(self) -> None:
        import shutil
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _write(self, name: str, source: str) -> pathlib.Path:
        path = self.tmp / 'scripts' / name
        path.write_text(textwrap.dedent(source), encoding='utf-8')
        return path

    def _violations(self) -> list[str]:
        violations, _sites = mod.scan_config_writes(self.tmp)
        return violations

    def test_a_subprocess_call_that_spells_the_command_is_read(self):
        """`subprocess.run(["git", ...])` — the shape the shell rule had."""
        self._write('writes.py', CONFIG_PLAIN)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        self.assertIn('scripts/writes.py', violations[0])

    def test_a_command_handed_to_a_runner_of_its_own_is_read(self):
        """The seam hides the call, not the command."""
        self._write('writes.py', CONFIG_BEHIND_A_SEAM)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        self.assertIn('scripts/writes.py', violations[0])

    def test_a_command_spelled_as_a_tuple_is_read(self):
        """A tuple says the same thing as a list."""
        self._write('writes.py', CONFIG_AS_A_TUPLE)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        self.assertIn('scripts/writes.py', violations[0])

    def test_a_command_spelled_in_a_nested_call_is_read(self):
        """The command is written down, however deeply it sits."""
        self._write('writes.py', CONFIG_IN_A_NESTED_CALL)
        violations = self._violations()
        self.assertEqual(1, len(violations), violations)
        self.assertIn('scripts/writes.py', violations[0])

    def test_a_command_assembled_at_run_time_is_not_read(self):
        """The limit stays where it is: the source does not say what it is.

        The tool name is in a variable, so the command is not written down —
        and a rule that guessed "git" about it would cry wolf on the first
        command that turned out to be something else.
        """
        self._write('writes.py', CONFIG_ASSEMBLED_AT_RUN_TIME)
        self.assertEqual([], self._violations())

    def test_an_ordinary_list_is_not_a_git_command(self):
        """Lists that are not git commands must not be reported as git ones."""
        self._write('lists.py', ORDINARY_LISTS)
        self.assertEqual([], self._violations())

    def test_the_limit_is_still_written_down(self):
        """What the rule cannot see is said out loud, in the rule itself."""
        self.assertIn('ASSEMBLED AT RUN TIME', mod.__doc__)


class RealRepositoryTest(unittest.TestCase):
    """The real repository passes the rules it declares."""

    def test_the_real_repository_passes(self):
        violations, sensitive = mod.scan(ROOT)
        self.assertEqual([], violations)
        self.assertGreaterEqual(len(sensitive), mod.MIN_SITES)

    def test_the_real_repository_writes_no_shared_config_by_accident(self):
        """Every shared-config write in this repository is declared."""
        violations, sites = mod.scan_config_writes(ROOT)
        self.assertEqual([], violations)
        self.assertTrue(sites, 'the rule finds the writes, and each one names its destination')


if __name__ == '__main__':
    unittest.main()
