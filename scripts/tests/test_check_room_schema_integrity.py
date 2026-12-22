"""Tests for check-room-schema-integrity.py.

The gate exists because this project shipped a build that crashed for every user
with an existing database. `SyncColumns.server_version` was added to
`sync_shadow`; the exported schema moved to 37 while `SCHEMA_VERSION` stayed at
36 and no migration existed. Room's identity-hash check then failed at first
query. No test saw it, because every test creates its own database and a fresh
database has no identity to mismatch.

That failure mode — a gate that passes while the thing it guards is broken — is
the one these tests exist to prevent, so the emphasis is not on "the rules
return violations" but on the parsers still reading the shapes they were
written against. A regex that stops matching reports success having checked
nothing, and that is invisible from the outside: the gate goes green on a tree
where every migration entry has been deleted.

The parsers are therefore tested against text that differs from the real files
in whitespace, ordering and formatting, because the real files are the only
sample that happens to be lying around and a parser fitted to one file is a
parser that breaks on the next edit.
"""

import importlib.util
import json
import pathlib
import sys
import tempfile
import unittest

MODULE_PATH = pathlib.Path(__file__).resolve().parent.parent / "check-room-schema-integrity.py"
spec = importlib.util.spec_from_file_location("check_room_schema_integrity", MODULE_PATH)
mod = importlib.util.module_from_spec(spec)
# `@dataclass` resolves annotations through `sys.modules[cls.__module__]`, which
# is None when the module was never registered. Without this line `exec_module`
# raises AttributeError before a single test runs.
sys.modules[spec.name] = mod
spec.loader.exec_module(mod)


def write(path: pathlib.Path, text: str) -> pathlib.Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return path


class SchemaVersionParsingTest(unittest.TestCase):
    """`SCHEMA_VERSION` is the anchor every other rule hangs off."""

    def test_named_constant(self):
        self.assertEqual(mod.parse_schema_version("const val SCHEMA_VERSION = 37\n"), 37)

    def test_public_constant(self):
        self.assertEqual(mod.parse_schema_version("public const val SCHEMA_VERSION = 4\n"), 4)

    def test_inline_literal_in_database_annotation(self):
        # A tree that inlines the number must still be checked, not silently
        # treated as unparseable — "cannot read the version" and "the version
        # is fine" must never produce the same outcome.
        source = (
            "@Database(\n    entities = [],\n    version = 12,\n)\nabstract class AppDatabase\n"
        )
        self.assertEqual(mod.parse_schema_version(source), 12)

    def test_named_constant_wins_over_inline(self):
        source = "const val SCHEMA_VERSION = 41\n@Database(version = 40)\n"
        self.assertEqual(mod.parse_schema_version(source), 41)

    def test_absent_version_is_none(self):
        self.assertIsNone(mod.parse_schema_version("class AppDatabase\n"))


class AutoMigrationParsingTest(unittest.TestCase):
    def test_single_line_form(self):
        source = "AutoMigration(from = 36, to = 37, spec = Migration36To37::class),"
        self.assertEqual(mod.parse_auto_migrations(source), {(36, 37)})

    def test_multiline_form(self):
        source = (
            "AutoMigration(\n    from = 12,\n    to = 13,\n    spec = Migration12To13::class,\n),"
        )
        self.assertEqual(mod.parse_auto_migrations(source), {(12, 13)})

    def test_many_entries(self):
        source = "\n".join(
            f"        AutoMigration(from = {n}, to = {n + 1}, spec = Migration{n}To{n + 1}::class),"
            for n in range(5, 10)
        )
        self.assertEqual(mod.parse_auto_migrations(source), {(n, n + 1) for n in range(5, 10)})

    def test_spec_class_recovered(self):
        source = "AutoMigration(from = 31, to = 32, spec = Migration31To32::class),"
        self.assertEqual(mod.parse_spec_classes(source)[(31, 32)], "Migration31To32")

    def test_non_matching_text_ignored(self):
        self.assertEqual(
            mod.parse_auto_migrations("// AutoMigration is a Room annotation\n"), set()
        )


class ManualMigrationNameTest(unittest.TestCase):
    """A manual step names its class after the step it covers.

    The name is the contract between the two sides of the manual steps: this
    gate reads the list of manual steps, and the Kotlin test reads the versions
    off the instances Room is given. Neither side parses a Kotlin declaration,
    so the name is what says which step a class covers — and the two have to
    agree about it.
    """

    def test_a_name_that_agrees_with_the_step_is_clean(self):
        found = mod.check_manual_migration_names({(45, 46): "Migration45To46"})
        self.assertEqual(found, [])

    def test_a_name_that_says_another_step_is_a_finding(self):
        found = mod.check_manual_migration_names({(45, 46): "Migration44To45"})
        self.assertEqual([v.rule for v in found], ["manual-migration-names"])
        self.assertIn("Migration45To46", found[0].message)

    def test_the_declared_list_agrees_with_its_own_names(self):
        found = mod.check_manual_migration_names(mod.MANUAL_MIGRATIONS)
        self.assertEqual(found, [])


class ScenarioReadTest(unittest.TestCase):
    """A scenario file that does not parse is a finding, not an exception.

    The generator reads the files before it writes anything, so a file that
    breaks the format ends the run with a message that names the file — and the
    tree behind it is not half-rewritten on the way there.
    """

    def _dir_with(self, content: str) -> pathlib.Path:
        root = pathlib.Path(tempfile.mkdtemp())
        (root / "31-to-32.yaml").write_text(content)
        return root

    def test_a_file_that_parses_is_read(self):
        root = self._dir_with(
            "from: 31\nto: 32\nscenarios:\n  - name: a claim\n    seed: []\n    expect:\n"
            '      - sql: "SELECT 1"\n        equals: 1\n'
        )
        files, finding = mod.read_scenario_files(root)
        self.assertIsNone(finding)
        self.assertEqual(len(files), 1)

    def test_a_file_that_does_not_parse_is_a_finding(self):
        root = self._dir_with("from: 31\nto: 32\nscenarios: []\n")
        files, finding = mod.read_scenario_files(root)
        self.assertEqual(files, [])
        self.assertIsNotNone(finding)
        self.assertIn("31-to-32.yaml", finding)


class ExportedSchemaTest(unittest.TestCase):
    def test_versions_from_filenames(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = pathlib.Path(tmp)
            for n in (4, 5, 37):
                (d / f"{n}.json").write_text("{}")
            (d / "notes.json").write_text("{}")
            self.assertEqual(sorted(mod.exported_versions(d)), [4, 5, 37])

    def test_missing_directory(self):
        self.assertEqual(mod.exported_versions(pathlib.Path("/nonexistent-schema-dir")), {})

    def test_reads_version_and_tables(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "37.json"
            p.write_text('{"database": {"version": 37, "entities": [{"tableName": "tasks"}]}}')
            self.assertEqual(mod.read_schema_version(p), 37)
            self.assertEqual(mod.read_schema_tables(p), {"tasks"})

    def test_malformed_json_is_none_not_an_exception(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "37.json"
            p.write_text("{ not json")
            self.assertIsNone(mod.read_schema_version(p))
            self.assertIsNone(mod.read_schema_tables(p))

    def test_schema_without_entities_is_none(self):
        # A JSON file that parses but is not a Room schema must not read as
        # "zero tables", which would satisfy the equality check vacuously.
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "37.json"
            p.write_text('{"database": {"version": 37}}')
            self.assertIsNone(mod.read_schema_tables(p))


class SourceTableNamesTest(unittest.TestCase):
    def test_reads_table_name_declarations(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            write(
                root
                / "core-database/src/commonMain/kotlin/com/singularity/todo/feature/tasks/TaskEntity.kt",
                '@Entity(tableName = "tasks")\nclass TaskEntity\n',
            )
            self.assertEqual(mod.source_table_names(root), {"tasks"})

    def test_multiple_files_union(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            base = root / "core-database/src/commonMain/kotlin/com/singularity/todo"
            write(base / "a/TaskEntity.kt", '@Entity(tableName = "tasks")\n')
            write(base / "b/SyncShadowEntity.kt", '@Entity(tableName = "sync_shadow")\n')
            self.assertEqual(mod.source_table_names(root), {"tasks", "sync_shadow"})

    def test_absent_source_dir(self):
        self.assertEqual(mod.source_table_names(pathlib.Path("/nonexistent-src")), set())


class FloorConsistencyTest(unittest.TestCase):
    """The floor is an assertion about history, so it must be checkable.

    `SUPPORTED_FROM_VERSION` exists because v4 was never distributed: the app is
    0.1.0 with no release tag. The cost of that declaration is that it can go
    stale — once someone writes the 4 -> 5 migration it is false. These tests
    pin both directions of that drift.
    """

    def setUp(self):
        self.saved = mod.get_floor()

    def tearDown(self):
        mod.set_floor(self.saved)

    def test_matching_floor_is_clean(self):
        mod.set_floor(5)
        self.assertEqual(mod.check_floor_is_consistent({(5, 6), (6, 7)}, set(), 7), [])

    def test_migration_below_floor_is_stale(self):
        mod.set_floor(5)
        found = mod.check_floor_is_consistent({(4, 5), (5, 6)}, set(), 6)
        self.assertEqual([v.rule for v in found], ["floor-consistent"])

    def test_floor_above_chain_leaves_a_step_unchecked(self):
        mod.set_floor(7)
        found = mod.check_floor_is_consistent({(5, 6), (6, 7)}, set(), 7)
        self.assertEqual([v.rule for v in found], ["floor-consistent"])

    def test_no_migrations_is_not_a_floor_finding(self):
        # An empty chain is rule 2's business. Reporting it here too would be
        # two findings for one defect.
        mod.set_floor(5)
        self.assertEqual(mod.check_floor_is_consistent(set(), set(), 7), [])

    def test_a_hand_written_step_below_the_floor_is_stale(self):
        # A step written by hand states its versions in the class, not in the
        # annotation. A floor that only reads the annotation lets it slip
        # under, and the declaration goes stale without anybody noticing.
        mod.set_floor(5)
        found = mod.check_floor_is_consistent({(5, 6)}, {(4, 5)}, 6)
        self.assertEqual([v.rule for v in found], ["floor-consistent"])

    def test_a_hand_written_step_at_the_floor_is_clean(self):
        mod.set_floor(5)
        self.assertEqual(mod.check_floor_is_consistent({(5, 6)}, {(5, 6)}, 6), [])


class ColumnsAgreeTest(unittest.TestCase):
    """The export and the entities must describe the same tables.

    Room writes the export at build time, so an entity that grew a column and
    was never re-exported is invisible until a build runs and Room's own
    validation says the schema does not match — on the second minute of CI, on
    the branch that made the change. This rule answers the same question from
    the sources.
    """

    def _tree(self, entity_source: str, fields: list[dict]) -> pathlib.Path:
        root = pathlib.Path(self.enterContext(tempfile.TemporaryDirectory()))
        schema_dir = root / "core-database/schemas/com.singularity.todo.core.database.AppDatabase"
        schema_dir.mkdir(parents=True)
        (schema_dir / "6.json").write_text(
            json.dumps(
                {"database": {"version": 6, "entities": [{"tableName": "tasks", "fields": fields}]}}
            )
        )
        source_dir = root / "core-database/src/commonMain/kotlin/com/singularity/todo/core/database"
        source_dir.mkdir(parents=True)
        (source_dir / "TaskEntity.kt").write_text(entity_source)
        return root

    def test_a_matching_export_is_clean(self):
        root = self._tree(
            '@Entity(tableName = "tasks")\nclass TaskEntity(val id: String)\n',
            [{"columnName": "id", "affinity": "TEXT"}],
        )
        found = mod.check_columns_agree(
            root / "core-database/schemas/com.singularity.todo.core.database.AppDatabase", 6, root
        )
        self.assertEqual([str(v) for v in found], [])

    def test_a_column_the_export_does_not_have_is_found(self):
        """The defect: the entity grew a column and nobody re-exported."""
        root = self._tree(
            '@Entity(tableName = "tasks")\nclass TaskEntity(val id: String, val title: String)\n',
            [{"columnName": "id", "affinity": "TEXT"}],
        )
        found = mod.check_columns_agree(
            root / "core-database/schemas/com.singularity.todo.core.database.AppDatabase", 6, root
        )
        self.assertEqual([v.rule for v in found], ["columns-agree"])
        self.assertIn("title", str(found[0]))

    def test_a_table_the_export_does_not_have_is_found(self):
        root = self._tree(
            '@Entity(tableName = "tasks")\nclass TaskEntity(val id: String)\n',
            [{"columnName": "id", "affinity": "TEXT"}],
        )
        other = (
            root / "core-database/src/commonMain/kotlin/com/singularity/todo/core/database/Ghost.kt"
        )
        other.write_text('@Entity(tableName = "ghosts")\nclass GhostEntity(val id: String)\n')
        found = mod.check_columns_agree(
            root / "core-database/schemas/com.singularity.todo.core.database.AppDatabase", 6, root
        )
        self.assertEqual([v.rule for v in found], ["columns-agree"])
        self.assertIn("ghosts", str(found[0]))

    def test_a_column_the_entity_does_not_declare_is_found(self):
        root = self._tree(
            '@Entity(tableName = "tasks")\nclass TaskEntity(val id: String)\n',
            [{"columnName": "id", "affinity": "TEXT"}, {"columnName": "ghost", "affinity": "TEXT"}],
        )
        found = mod.check_columns_agree(
            root / "core-database/schemas/com.singularity.todo.core.database.AppDatabase", 6, root
        )
        self.assertEqual([v.rule for v in found], ["columns-agree"])
        self.assertIn("ghost", str(found[0]))

    def test_no_entities_at_all_is_a_finding_not_a_pass(self):
        """A rule that compares nothing must say so."""
        root = self._tree(
            "class TaskEntity(val id: String)\n",
            [{"columnName": "id", "affinity": "TEXT"}],
        )
        found = mod.check_columns_agree(
            root / "core-database/schemas/com.singularity.todo.core.database.AppDatabase", 6, root
        )
        self.assertEqual([v.rule for v in found], ["columns-agree"])


class ScenarioTestCurrentTest(unittest.TestCase):
    """The generated scenario test is what the scenario files say.

    The scenarios are data and the test is generated from them, so the two can
    disagree — and a test file that disagrees with the data is a test of
    something else.
    """

    SCENARIO_YAML = (
        "from: 31\n"
        "to: 32\n"
        "scenarios:\n"
        "  - name: a claim\n"
        "    seed: []\n"
        "    expect:\n"
        '      - sql: "SELECT 1"\n'
        "        equals: 1\n"
    )

    def _tree(self, with_test: bool = True, generated: str = "") -> pathlib.Path:
        root = pathlib.Path(self.enterContext(tempfile.TemporaryDirectory()))
        scenario_dir = root / mod.SCENARIO_DIR_RELATIVE
        scenario_dir.mkdir(parents=True)
        (scenario_dir / "31-to-32.yaml").write_text(self.SCENARIO_YAML, encoding="utf-8")
        if with_test:
            path = root / mod.SCENARIO_TEST_RELATIVE
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(
                generated or mod.render_scenario_test(mod.load_scenarios(scenario_dir)),
                encoding="utf-8",
            )
        return root

    def test_a_current_file_is_clean(self):
        root = self._tree()
        self.assertEqual(mod.check_scenarios_current(root), [])

    def test_a_stale_file_is_found(self):
        root = self._tree(generated="// stale\n")
        found = mod.check_scenarios_current(root)
        self.assertEqual([v.rule for v in found], ["migration-scenarios-current"])
        self.assertIn("regenerate", str(found[0]))

    def test_a_missing_file_is_found(self):
        root = self._tree(with_test=False)
        found = mod.check_scenarios_current(root)
        self.assertEqual([v.rule for v in found], ["migration-scenarios-current"])
        self.assertIn("missing", str(found[0]))

    def test_a_tree_without_scenarios_is_not_a_finding(self):
        """No scenario directory means no claim to check, not a broken claim."""
        root = pathlib.Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.assertEqual(mod.check_scenarios_current(root), [])


class RegistrySanityTest(unittest.TestCase):
    """The constants that encode the project's history must be self-consistent."""

    def test_every_manual_migration_is_a_real_step(self):
        for frm, to in mod.MANUAL_MIGRATIONS:
            self.assertEqual(to, frm + 1, f"MANUAL_MIGRATIONS has a non-adjacent pair {(frm, to)}")

    def test_floor_is_a_positive_integer(self):
        self.assertIsInstance(mod.get_floor(), int)
        self.assertGreater(mod.get_floor(), 0)

    def test_min_exports_allows_a_chain(self):
        self.assertGreaterEqual(mod.MIN_EXPORTS, 2)


class RoundTripRenderingTest(unittest.TestCase):
    """The generated round-trip test — the part of the chain no file can prove.

    The gate cannot read whether a migration produces the schema its successor
    claims; that is a property of running the chain. The test that runs it is
    generated from the exported schemas, so the question becomes "is the
    committed file what the generator produces" — which is answerable.
    """

    def test_a_step_becomes_a_case(self):
        source = mod.render_roundtrip_test([(5, 6)])
        self.assertIn("@ParameterizedTest", source)
        self.assertIn("            5,\n", source)
        self.assertIn("roundTripFrom(version)", source)
        self.assertIn("class MigrationRoundTripTest", source)

    def test_the_file_declares_one_function(self):
        """Forty methods in one class is forty functions, and detekt's bar is sixteen.

        The generated file is one parameterized case over the versions, so the
        file holds one function and still reports one case per version.
        """
        source = mod.render_roundtrip_test([(v, v + 1) for v in range(5, 45)])
        self.assertEqual(source.count("fun `"), 1, "the generated file must hold one function")
        self.assertIn("            5,\n", source)
        self.assertIn("            44,\n", source)

    def test_the_generated_code_follows_the_conventions_detekt_enforces(self):
        """The generator's output is checked before it is written.

        The generator wrote forty methods into one class, and detekt said
        `TooManyFunctions`; then it wrote a `@ValueSource` on one line, and
        ktlint said `MaximumLineLength`. Both were found by running Gradle
        twice — eight minutes each, on a host busy with somebody else's build.
        The rules are mechanical, so they are checked in milliseconds.
        """
        source = mod.render_roundtrip_test([(v, v + 1) for v in range(5, 45)])
        self.assertEqual([], mod.kotlin_convention_findings(source))

    def test_a_line_detekt_would_reject_is_found_without_gradle(self):
        source = mod.render_roundtrip_test([(5, 6)]) + "// " + ("x" * mod.MAX_LINE_LENGTH) + "\n"
        findings = mod.kotlin_convention_findings(source)
        self.assertTrue(
            any("characters long" in finding for finding in findings),
            findings,
        )

    def test_too_many_functions_are_found_without_gradle(self):
        source = "\n".join(
            f"    fun case{index}() {{}}" for index in range(mod.MAX_FUNCTIONS_PER_CLASS + 1)
        )
        findings = mod.kotlin_convention_findings(source)
        self.assertTrue(
            any("functions" in finding for finding in findings),
            findings,
        )

    def test_the_rendering_is_a_pure_function_of_the_steps(self):
        """The file the gate reads and the file it would write are one string.

        A check that compares against something else reports a stale file as
        current, and the file nobody looks at is the one that changed.
        """
        steps = [(5, 6), (6, 7)]
        self.assertEqual(mod.render_roundtrip_test(steps), mod.render_roundtrip_test(steps))
        self.assertNotEqual(mod.render_roundtrip_test(steps), mod.render_roundtrip_test([(5, 6)]))

    def test_the_generated_file_says_it_is_generated(self):
        source = mod.render_roundtrip_test([(5, 6)])
        self.assertIn("GENERATED FILE", source)
        self.assertIn("--write", source)

    def test_the_steps_start_at_the_support_floor(self):
        """Below the floor there is no migration to run, so there is no test."""
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            mod._make_compliant(root)
            steps = mod.migration_steps(root)
            self.assertEqual(steps, [(5, 6)], f"expected the chain from the floor, got {steps}")

    def test_the_rule_is_silent_on_a_current_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            mod._make_compliant(root)
            found = mod.check_roundtrip_test_current(root)
            self.assertEqual([str(v) for v in found], [], f"unexpected findings: {found}")

    def test_the_rule_fires_on_a_stale_file(self):
        """The defect: the file is still there and no longer covers the newest step."""
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            mod._make_compliant(root)
            path = root / mod.ROUND_TRIP_TEST_RELATIVE
            path.write_text(path.read_text().replace("            5,\n", "            4,\n"))
            found = mod.check_roundtrip_test_current(root)
            self.assertTrue(
                any(v.rule == "roundtrip-test-current" for v in found),
                f"expected the rule to fire, got {[str(v) for v in found] or 'clean'}",
            )

    def test_the_rule_fires_when_the_helper_is_gone(self):
        """The generated test calls a helper; a missing helper is a broken build."""
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            mod._make_compliant(root)
            (root / mod.ROUND_TRIP_SUPPORT_RELATIVE).unlink()
            found = mod.check_roundtrip_test_current(root)
            self.assertTrue(
                any(v.rule == "roundtrip-test-current" for v in found),
                f"expected the rule to fire, got {[str(v) for v in found] or 'clean'}",
            )

    def test_the_repository_file_is_what_the_generator_produces(self):
        path = mod.ROOT / mod.ROUND_TRIP_TEST_RELATIVE
        self.assertTrue(path.is_file(), f"{mod.ROUND_TRIP_TEST_RELATIVE} is missing")
        steps = mod.migration_steps(mod.ROOT)
        self.assertGreater(len(steps), 0, "the repository has no migration steps to cover")
        self.assertEqual(
            path.read_text(),
            mod.render_roundtrip_test(steps),
            "the committed round-trip test is stale — regenerate it with "
            "`python3 scripts/check-room-schema-integrity.py --write`",
        )


class RealTreeTest(unittest.TestCase):
    """The gate must be clean against the repository it ships in.

    Without this, every control above could pass while the real tree drifted
    into a state the gate would reject — the failure this project already paid
    for once.
    """

    def test_repository_is_clean(self):
        found = mod.run_all(mod.ROOT)
        self.assertEqual(
            [str(v) for v in found], [], f"gate reports violations on the real tree: {found}"
        )

    def test_repository_head_matches_its_exports(self):
        source = (
            mod.ROOT
            / "core-database/src/commonMain/kotlin/com/singularity/todo/core/database/AppDatabase.kt"
        ).read_text()
        version = mod.parse_schema_version(source)
        exports = mod.exported_versions(mod.SCHEMA_DIR)
        self.assertIsNotNone(version)
        self.assertGreaterEqual(max(exports), version)
        self.assertEqual(
            max(exports), version, "head export and SCHEMA_VERSION must be the same version"
        )


if __name__ == "__main__":
    unittest.main()
