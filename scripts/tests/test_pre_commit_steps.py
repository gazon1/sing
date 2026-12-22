"""Tests for the pre-commit steps declared in `hk.pkl` — what a commit may run.

The wrapper in `.githooks/pre-commit` has one job: hand the commit to hk. What hk
then runs is declared in `hk.pkl`, and that declaration is the contract:

  - a commit runs cheap, staged-file checks and nothing else;
  - a commit never invokes Gradle, `./gw` or a compile — the module set is
    Gradle's to decide, and a Git diff is not Gradle's input model (#3642);
  - the Kotlin files are the staged ones, and the markdown check is advisory,
    which is the policy the documentation states;
  - a missing optional tool is reported as a skip, never as a pass.

These are declaration tests: the file is read, not executed. hk itself needs the
pinned toolchain and the network to read its Pkl package, and a hook test that
depends on both is a slow, flaky test of somebody else's installation.
"""

from __future__ import annotations

import pathlib
import re
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
HK_PKL = REPO_ROOT / "hk.pkl"


def _pre_commit_block(text: str) -> str:
    """The `pre-commit` hook's block of `hk.pkl`.

    The block runs until the next hook's opening bracket at the same indentation.
    """
    start = text.index('["pre-commit"]')
    rest = text[start:]
    end = rest.find('\n  ["', 1)
    return rest if end == -1 else rest[:end]


class PreCommitStepsTest(unittest.TestCase):
    """What the pre-commit hook is allowed to run."""

    def setUp(self) -> None:
        self.text = HK_PKL.read_text(encoding="utf-8")
        self.block = _pre_commit_block(self.text)

    def test_the_pre_commit_hook_never_compiles(self):
        for forbidden in ("compile-changed", "gradlew", "./gw", "compileKotlin"):
            self.assertNotIn(
                forbidden,
                self.block,
                f"the commit hook mentions {forbidden} — Gradle owns the module set",
            )

    def test_the_compile_helper_is_gone(self):
        self.assertFalse(
            (REPO_ROOT / "scripts" / "compile-changed.py").exists(),
            "the Git-diff compile helper is back",
        )

    def test_the_ktlint_step_lints_the_staged_kotlin_files(self):
        self.assertIn('glob = List("**/*.kt", "**/*.kts")', self.block)
        self.assertIn("{{files}}", self.block)

    def test_the_markdown_step_is_advisory(self):
        """Findings are reported; the commit goes on.

        The policy is "opt-in/advisory" (`docs/architecture/verification.md`),
        so a step that returns rumdl's exit code would block on a policy the
        documentation calls advisory.
        """
        step = self.block[self.block.index('["rumdl') :]
        self.assertIn("rumdl check {{files}}", step)
        self.assertIn("|| echo", step, "the markdown findings would block the commit")

    def test_a_missing_optional_tool_is_reported_as_a_skip(self):
        step = self.block[self.block.index('["rumdl') :]
        self.assertIn("not installed", step)
        self.assertIn("skipped", step)

    def test_no_other_hook_step_survives(self):
        steps = re.findall(r"^\s{6}\[\"([^\"]+)\"\]", self.block, flags=re.MULTILINE)
        self.assertEqual(["ktlint", "rumdl (markdown, staged)"], steps)


if __name__ == "__main__":
    unittest.main()
