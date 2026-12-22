#!/usr/bin/env python3
"""Tests for check-buf-breaking.py — the Protobuf contract's structural gate.

The gate has two halves and both halves have to be able to fail:

* the COMPARISON — the contract of this branch against the contract of the
  base branch, measured at the merge-base. A base that cannot be found is a
  failure, not a silent pass, and a base that is found is the merge-base and
  not the tip of the base branch;
* the RULES — the fixture matrix. The gate runs the fixtures on every
  invocation, so the rules are exercised against schemas that exist to be
  broken before the gate is trusted to fail on a real one.

The fixtures need Buf itself, so the tests that need it skip when Buf is not
installed — a test that silently stops running is a test that silently stops
proving anything, and the skip says so out loud.
"""

import contextlib
import importlib.util
import io
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest
import unittest.mock

from git_sandbox import git as _git
from git_sandbox import git_output as _git_output
from git_sandbox import sandbox_env

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "check-buf-breaking.py"

_spec = importlib.util.spec_from_file_location("check_buf_breaking", SCRIPT)
buf_gate = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(buf_gate)

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent


def _buf_binary() -> list[str] | None:
    """The Buf binary, resolved past the mise shim.

    The shim reads the project's `mise.toml` from the working directory, so
    it works inside the repository and fails in the temporary repository this
    test has to run Buf in. `mise which` names the installed binary itself.
    """
    mise = shutil.which("mise")
    if mise:
        result = subprocess.run(
            [mise, "which", "buf"],
            cwd=ROOT,
            capture_output=True,
            text=True,
        )
        if result.returncode == 0 and result.stdout.strip():
            return [result.stdout.strip()]
    found = shutil.which("buf")
    return [found] if found else None


def _repository(path):
    """A repository with one commit on `main` and a branch `dev` at it."""
    _git("init", "-b", "main", ".", cwd=path, env=sandbox_env(path))
    _git("config", "user.email", "gate@example.invalid", cwd=path, env=sandbox_env(path))
    _git("config", "user.name", "Gate", cwd=path, env=sandbox_env(path))
    (path / "README.md").write_text("the contract\n", encoding="utf-8")
    _git("add", "README.md", cwd=path, env=sandbox_env(path))
    _git("commit", "-m", "the base", cwd=path, env=sandbox_env(path))
    _git("branch", "dev", cwd=path, env=sandbox_env(path))
    return path


class BaseResolutionTest(unittest.TestCase):
    """The revision the contract is compared against."""

    def test_finds_the_base_branch_and_reports_the_merge_base(self):
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            _git("checkout", "-b", "feature", cwd=repo, env=sandbox_env(repo))
            (repo / "README.md").write_text("the contract, changed\n", encoding="utf-8")
            _git("commit", "-am", "the change", cwd=repo, env=sandbox_env(repo))

            base, label = buf_gate.resolve_base(repo, "dev")

            self.assertEqual(base, _git_output("rev-parse", "dev", cwd=repo, env=sandbox_env(repo)))
            self.assertIn("merge-base(dev, HEAD)", label)

    def test_the_comparison_is_the_merge_base_and_not_the_tip(self):
        """The base branch may have moved on; the contract it forked from is the one to compare."""
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            _git("checkout", "-b", "feature", cwd=repo, env=sandbox_env(repo))
            forked_at = _git_output("rev-parse", "HEAD", cwd=repo, env=sandbox_env(repo))
            (repo / "README.md").write_text("the contract, changed\n", encoding="utf-8")
            _git("commit", "-am", "the change", cwd=repo, env=sandbox_env(repo))

            # The base branch moves on after the fork.
            _git("checkout", "dev", cwd=repo, env=sandbox_env(repo))
            (repo / "README.md").write_text("the contract, moved on\n", encoding="utf-8")
            _git("commit", "-am", "the move", cwd=repo, env=sandbox_env(repo))
            _git("checkout", "feature", cwd=repo, env=sandbox_env(repo))

            base, _label = buf_gate.resolve_base(repo, "dev")

            self.assertEqual(base, forked_at)
            self.assertNotEqual(
                base, _git_output("rev-parse", "dev", cwd=repo, env=sandbox_env(repo))
            )

    def test_a_named_base_that_does_not_exist_fails(self):
        """An unmeasurable comparison is not a pass."""
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            with self.assertRaises(buf_gate.GateFailure) as failure:
                buf_gate.resolve_base(repo, "origin/does-not-exist")
            self.assertIn("does-not-exist", str(failure.exception))

    def test_the_environment_names_the_base(self):
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            with unittest.mock.patch.dict(os.environ, {"SGATE_BASE_REF": "dev"}):
                base, label = buf_gate.resolve_base(repo, None)
            self.assertIn("merge-base(dev, HEAD)", label)
            self.assertTrue(base)

    def test_the_named_base_wins_over_the_environment(self):
        """An explicit base is a claim about the comparison; the environment is a default."""
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            with unittest.mock.patch.dict(os.environ, {"SGATE_BASE_REF": "does-not-exist"}):
                base, _label = buf_gate.resolve_base(repo, "dev")
            self.assertTrue(base)

    def test_a_base_with_no_merge_base_fails(self):
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            _git("checkout", "--orphan", "unrelated", cwd=repo, env=sandbox_env(repo))
            _git(
                "commit",
                "--allow-empty",
                "-m",
                "a root of its own",
                cwd=repo,
                env=sandbox_env(repo),
            )
            _git("checkout", "main", cwd=repo, env=sandbox_env(repo))
            with self.assertRaises(buf_gate.GateFailure):
                buf_gate.resolve_base(repo, "unrelated")

    def test_the_zero_revision_falls_back_to_the_base_branch_and_says_so(self):
        """The first push of a branch has no previous revision.

        The zero SHA names no commit, so it is not a baseline. It must not be
        mistaken for a comparison that found nothing wrong: the gate says so
        and compares against a base that exists.
        """
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            stderr = io.StringIO()
            with unittest.mock.patch.dict(os.environ, {"SGATE_BASE_REF": "0" * 40}):
                with contextlib.redirect_stderr(stderr):
                    base, label = buf_gate.resolve_base(repo, None)
            self.assertIn("zero revision", stderr.getvalue())
            self.assertIn("merge-base(dev, HEAD)", label)
            self.assertTrue(base)

    def test_the_zero_revision_without_a_base_branch_fails(self):
        """No previous revision and no base branch is no comparison — and no pass."""
        with tempfile.TemporaryDirectory() as work:
            repo = pathlib.Path(work)
            _git("init", "-b", "feature", ".", cwd=repo, env=sandbox_env(repo))
            _git("config", "user.email", "gate@example.invalid", cwd=repo, env=sandbox_env(repo))
            _git("config", "user.name", "Gate", cwd=repo, env=sandbox_env(repo))
            (repo / "README.md").write_text("the contract\n", encoding="utf-8")
            _git("add", "README.md", cwd=repo, env=sandbox_env(repo))
            _git("commit", "-m", "the only commit", cwd=repo, env=sandbox_env(repo))
            with unittest.mock.patch.dict(os.environ, {"SGATE_BASE_REF": "0" * 40}):
                with contextlib.redirect_stderr(io.StringIO()):
                    with self.assertRaises(buf_gate.GateFailure) as failure:
                        buf_gate.resolve_base(repo, None)
            self.assertIn("no base branch was found", str(failure.exception))

    def test_the_zero_revision_is_not_a_baseline(self):
        """Named explicitly, the zero SHA is a claim about a commit that is not there."""
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            with self.assertRaises(buf_gate.GateFailure) as failure:
                buf_gate.resolve_base(repo, "0" * 40)
            self.assertIn("zero revision", str(failure.exception))


class PushRangeTest(unittest.TestCase):
    """A push is a RANGE of commits, and the comparison has to cover the range.

    A push that carries two commits - the first one breaking the schema, the
    second one harmless - has to be compared as one range. A base that names
    only the last commit of the push (`HEAD^`) leaves the break outside the
    comparison, and the gate would pass a push that broke the contract.
    """

    def setUp(self):
        self.buf = _buf_binary()
        if not self.buf:
            self.skipTest("Buf is not installed")

    def _push_repository(self, path):
        """A repository whose push carries two commits: C breaks the schema, D does not."""
        _git("init", "-b", "main", ".", cwd=path, env=sandbox_env(path))
        _git("config", "user.email", "gate@example.invalid", cwd=path, env=sandbox_env(path))
        _git("config", "user.name", "Gate", cwd=path, env=sandbox_env(path))
        (path / "buf.yaml").write_text("version: v2\nmodules:\n  - path: proto\n", encoding="utf-8")
        proto = path / "proto" / "spike" / "v1"
        proto.mkdir(parents=True)
        schema = proto / "spike.proto"
        schema.write_text(
            'syntax = "proto3";\npackage spike.v1;\nmessage SpikeEvent {\n  string a = 1;\n}\n',
            encoding="utf-8",
        )
        _git("add", "-A", cwd=path, env=sandbox_env(path))
        _git("commit", "-m", "A: the contract", cwd=path, env=sandbox_env(path))
        # B is the revision the branch was at before the push: the baseline the
        # push event names.
        _git("commit", "--allow-empty", "-m", "B: nothing changed", cwd=path, env=sandbox_env(path))
        base = _git_output("rev-parse", "HEAD", cwd=path, env=sandbox_env(path))
        # C breaks the schema, and it is in the same push as D.
        schema.write_text(
            'syntax = "proto3";\npackage spike.v1;\nmessage SpikeEvent {\n  int32 a = 1;\n}\n',
            encoding="utf-8",
        )
        _git("add", "-A", cwd=path, env=sandbox_env(path))
        _git("commit", "-m", "C: the break", cwd=path, env=sandbox_env(path))
        breaking = _git_output("rev-parse", "HEAD", cwd=path, env=sandbox_env(path))
        # D is harmless, and it is the last commit of the push.
        schema.write_text(
            'syntax = "proto3";\npackage spike.v1;\nmessage SpikeEvent {\n  int32 a = 1;\n  string b = 2;\n}\n',
            encoding="utf-8",
        )
        _git("add", "-A", cwd=path, env=sandbox_env(path))
        _git("commit", "-m", "D: harmless", cwd=path, env=sandbox_env(path))
        return path, base, breaking

    def test_the_whole_push_is_compared_and_not_only_its_last_commit(self):
        with tempfile.TemporaryDirectory() as work:
            repo, base, breaking = self._push_repository(pathlib.Path(work))

            # The baseline the push event names is the revision the branch was
            # at before the push, and the range it opens contains the break.
            resolved, label = buf_gate.resolve_base(repo, base)
            self.assertEqual(base, resolved)
            self.assertIn("merge-base(", label)
            commits = _git_output(
                "rev-list", f"{base}..HEAD", cwd=repo, env=sandbox_env(repo)
            ).split()
            self.assertIn(breaking, commits)
            self.assertEqual(2, len(commits), commits)

            # Against the baseline of the push, the contract is broken: the
            # break is inside the range.
            with self.assertRaises(buf_gate.GateFailure) as failure:
                buf_gate.check_breaking(repo, self.buf, resolved, label)
            self.assertIn("not compatible with the base branch", str(failure.exception))

            # Against `HEAD^` - the commit before the tip, and so the last
            # commit of the push that is left out of the comparison - the same
            # contract is compatible. That is exactly what a gate that
            # compared only that commit would have concluded about a push
            # that broke the schema one commit earlier.
            tip_minus_one = _git_output("rev-parse", "HEAD^", cwd=repo, env=sandbox_env(repo))
            buf_gate.check_breaking(repo, self.buf, tip_minus_one, "merge-base(HEAD^, HEAD)")


class SupportedReleaseTest(unittest.TestCase):
    def test_a_break_hidden_by_the_latest_schema_is_rejected(self):
        buf = _buf_binary()
        if not buf:
            self.skipTest("Buf is not installed")
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            env = sandbox_env(repo)
            (repo / "buf.yaml").write_text((ROOT / "buf.yaml").read_text())
            schema = repo / "proto/fixture/v1/fixture.proto"
            schema.parent.mkdir(parents=True)
            header = 'syntax = "proto3"; package fixture.v1; message Fixture { '
            _git("tag", "v0.9.0", cwd=repo, env=env)
            schema.write_text(header + "string id = 1; }")
            _git("add", "-A", cwd=repo, env=env)
            _git("commit", "-m", "first supported contract", cwd=repo, env=env)
            floor = _git_output("rev-parse", "HEAD", cwd=repo, env=env)
            schema.write_text(header + "string id = 1; string old = 2; }")
            _git("commit", "-am", "add field used in a supported release", cwd=repo, env=env)
            _git("tag", "v1.0.0", cwd=repo, env=env)
            schema.write_text(header + "string id = 1; }")
            _git("commit", "-am", "historical removal before the gate", cwd=repo, env=env)
            latest = _git_output("rev-parse", "HEAD", cwd=repo, env=env)
            _git("tag", "v1.1.0", cwd=repo, env=env)
            # The branch is compatible with the latest release, but the older
            # client still uses field 2. Only the release window catches this.
            schema.write_text(header + "string id = 1; int32 replacement = 2; }")
            buf_gate.check_breaking(repo, buf, latest, "latest release")
            buf_gate.check_breaking(repo, buf, floor, "release floor")
            with self.assertRaisesRegex(buf_gate.GateFailure, "supported release v1.0.0"):
                buf_gate.check_supported_releases(repo, buf, floor)


class LegacyBackupBaselineTest(unittest.TestCase):
    def test_the_workspace_move_does_not_hide_a_backup_field_break(self):
        buf = _buf_binary()
        if not buf:
            self.skipTest("Buf is not installed")
        with tempfile.TemporaryDirectory() as work:
            repo = _repository(pathlib.Path(work))
            env = sandbox_env(repo)
            old = repo / "shared/src/commonMain/proto/backup.proto"
            old.parent.mkdir(parents=True)
            old.write_text(
                'syntax = "proto3"; package com.singularity.todo.core.backup; '
                "message Row { optional string id = 1; }"
            )
            _git("add", "-A", cwd=repo, env=env)
            _git("commit", "-m", "old Backup schema", cwd=repo, env=env)
            revision = _git_output("rev-parse", "HEAD", cwd=repo, env=env)
            (repo / "buf.yaml").write_text((ROOT / "buf.yaml").read_text())
            schema = repo / "proto/backup/v1/backup.proto"
            schema.parent.mkdir(parents=True)
            old.unlink()
            schema.write_text(
                'syntax = "proto3"; package backup.v1; message Row { optional string id = 1; }'
            )
            buf_gate.check_legacy_backup(repo, buf, revision)
            schema.write_text(
                'syntax = "proto3"; package backup.v1; message Row { optional int32 id = 1; }'
            )
            with self.assertRaisesRegex(buf_gate.GateFailure, "legacy Backup v1"):
                buf_gate.check_legacy_backup(repo, buf, revision)
            schema.write_text(
                'syntax = "proto3"; package backup.v1; message Row { reserved 1; reserved "id"; }'
            )
            with self.assertRaisesRegex(buf_gate.GateFailure, "legacy Backup v1"):
                buf_gate.check_legacy_backup(repo, buf, revision)


class BreakingComparisonTest(unittest.TestCase):
    """The comparison against the base branch."""

    def _fake_buf(self, work, exit_code, output):
        """A Buf stand-in that answers with a verdict and a message."""
        script = pathlib.Path(work) / "fake-buf"
        script.write_text(
            '#!/bin/sh\nprintf "%s" "' + output + '"\nexit ' + str(exit_code) + "\n",
            encoding="utf-8",
        )
        script.chmod(0o755)
        return [str(script)]

    def test_a_base_without_a_schema_is_announced_and_passes(self):
        """A contract that is new has nothing to be incompatible with — and says so."""
        with tempfile.TemporaryDirectory() as work:
            buf = self._fake_buf(work, 1, 'Module "proto" had no .proto files')
            buf_gate.check_breaking(pathlib.Path(work), buf, "abc123", "merge-base(dev, HEAD)")

    def test_an_incompatible_contract_fails(self):
        with tempfile.TemporaryDirectory() as work:
            buf = self._fake_buf(work, 1, "Field 3: type change from string to int32")
            with self.assertRaises(buf_gate.GateFailure) as failure:
                buf_gate.check_breaking(pathlib.Path(work), buf, "abc123", "merge-base(dev, HEAD)")
            self.assertIn("not compatible with the base branch", str(failure.exception))


class FixtureMatrixTest(unittest.TestCase):
    """The rules, exercised against schemas that exist to be broken."""

    def setUp(self):
        try:
            self.buf = buf_gate.find_buf()
        except buf_gate.GateFailure as failure:
            self.skipTest("Buf is not installed: " + str(failure))

    def test_every_variant_gets_the_verdict_it_must_get(self):
        report = buf_gate.check_fixtures(ROOT, self.buf)
        self.assertEqual(len(report), len(buf_gate._FIXTURE_EXPECTATIONS))

    def test_the_matrix_is_the_one_the_gate_advertises(self):
        """The table is the claim the gate makes about itself — it has to stay in step with the fixtures."""
        variants = {
            path.name
            for path in (ROOT / "tools" / "buf-fixtures" / "variants").iterdir()
            if path.is_dir()
        }
        self.assertEqual(variants, {name for name, _verdict in buf_gate._FIXTURE_EXPECTATIONS})

    def test_the_workspace_of_the_repository_is_formatted_linted_and_built(self):
        buf_gate.check_workspace(ROOT, self.buf)


class ReservationRuleTest(unittest.TestCase):
    """The reservation rules, one half at a time — Buf's own verdicts.

    The matrix in the gate says what must happen to the fixtures. This test
    asks the same question the other way round: for the five shapes the
    reservation rules decide, it runs Buf itself and reports what happened.

    Nothing here decides anything: the verdicts are Buf's, and the rules are
    the repository's own `buf.yaml`, because Buf runs in the repository and
    reads it there. A mock would prove that the test knows what it expects,
    and not that the rules are in force.
    """

    #: The variant, the verdict it must get, and the shape it is.
    SCENARIOS = (
        (
            "unreserved-removal",
            False,
            "a field deleted with neither its number nor its name reserved",
            False,
        ),
        (
            "field-number-reserved-removal",
            False,
            "a field deleted with its number reserved and its name not",
            True,
        ),
        (
            "reserved-removal",
            True,
            "a field deleted with its number and its name reserved",
            False,
        ),
        (
            "enum-number-reserved-removal",
            False,
            "an enum value deleted with its number reserved and its name not",
            True,
        ),
        (
            "enum-reserved-removal",
            True,
            "an enum value deleted with its number and its name reserved",
            False,
        ),
    )

    def setUp(self):
        try:
            self.buf = buf_gate.find_buf()
        except buf_gate.GateFailure as failure:
            self.skipTest("Buf is not installed: " + str(failure))

    def test_the_reservation_rules_bite_as_the_contract_says(self):
        fixtures = ROOT / "tools" / "buf-fixtures"
        with tempfile.TemporaryDirectory() as work:
            images = pathlib.Path(work)
            baseline_image = images / "baseline.binpb"
            buf_gate.build_image(ROOT, self.buf, fixtures / "baseline", baseline_image)

            for name, must_pass, shape, blames_the_name in self.SCENARIOS:
                with self.subTest(variant=name):
                    variant = fixtures / "variants" / name
                    self.assertTrue(variant.is_dir(), f"the fixture variant {name} is gone")
                    variant_image = images / f"{name}.binpb"
                    buf_gate.build_image(ROOT, self.buf, variant, variant_image)

                    result = buf_gate.run(
                        [
                            *self.buf,
                            "breaking",
                            "--against",
                            str(baseline_image),
                            str(variant_image),
                        ],
                        ROOT,
                    )
                    output = (result.stdout + result.stderr).strip()
                    passed = result.returncode == 0
                    self.assertEqual(
                        passed,
                        must_pass,
                        f"{shape} {'passed' if passed else 'failed'} the gate, and it must "
                        f"{'pass' if must_pass else 'fail'}:\n{output}",
                    )

                    if blames_the_name and not passed:
                        # The number is reserved in this shape, so the only
                        # rule that can forbid it is the name one. Buf says
                        # which rule it applied, and the test reads it.
                        self.assertIn(
                            "without reserving the name",
                            output,
                            f"{shape} was forbidden by another rule than the name one:\n{output}",
                        )


if __name__ == "__main__":
    unittest.main()
