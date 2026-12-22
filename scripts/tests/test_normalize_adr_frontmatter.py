"""CLI tests for normalize-adr-frontmatter.py.

What is left here is the script's *interface*: which arguments it accepts, and
which exit code it returns for which corpus. The frontmatter structure contract
itself — the key vocabulary, the block boundary, the list and block-scalar
shapes — is declared once in `config/docs/adr-corpus.json` and enforced by the
script; restating it as a test inventory only produced a second copy to drift.
"""

import contextlib
import importlib.util
import io
import pathlib
import sys
import tempfile
import unittest

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "normalize-adr-frontmatter.py"
spec = importlib.util.spec_from_file_location("normalize_adr_frontmatter", MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mod)

# Verbatim shape of 2026-09-29-archive-has-no-restore-ui.md: frontmatter never
# closed, so the body runs to EOF and its prose sits inside the block.
UNTERMINATED = """---
title: "Archiving is a one-way door - no restore UI exists"
created: 2026-09-29
status: superseded
tags: [ui, tasks, gap]
> **Superseded in part (2026-09-29):** the missing restore UI has shipped - the
> task detail overflow menu now offers Restore for a trashed task.
archive is implemented as a soft-delete, so "archived" and
"trashed" are the same state.

## Context

Archive works. Restore does not exist.
"""


class ExitCodeTest(unittest.TestCase):
    """The two skip classes must not be conflated.

    A structurally broken ADR is a corpus defect and must fail the gate (exit 3).
    A valid ADR the flat normalizer cannot round-trip is a tool limitation and must
    not fail it (exit 0) — otherwise `docs-audit` is permanently red over 6
    long-standing files and the gate gets disabled again, which is how D2 happened.
    """

    def _run(self, corpus: pathlib.Path, argv):
        """Run main() with DECISIONS_DIR pointed at `corpus`."""
        import contextlib
        import io

        old = mod.DECISIONS_DIR
        saved_argv, saved_out = sys.argv, sys.stdout
        mod.DECISIONS_DIR = corpus
        sys.argv = argv
        buf = io.StringIO()
        code = 0
        try:
            with contextlib.redirect_stdout(buf):
                mod.main()
        except SystemExit as exc:
            code = exc.code or 0
        finally:
            mod.DECISIONS_DIR = old
            sys.argv, sys.stdout = saved_argv, saved_out
        return code, buf.getvalue()

    def test_list_valued_corpus_exits_zero(self):
        with tempfile.TemporaryDirectory() as tmp:
            corpus = pathlib.Path(tmp)
            (corpus / "2026-10-03-list-valued.md").write_text(
                "---\ntitle: T\ndate: 2026-10-03\ndeciders:\n  - Someone\n---\n\n# Body\n"
            )
            code, out = self._run(corpus, [])
        self.assertEqual(code, 0, out)
        self.assertIn("not normalizable", out)
        self.assertIn("0 structurally broken", out)

    def test_structurally_broken_corpus_exits_three(self):
        with tempfile.TemporaryDirectory() as tmp:
            corpus = pathlib.Path(tmp)
            (corpus / "2026-10-03-broken.md").write_text(UNTERMINATED)
            code, out = self._run(corpus, [])
        self.assertEqual(code, 3, out)
        self.assertIn("1 structurally broken", out)


class ArgvTest(unittest.TestCase):
    """`--dry-run` was passed by two callers and read by nobody (#518).

    A dead flag is not cosmetic: it looks like it is doing something, so nobody
    notices when an invocation stops matching the script. These lock down that an
    argument the script does not implement is now an error rather than a shrug.
    """

    def _argv(self, args):
        saved = sys.argv
        buf = io.StringIO()
        code = 0
        try:
            sys.argv = ["normalize-adr-frontmatter.py"] + args
            with contextlib.redirect_stdout(buf):
                try:
                    mod.parse_argv(args)
                except SystemExit as exc:
                    code = exc.code or 0
        finally:
            sys.argv = saved
        return code

    def test_no_arguments_means_report_only(self):
        self.assertFalse(mod.parse_argv([]))

    def test_apply_means_write(self):
        self.assertTrue(mod.parse_argv(["--apply"]))

    def test_the_old_dead_flag_is_now_a_usage_error(self):
        """The flag `.just/tests/mod.just` used to pass."""
        self.assertEqual(self._argv(["--dry-run"]), 2)

    def test_an_unrelated_flag_is_also_refused(self):
        self.assertEqual(self._argv(["--quiet"]), 2)

    def test_help_exits_zero(self):
        self.assertEqual(self._argv(["--help"]), 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
