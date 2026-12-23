"""The one answer to "which Git variables must a command not inherit".

`sgate.gatekit.gitenv` owns that answer, and every hook, gate and fixture
that needs it takes it from there. The tests below hold the two halves of
the contract apart, because they answer different questions:

  * the variables that name *the repository* — the git directory, the work
    tree, the common directory, the index — must never reach a child git
    command, or the command answers about somebody else's checkout;
  * the variables that name *where the objects are* belong to the caller
    that set them, and the hook that judges the tree being pushed has to see
    them.

The variables that are the *person's* — the identity, the editor, the pager,
the exec path — are none of the repository's business, and removing them
would change how ordinary git behaves outside a hook.
"""

from __future__ import annotations

import os
import pathlib
import sys
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / 'src'))

from sgate.gatekit import gitenv  # noqa: E402

#: The variables that say which repository a command reads.
REPOSITORY_NAMES = ('GIT_DIR', 'GIT_WORK_TREE', 'GIT_INDEX_FILE', 'GIT_COMMON_DIR')

#: The variables that say where the objects of that repository live.
OBJECT_STORE_NAMES = (
    'GIT_OBJECT_DIRECTORY',
    'GIT_ALTERNATE_OBJECT_DIRECTORIES',
    'GIT_QUARANTINE_PATH',
)

#: The variables that belong to the person, not to the repository.
PERSON_NAMES = (
    'GIT_AUTHOR_NAME',
    'GIT_AUTHOR_EMAIL',
    'GIT_COMMITTER_NAME',
    'GIT_COMMITTER_EMAIL',
    'GIT_EDITOR',
    'GIT_PAGER',
    'GIT_EXEC_PATH',
    'GIT_PREFIX',
)


class TheAnswerTest(unittest.TestCase):
    """What the owner says the names are."""

    def test_every_repository_name_is_in_the_answer(self) -> None:
        for name in REPOSITORY_NAMES:
            self.assertIn(name, gitenv.INHERITED_FROM_HOOK)

    def test_every_object_store_name_is_in_the_answer(self) -> None:
        for name in OBJECT_STORE_NAMES:
            self.assertIn(name, gitenv.INHERITED_OBJECT_STORE)

    def test_the_two_answers_do_not_overlap(self) -> None:
        for name in OBJECT_STORE_NAMES:
            self.assertNotIn(name, gitenv.INHERITED_FROM_HOOK)

    def test_the_person_names_are_in_neither_answer(self) -> None:
        for name in PERSON_NAMES:
            self.assertNotIn(name, gitenv.INHERITED_FROM_HOOK)
            self.assertNotIn(name, gitenv.INHERITED_OBJECT_STORE)


class TreeEnvTest(unittest.TestCase):
    """The environment a command of this repository runs in."""

    def setUp(self) -> None:
        self.saved = dict(os.environ)
        for name in REPOSITORY_NAMES + OBJECT_STORE_NAMES + PERSON_NAMES:
            os.environ[name] = f'/somewhere/{name}'
        self.addCleanup(self._restore)

    def _restore(self) -> None:
        os.environ.clear()
        os.environ.update(self.saved)

    def test_the_repository_names_are_removed(self) -> None:
        env = gitenv.tree_env()
        for name in REPOSITORY_NAMES:
            self.assertNotIn(name, env)

    def test_the_object_store_of_the_caller_survives(self) -> None:
        env = gitenv.tree_env()
        for name in OBJECT_STORE_NAMES:
            self.assertEqual(f'/somewhere/{name}', env.get(name))

    def test_a_caller_that_owns_its_objects_asks_for_them_to_go(self) -> None:
        env = gitenv.tree_env(keep=())
        for name in OBJECT_STORE_NAMES:
            self.assertNotIn(name, env)

    def test_the_person_names_survive(self) -> None:
        env = gitenv.tree_env()
        for name in PERSON_NAMES:
            self.assertEqual(f'/somewhere/{name}', env.get(name))


class ScrubTest(unittest.TestCase):
    """The cleanup a hook does before its first child git call."""

    def setUp(self) -> None:
        self.saved = dict(os.environ)
        for name in REPOSITORY_NAMES + OBJECT_STORE_NAMES + PERSON_NAMES:
            os.environ[name] = f'/somewhere/{name}'
        self.addCleanup(self._restore)

    def _restore(self) -> None:
        os.environ.clear()
        os.environ.update(self.saved)

    def test_every_inherited_name_is_removed(self) -> None:
        gitenv.scrub_environment()
        for name in REPOSITORY_NAMES + OBJECT_STORE_NAMES:
            self.assertNotIn(name, os.environ)

    def test_the_person_names_are_left_alone(self) -> None:
        gitenv.scrub_environment()
        for name in PERSON_NAMES:
            self.assertEqual(f'/somewhere/{name}', os.environ.get(name))

    def test_the_hook_that_judges_the_pushed_tree_keeps_the_objects(self) -> None:
        gitenv.scrub_environment(keep=gitenv.INHERITED_OBJECT_STORE)
        for name in REPOSITORY_NAMES:
            self.assertNotIn(name, os.environ)
        for name in OBJECT_STORE_NAMES:
            self.assertEqual(f'/somewhere/{name}', os.environ.get(name))


class SandboxTest(unittest.TestCase):
    """The environment a fixture that builds a repository of its own runs in."""

    def setUp(self) -> None:
        self.saved = dict(os.environ)
        for name in REPOSITORY_NAMES + OBJECT_STORE_NAMES:
            os.environ[name] = f'/somewhere/{name}'
        self.addCleanup(self._restore)

    def _restore(self) -> None:
        os.environ.clear()
        os.environ.update(self.saved)

    def test_the_fixture_owns_its_objects(self) -> None:
        env = gitenv.sandbox_env(pathlib.Path('/tmp'))
        for name in REPOSITORY_NAMES + OBJECT_STORE_NAMES:
            self.assertNotIn(name, env)


if __name__ == '__main__':
    unittest.main()
