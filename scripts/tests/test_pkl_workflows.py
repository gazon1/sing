"""The publication of the generated workflows.

`scripts/pkl-workflows.py` writes the committed workflows from the Pkl
sources. The publication is the part that can damage the repository: a
half-written workflow, a leftover temporary file, a handwritten workflow
that a stale declaration removed.

These tests drive the real `publish()` against a temporary directory. The
filesystem is faked at one point only — the move of a file into place — so
that the rollback can be observed. Nothing here touches the committed
workflows of the repository.
"""

from __future__ import annotations

import contextlib
import importlib.util
import io
import os
import pathlib
import sys
import tempfile
import unittest
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
GENERATOR = ROOT / "scripts" / "pkl-workflows.py"

GENERATED_HEADER = "# Generated from Pkl. DO NOT EDIT."


def load_generator():
    """The generator module, imported as a module rather than run."""
    spec = importlib.util.spec_from_file_location("pkl_workflows", GENERATOR)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    sys.modules["pkl_workflows"] = module
    spec.loader.exec_module(module)
    return module


def workflow(name: str) -> str:
    """A workflow that looks like a generated one."""
    return (
        f"{GENERATED_HEADER}\n"
        "name: Test\n"
        "on: push\n"
        "jobs:\n"
        "  build:\n"
        "    runs-on: ubuntu-24.04\n"
        "    steps:\n"
        f"      - name: {name}\n"
        "        run: echo hi\n"
    )


class PublishTest(unittest.TestCase):
    """What a successful publication leaves behind."""

    def setUp(self) -> None:
        self.module = load_generator()
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = pathlib.Path(self.temporary.name)
        self.workflows = self.root / "workflows"
        self.workflows.mkdir()
        self.generated = self.root / "generated"
        self.generated.mkdir()
        self.previous = self.module.WORKFLOWS_DIR
        self.module.WORKFLOWS_DIR = self.workflows
        self.addCleanup(self._restore)

    def _restore(self) -> None:
        self.module.WORKFLOWS_DIR = self.previous

    def write_generated(self, name: str, payload: str) -> None:
        (self.generated / name).write_text(payload, encoding="utf-8")

    def write_committed(self, name: str, payload: str) -> None:
        (self.workflows / name).write_text(payload, encoding="utf-8")

    def test_a_generated_workflow_is_published(self) -> None:
        self.write_generated("ci.yml", workflow("ci"))
        written = self.module.publish(self.generated)
        self.assertEqual(["ci.yml"], written)
        self.assertEqual(workflow("ci"), (self.workflows / "ci.yml").read_text(encoding="utf-8"))

    def test_the_published_workflow_is_readable_by_everybody(self) -> None:
        self.write_generated("ci.yml", workflow("ci"))
        self.module.publish(self.generated)
        self.assertEqual(0o644, (self.workflows / "ci.yml").stat().st_mode & 0o777)

    def test_a_handwritten_workflow_is_kept(self) -> None:
        self.write_generated("ci.yml", workflow("ci"))
        handwritten = "# Written by hand.\nname: Handwritten\n"
        self.write_committed("hand.yml", handwritten)
        self.module.publish(self.generated)
        self.assertEqual(handwritten, (self.workflows / "hand.yml").read_text(encoding="utf-8"))

    def test_a_workflow_that_is_no_longer_declared_is_removed(self) -> None:
        self.write_generated("ci.yml", workflow("ci"))
        self.write_committed("old.yml", workflow("old"))
        written = self.module.publish(self.generated)
        self.assertIn("-old.yml", written)
        self.assertFalse((self.workflows / "old.yml").exists())

    def test_no_temporary_file_survives_a_publication(self) -> None:
        self.write_generated("ci.yml", workflow("ci"))
        self.module.publish(self.generated)
        self.assertEqual([], sorted(self.workflows.glob("*.yml.tmp")))

    def test_publishing_twice_changes_nothing(self) -> None:
        self.write_generated("ci.yml", workflow("ci"))
        self.module.publish(self.generated)
        before = (self.workflows / "ci.yml").read_bytes()
        written = self.module.publish(self.generated)
        self.assertEqual([], written)
        self.assertEqual(before, (self.workflows / "ci.yml").read_bytes())

    def test_a_workflow_that_is_only_unreadable_is_made_readable(self) -> None:
        self.write_generated("ci.yml", workflow("ci"))
        self.write_committed("ci.yml", workflow("ci"))
        (self.workflows / "ci.yml").chmod(0o600)
        written = self.module.publish(self.generated)
        self.assertEqual(["ci.yml"], written)
        self.assertEqual(0o644, (self.workflows / "ci.yml").stat().st_mode & 0o777)


class PublicationFailureTest(unittest.TestCase):
    """What a failed publication leaves behind."""

    def setUp(self) -> None:
        self.module = load_generator()
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = pathlib.Path(self.temporary.name)
        self.workflows = self.root / "workflows"
        self.workflows.mkdir()
        self.generated = self.root / "generated"
        self.generated.mkdir()
        self.previous = self.module.WORKFLOWS_DIR
        self.module.WORKFLOWS_DIR = self.workflows
        self.addCleanup(self._restore)

    def _restore(self) -> None:
        self.module.WORKFLOWS_DIR = self.previous

    def write_generated(self, name: str, payload: str) -> None:
        (self.generated / name).write_text(payload, encoding="utf-8")

    def write_committed(self, name: str, payload: str) -> None:
        (self.workflows / name).write_text(payload, encoding="utf-8")

    def failing_replace(self, fail_after: int):
        """A move that fails after the given number of successful ones.

        Only the moves of the publication itself fail: the moves of the
        rollback put a file back, and a rollback that fails for the same
        reason is a different test.
        """
        real = os.replace
        calls = {"count": 0}

        def replace(source, destination, *args, **kwargs):
            if not str(source).endswith(".yml.tmp"):
                return real(source, destination, *args, **kwargs)
            calls["count"] += 1
            if calls["count"] > fail_after:
                raise OSError(28, "No space left on device")
            return real(source, destination, *args, **kwargs)

        return replace

    def failing_rollback(self, broken: str, fail_after: int = 1):
        """A move that fails while the rollback puts `broken` back."""
        real = os.replace
        calls = {"count": 0}

        def replace(source, destination, *args, **kwargs):
            if str(source).endswith(".yml.tmp"):
                calls["count"] += 1
                if calls["count"] > fail_after:
                    raise OSError(28, "No space left on device")
            if str(source).endswith(".yml.bak") and str(destination).endswith(broken):
                raise OSError(28, "No space left on device")
            return real(source, destination, *args, **kwargs)

        return replace

    def test_a_failed_publication_restores_the_workflows_it_had_moved(self) -> None:
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        old_a = workflow("old-a")
        old_b = workflow("old-b")
        self.write_committed("a.yml", old_a)
        self.write_committed("b.yml", old_b)

        with mock.patch.object(os, "replace", self.failing_replace(1)):
            with self.assertRaises(self.module.GeneratorError):
                self.module.publish(self.generated)

        self.assertEqual(old_a, (self.workflows / "a.yml").read_text(encoding="utf-8"))
        self.assertEqual(old_b, (self.workflows / "b.yml").read_text(encoding="utf-8"))

    def test_a_failed_publication_leaves_no_temporary_file(self) -> None:
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))

        with mock.patch.object(os, "replace", self.failing_replace(1)):
            with self.assertRaises(self.module.GeneratorError):
                self.module.publish(self.generated)

        self.assertEqual([], sorted(self.workflows.glob("*.yml.tmp")))

    def test_a_failed_publication_removes_a_file_it_had_created(self) -> None:
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))

        with mock.patch.object(os, "replace", self.failing_replace(1)):
            with self.assertRaises(self.module.GeneratorError):
                self.module.publish(self.generated)

        self.assertFalse((self.workflows / "a.yml").exists())

    def test_a_failure_while_preparing_touches_nothing(self) -> None:
        """The committed workflows are not touched before every file is ready."""
        self.write_generated("a.yml", workflow("a"))
        committed = workflow("committed")
        self.write_committed("a.yml", committed)
        self.write_committed("b.yml", committed)

        with mock.patch.object(
            self.module.tempfile, "mkstemp", side_effect=OSError(28, "No space")
        ):
            with self.assertRaises(self.module.GeneratorError):
                self.module.publish(self.generated)

        self.assertEqual(committed, (self.workflows / "a.yml").read_text(encoding="utf-8"))
        self.assertEqual(committed, (self.workflows / "b.yml").read_text(encoding="utf-8"))

    def test_the_generator_can_run_again_after_a_failure(self) -> None:
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))

        with mock.patch.object(os, "replace", self.failing_replace(1)):
            with self.assertRaises(self.module.GeneratorError):
                self.module.publish(self.generated)

        written = self.module.publish(self.generated)
        self.assertEqual(["a.yml", "b.yml"], written)
        self.assertEqual(workflow("a"), (self.workflows / "a.yml").read_text(encoding="utf-8"))
        self.assertEqual(workflow("b"), (self.workflows / "b.yml").read_text(encoding="utf-8"))

    def test_an_incomplete_rollback_is_reported(self) -> None:
        """A rollback that cannot restore a file says so."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        old_a = workflow("old-a")
        old_b = workflow("old-b")
        self.write_committed("a.yml", old_a)
        self.write_committed("b.yml", old_b)

        with mock.patch.object(os, "replace", self.failing_rollback("a.yml")):
            with self.assertRaises(self.module.GeneratorError) as caught:
                self.module.publish(self.generated)

        message = str(caught.exception)
        # The failure that brought us here is still in the message.
        self.assertIn("No space left on device", message)
        # And the rollback is not claimed to have worked.
        self.assertIn("could not be restored completely", message)
        self.assertIn("a.yml", message)
        # The file that could not be restored still holds what was published.
        self.assertEqual(workflow("a"), (self.workflows / "a.yml").read_text(encoding="utf-8"))

    def test_an_incomplete_rollback_restores_what_it_can(self) -> None:
        """A rollback that fails on one file still restores the other one."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        old_a = workflow("old-a")
        old_b = workflow("old-b")
        self.write_committed("a.yml", old_a)
        self.write_committed("b.yml", old_b)

        with mock.patch.object(os, "replace", self.failing_rollback("a.yml")):
            with self.assertRaises(self.module.GeneratorError):
                self.module.publish(self.generated)

        self.assertEqual(old_b, (self.workflows / "b.yml").read_text(encoding="utf-8"))

    def test_an_incomplete_rollback_keeps_the_original_content(self) -> None:
        """The content that could not be put back is still on the disk."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        old_a = workflow("old-a")
        self.write_committed("a.yml", old_a)
        self.write_committed("b.yml", workflow("old-b"))

        with mock.patch.object(os, "replace", self.failing_rollback("a.yml")):
            with self.assertRaises(self.module.GeneratorError) as caught:
                self.module.publish(self.generated)

        kept = sorted(self.workflows.glob(".pkl-backup-*/*.yml.bak"))
        self.assertEqual(1, len(kept))
        self.assertEqual(old_a, kept[0].read_text(encoding="utf-8"))
        self.assertIn(str(kept[0]), str(caught.exception))

    def test_a_successful_publication_leaves_no_backup(self) -> None:
        self.write_generated("a.yml", workflow("a"))
        self.write_committed("a.yml", workflow("old-a"))
        self.module.publish(self.generated)
        self.assertEqual([], sorted(self.workflows.glob("*.yml.bak")))
        self.assertEqual([], sorted(self.workflows.glob(".pkl-backup-*")))

    def test_a_failed_publication_leaves_no_backup(self) -> None:
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        self.write_committed("a.yml", workflow("old-a"))
        self.write_committed("b.yml", workflow("old-b"))

        with mock.patch.object(os, "replace", self.failing_replace(1)):
            with self.assertRaises(self.module.GeneratorError):
                self.module.publish(self.generated)

        self.assertEqual([], sorted(self.workflows.glob("*.yml.bak")))
        self.assertEqual([], sorted(self.workflows.glob(".pkl-backup-*")))

    def test_a_publication_does_not_delete_the_temporaries_of_another_run(self) -> None:
        """Only the files of this run are cleaned up."""
        self.write_generated("a.yml", workflow("a"))
        foreign = self.workflows / "other.yml.tmp"
        foreign.write_text("someone else\n", encoding="utf-8")

        self.module.publish(self.generated)

        self.assertTrue(foreign.exists())

    def test_a_removed_workflow_is_put_back_when_the_publication_fails(self) -> None:
        """A workflow that is no longer declared comes back on a failure."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        old = workflow("old")
        self.write_committed("old.yml", old)

        with mock.patch.object(os, "replace", self.failing_replace(1)):
            with self.assertRaises(self.module.GeneratorError):
                self.module.publish(self.generated)

        self.assertEqual(old, (self.workflows / "old.yml").read_text(encoding="utf-8"))

    def test_a_backup_is_a_copy_when_the_filesystem_refuses_links(self) -> None:
        """A filesystem that refuses hard links still gets a backup."""
        self.write_generated("a.yml", workflow("a"))
        old = workflow("old-a")
        self.write_committed("a.yml", old)
        (self.workflows / "a.yml").chmod(0o640)

        with mock.patch.object(os, "link", side_effect=OSError(1, "Operation not permitted")):
            with mock.patch.object(os, "replace", self.failing_rollback("a.yml", fail_after=0)):
                with self.assertRaises(self.module.GeneratorError):
                    self.module.publish(self.generated)

        kept = sorted(self.workflows.glob(".pkl-backup-*/*.yml.bak"))
        self.assertEqual(1, len(kept))
        self.assertEqual(old, kept[0].read_text(encoding="utf-8"))
        self.assertEqual(0o640, kept[0].stat().st_mode & 0o777)

    def test_a_cleanup_failure_does_not_hide_the_publication_failure(self) -> None:
        """The failure that brought us here is the failure that is reported."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))

        real_unlink = os.unlink

        def unlink(path, *args, **kwargs):
            if str(path).endswith(".yml.tmp"):
                raise OSError(28, "No space left on device")
            return real_unlink(path, *args, **kwargs)

        with mock.patch.object(os, "replace", self.failing_replace(1)):
            with mock.patch.object(os, "unlink", unlink):
                with contextlib.redirect_stderr(io.StringIO()):
                    with self.assertRaises(self.module.GeneratorError) as caught:
                        self.module.publish(self.generated)

        self.assertIn("No space left on device", str(caught.exception))

    def test_a_leftover_is_reported(self) -> None:
        """A file this run could not delete is named in the report."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))

        real_unlink = os.unlink

        def unlink(path, *args, **kwargs):
            if str(path).endswith(".yml.tmp"):
                raise OSError(28, "No space left on device")
            return real_unlink(path, *args, **kwargs)

        stderr = io.StringIO()
        with mock.patch.object(os, "replace", self.failing_replace(1)):
            with mock.patch.object(os, "unlink", unlink):
                with contextlib.redirect_stderr(stderr):
                    with self.assertRaises(self.module.GeneratorError):
                        self.module.publish(self.generated)

        self.assertIn("could not be deleted", stderr.getvalue())


class PublicationInterruptionTest(unittest.TestCase):
    """What an interruption of the publication leaves behind.

    An interruption is not a failure of the filesystem: it is the process
    being stopped while it is in the middle of moving the files. It has to
    undo what it did just as a failure does, and it has to raise the
    interruption again afterwards — a publication that was undone did not
    happen, and a caller that is told it did is told a lie.
    """

    def setUp(self) -> None:
        self.module = load_generator()
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = pathlib.Path(self.temporary.name)
        self.workflows = self.root / "workflows"
        self.workflows.mkdir()
        self.generated = self.root / "generated"
        self.generated.mkdir()
        self.previous = self.module.WORKFLOWS_DIR
        self.module.WORKFLOWS_DIR = self.workflows
        self.addCleanup(self._restore)

    def _restore(self) -> None:
        self.module.WORKFLOWS_DIR = self.previous

    def write_generated(self, name: str, payload: str) -> None:
        (self.generated / name).write_text(payload, encoding="utf-8")

    def write_committed(self, name: str, payload: str, mode: int = 0o644) -> None:
        path = self.workflows / name
        path.write_text(payload, encoding="utf-8")
        path.chmod(mode)

    def interrupting_replace(self, interrupt_at: int):
        """A move that stops the process at the given move.

        The move that is interrupted does not happen; the ones before it
        did. The count is over every move of the publication, so the test
        can say "the second file" and mean it.
        """
        real = os.replace
        calls = {"count": 0}

        def replace(source, destination, *args, **kwargs):
            calls["count"] += 1
            if calls["count"] == interrupt_at:
                raise KeyboardInterrupt
            return real(source, destination, *args, **kwargs)

        return replace

    def interrupting_rollback(self, broken: str, interrupt_at: int):
        """A move that interrupts the publication and breaks the rollback."""
        real = os.replace
        calls = {"count": 0}

        def replace(source, destination, *args, **kwargs):
            calls["count"] += 1
            if calls["count"] == interrupt_at:
                raise KeyboardInterrupt
            if str(source).endswith(".yml.bak") and str(destination).endswith(broken):
                raise OSError(28, "No space left on device")
            return real(source, destination, *args, **kwargs)

        return replace

    def test_an_interruption_restores_the_workflows_it_had_moved(self) -> None:
        """The file that was already published goes back to what it was."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        old_a = workflow("old-a")
        old_b = workflow("old-b")
        self.write_committed("a.yml", old_a)
        self.write_committed("b.yml", old_b)

        with mock.patch.object(os, "replace", self.interrupting_replace(2)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

        self.assertEqual(old_a, (self.workflows / "a.yml").read_text(encoding="utf-8"))
        self.assertEqual(old_b, (self.workflows / "b.yml").read_text(encoding="utf-8"))

    def test_an_interruption_raises_the_interruption_again(self) -> None:
        """A publication that was undone did not happen."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        self.write_committed("a.yml", workflow("old-a"))

        with mock.patch.object(os, "replace", self.interrupting_replace(2)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

    def test_an_interruption_keeps_the_permissions_of_the_restored_file(self) -> None:
        """The restored file is the file that was there, permissions included."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        self.write_committed("a.yml", workflow("old-a"), mode=0o640)

        with mock.patch.object(os, "replace", self.interrupting_replace(2)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

        self.assertEqual(0o640, (self.workflows / "a.yml").stat().st_mode & 0o777)

    def test_an_interruption_removes_a_file_it_had_created(self) -> None:
        """A workflow that did not exist before the publication does not exist after."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))

        with mock.patch.object(os, "replace", self.interrupting_replace(1)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

        self.assertFalse((self.workflows / "a.yml").exists())
        self.assertFalse((self.workflows / "b.yml").exists())

    def test_an_interruption_puts_a_removed_workflow_back(self) -> None:
        """A workflow that is no longer declared comes back after an interruption."""
        self.write_generated("a.yml", workflow("a"))
        old = workflow("old")
        self.write_committed("old.yml", old)
        self.write_committed("a.yml", workflow("old-a"))

        # The first move is the removal of the stale workflow, the second is
        # the publication of the new one.
        with mock.patch.object(os, "replace", self.interrupting_replace(2)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

        self.assertEqual(old, (self.workflows / "old.yml").read_text(encoding="utf-8"))
        self.assertEqual(workflow("old-a"), (self.workflows / "a.yml").read_text(encoding="utf-8"))

    def test_an_interruption_while_removing_a_workflow_puts_it_back(self) -> None:
        """The stale workflows that were already moved away come back."""
        self.write_generated("a.yml", workflow("a"))
        old_one = workflow("old-one")
        old_two = workflow("old-two")
        self.write_committed("old-one.yml", old_one)
        self.write_committed("old-two.yml", old_two)

        # The first move takes the first stale workflow away, the second one
        # is interrupted before it happens.
        with mock.patch.object(os, "replace", self.interrupting_replace(2)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

        self.assertEqual(old_one, (self.workflows / "old-one.yml").read_text(encoding="utf-8"))
        self.assertEqual(old_two, (self.workflows / "old-two.yml").read_text(encoding="utf-8"))

    def test_an_interruption_leaves_no_temporary_file(self) -> None:
        """The temporaries of the interrupted run are cleaned up."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))

        with mock.patch.object(os, "replace", self.interrupting_replace(2)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

        self.assertEqual([], sorted(self.workflows.glob("*.yml.tmp")))

    def test_an_interruption_leaves_no_backup(self) -> None:
        """The backups of a publication that was undone are gone with it."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        self.write_committed("a.yml", workflow("old-a"))
        self.write_committed("b.yml", workflow("old-b"))

        with mock.patch.object(os, "replace", self.interrupting_replace(2)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

        self.assertEqual([], sorted(self.workflows.glob("*.yml.bak")))
        self.assertEqual([], sorted(self.workflows.glob(".pkl-backup-*")))

    def test_an_interruption_keeps_the_original_content_it_could_not_restore(self) -> None:
        """A rollback that cannot restore a file says where the original is."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        old_a = workflow("old-a")
        self.write_committed("a.yml", old_a)
        self.write_committed("b.yml", workflow("old-b"))

        with mock.patch.object(os, "replace", self.interrupting_rollback("a.yml", 2)):
            with self.assertRaises(self.module.GeneratorError) as caught:
                self.module.publish(self.generated)

        message = str(caught.exception)
        self.assertIn("could not be restored completely", message)
        kept = sorted(self.workflows.glob(".pkl-backup-*/*.yml.bak"))
        self.assertEqual(1, len(kept))
        self.assertEqual(old_a, kept[0].read_text(encoding="utf-8"))
        self.assertIn(str(kept[0]), message)

    def test_the_generator_can_run_again_after_an_interruption(self) -> None:
        """An interrupted publication leaves nothing behind to clean up by hand."""
        self.write_generated("a.yml", workflow("a"))
        self.write_generated("b.yml", workflow("b"))
        self.write_committed("a.yml", workflow("old-a"))

        with mock.patch.object(os, "replace", self.interrupting_replace(2)):
            with self.assertRaises(KeyboardInterrupt):
                self.module.publish(self.generated)

        written = self.module.publish(self.generated)
        self.assertEqual(["a.yml", "b.yml"], written)
        self.assertEqual(workflow("a"), (self.workflows / "a.yml").read_text(encoding="utf-8"))
        self.assertEqual(workflow("b"), (self.workflows / "b.yml").read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
