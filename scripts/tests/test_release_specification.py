"""Tests for the release specification and its traceability register.

The specification of the release system claims that a requirement is "действует"
("in force"). A claim like that is worth exactly as much as the evidence under it,
so the register that pairs every requirement with the file that implements it and
the test that checks it is itself a gate:

* every requirement of `spec.md` is in the register, with the same status;
* a requirement marked "in force" names a file that exists and a test that
  exists and carries that name;
* a requirement that is NOT in force names an issue and says what would close it
  — the rule SC-007 states, turned into something a machine can check.

Without this, "действует" is a word, and the next person has to re-derive it by
reading the whole pipeline again.
"""

import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SPEC_DIR = ROOT / "specs" / "017-release-pipeline"
SPEC = SPEC_DIR / "spec.md"
REGISTER = SPEC_DIR / "traceability.md"

#: A requirement line in the specification: `- **FR-001**: text. **[статус]** — ...`
FR_IN_SPEC = re.compile(r"^- \*\*(FR-\d+)\*\*:.*?\*\*\[([^\]]+)\]\*\*", re.MULTILINE | re.DOTALL)

#: A row of the register: `| FR-001 | ... | files | tests | status |`
ROW_IN_REGISTER = re.compile(r"^\| (FR-\d+) \| (.+) \|\s*$", re.MULTILINE)

#: An open requirement: `- **FR-030** — issue #3640 — признак закрытия: ...`
OPEN_ITEM = re.compile(
    r"^- \*\*(FR-\d+)\*\* — issue (#\d+) — признак закрытия: (.+)$", re.MULTILINE
)

#: A file named in the register, and a test named in it.
FILE_CELL = re.compile(r"`([^`]+)`")
TEST_CELL = re.compile(r"`([^`]+::[^`]+)`")


def _cells(row: str) -> list[str]:
    """The cells of a register row, without the empty leading and trailing ones."""
    return [cell.strip() for cell in row.strip().strip("|").split("|")]


class SpecificationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.spec_text = SPEC.read_text(encoding="utf-8")
        cls.register_text = REGISTER.read_text(encoding="utf-8")
        cls.spec_status = {
            m.group(1): m.group(2).strip() for m in FR_IN_SPEC.finditer(cls.spec_text)
        }
        cls.register_rows = {
            m.group(1): _cells(m.group(2)) for m in ROW_IN_REGISTER.finditer(cls.register_text)
        }
        cls.open_items = {
            m.group(1): (m.group(2), m.group(3).strip())
            for m in OPEN_ITEM.finditer(cls.register_text)
        }


class RegisterCoverageTest(SpecificationTest):
    def test_the_specification_has_requirements_at_all(self):
        # A parser that silently finds nothing would make every other test here
        # pass for the wrong reason.
        self.assertGreaterEqual(len(self.spec_status), 41)

    def test_every_requirement_is_in_the_register(self):
        missing = sorted(set(self.spec_status) - set(self.register_rows))
        self.assertEqual(missing, [], f"требования без строки в реестре: {missing}")

    def test_the_register_names_no_requirement_the_specification_does_not_have(self):
        extra = sorted(set(self.register_rows) - set(self.spec_status))
        self.assertEqual(
            extra, [], f"в реестре есть требования, которых нет в спецификации: {extra}"
        )

    def test_the_status_of_a_requirement_is_the_same_in_both_documents(self):
        for fr, status in sorted(self.spec_status.items()):
            row = self.register_rows[fr]
            self.assertEqual(
                row[-1],
                status,
                f"{fr}: в спецификации статус {status!r}, в реестре {row[-1]!r}",
            )

    def test_every_requirement_names_a_file_and_a_test(self):
        for fr, row in sorted(self.register_rows.items()):
            self.assertGreaterEqual(len(row), 4, f"{fr}: строка реестра разобрана как {row}")
            self.assertTrue(row[1], f"{fr}: не назван файл реализации")
            self.assertTrue(row[2], f"{fr}: не назван проверяющий тест")


class EvidenceTest(SpecificationTest):
    def test_a_file_that_implements_a_requirement_exists(self):
        for fr, row in sorted(self.register_rows.items()):
            if row[-1] != "действует":
                continue
            for path in FILE_CELL.findall(row[1]):
                self.assertTrue(
                    (ROOT / path).is_file(),
                    f"{fr}: файл {path!r} не существует",
                )

    def test_a_test_that_checks_a_requirement_exists_and_carries_that_name(self):
        for fr, row in sorted(self.register_rows.items()):
            if row[-1] != "действует":
                continue
            for reference in TEST_CELL.findall(row[2]):
                path, _, name = reference.partition("::")
                test_file = ROOT / path
                self.assertTrue(test_file.is_file(), f"{fr}: тест {path!r} не существует")
                self.assertIn(
                    f"def {name}(",
                    test_file.read_text(encoding="utf-8"),
                    f"{fr}: в {path} нет теста {name}",
                )


class OpenRequirementTest(SpecificationTest):
    def test_a_requirement_that_is_not_in_force_has_an_issue_and_a_way_to_close_it(self):
        for fr, status in sorted(self.spec_status.items()):
            if status == "действует":
                continue
            self.assertIn(
                fr,
                self.open_items,
                f"{fr} (статус {status!r}) не имеет issue и признака закрытия",
            )

    def test_an_open_requirement_says_what_would_close_it(self):
        for fr, (issue, criterion) in sorted(self.open_items.items()):
            self.assertTrue(issue.startswith("#"), f"{fr}: issue {issue!r} не похож на номер")
            self.assertGreater(len(criterion), 30, f"{fr}: признак закрытия слишком краток")

    def test_an_open_requirement_names_an_issue_that_exists(self):
        # The issue numbers are the ones the specification itself names; a typo in a
        # register that no machine reads is how an open requirement gets forgotten.
        known = {
            "#3578",
            "#3636",
            "#3637",
            "#3638",
            "#3639",
            "#3640",
            "#3648",
            # #3674 — the PR that removed the release-invariant test modules; the
            # requirements they used to cover are now open against it.
            "#3674",
        }
        for fr, (issue, _) in sorted(self.open_items.items()):
            self.assertIn(issue, known, f"{fr}: неизвестный issue {issue}")

    def test_the_register_does_not_leave_a_closed_requirement_open(self):
        for fr in sorted(self.open_items):
            self.assertNotEqual(
                self.spec_status.get(fr),
                "действует",
                f"{fr}: в реестре числится открытым, а в спецификации — действует",
            )


if __name__ == "__main__":
    unittest.main()
