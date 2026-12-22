"""Tests for the investigated package and declared-Gradle dependency graph."""

import importlib.util
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


def load_graph_module():
    path = Path(__file__).resolve().parents[1] / "package-dependency-graph.py"
    spec = importlib.util.spec_from_file_location("package_dependency_graph", path)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


graph = load_graph_module()


class PackageDependencyGraphTest(unittest.TestCase):
    def test_render_keeps_module_package_and_gradle_layers_separate(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.prepare(root, mapped=(":a", ":b"), excluded=(":empty",))
            self.write(
                root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\n"
                "import com.singularity.todo.feature.tasks.domain.model.*\n",
            )
            self.write(
                root
                / "b/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt",
                "package com.singularity.todo.feature.tasks.domain.model\nclass Task\n",
            )
            self.write(
                root / "pro/src/main/kotlin/com/singularity/todo/feature/pro/Pro.kt",
                "package com.singularity.todo.feature.pro\nclass Pro\n",
            )
            self.write(
                root / "a/build.gradle.kts",
                'dependencies { implementation(project(":b")) }\n',
            )
            self.write(
                root / "empty/build.gradle.kts",
                'dependencies { detektPlugins(project(":a")) }\n',
            )
            self.write(
                root / "pro/build.gradle.kts",
                'dependencies { api(project(":b")) }\n',
            )

            generated, counts = self.render(root)

            self.assertEqual(3, counts["modules_with_kotlin"])
            self.assertEqual(4, counts["inventory_modules"])
            self.assertEqual(1, counts["conditional_modules"])
            self.assertEqual(3, counts["gradle_declarations"])
            self.assertIn("| `:empty` | not mapped by decision |", generated["report.md"])
            self.assertIn(
                "| `:pro` | conditional app production (-PwithPro=true) |",
                generated["report.md"],
            )
            self.assertIn(
                "com.singularity.todo.core.sync\tcom.singularity.todo.feature.tasks.domain.model\t1\t0\t1",
                generated["package-graph.tsv"],
            )
            self.assertIn(
                ":a\t:b\timplementation\tmain-compile\ta/build.gradle.kts",
                generated["gradle-project-dependencies.tsv"],
            )
            self.assertIn(
                ":empty\t:a\tdetektPlugins\ttooling\tempty/build.gradle.kts",
                generated["gradle-project-dependencies.tsv"],
            )
            self.assertIn(
                ":pro\t:b\tapi\tmain-compile\tpro/build.gradle.kts",
                generated["gradle-project-dependencies.tsv"],
            )
            self.assertIn("## 2. Kotlin package graph", generated["report.md"])
            self.assertIn(
                "## 3. Ownership, runtime and extraction evidence", generated["report.md"]
            )
            self.assertIn("## 4. Declared Gradle project dependencies", generated["report.md"])

    def test_parser_handles_wildcards_aliases_nested_types_and_qualified_references(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.prepare(root, mapped=(":a", ":tasks", ":projects"), excluded=())
            self.write(
                root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\n"
                "import com.singularity.todo.feature.tasks.domain.model.*\n"
                "import com.singularity.todo.feature.tasks.domain.model.Task as ProjectTask\n"
                "import com.singularity.todo.feature.tasks.domain.model.Container.Nested\n"
                "val project = com.singularity.todo.feature.projects.domain.Project\n",
            )
            self.write(
                root
                / "tasks/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt",
                "package com.singularity.todo.feature.tasks.domain.model\nclass Task\n",
            )
            self.write(
                root
                / "projects/src/commonMain/kotlin/com/singularity/todo/feature/projects/domain/Project.kt",
                "package com.singularity.todo.feature.projects.domain\nclass Project\n",
            )

            scanned = graph.scan(root, self.model_path(root))
            packages = {file.package for file in scanned.files}
            edges, unresolved = graph.package_edges(list(scanned.files), packages)

            self.assertEqual(3, len(scanned.inventory.roots))
            self.assertEqual([], unresolved)
            task_edge = (
                "com.singularity.todo.core.sync",
                "com.singularity.todo.feature.tasks.domain.model",
            )
            project_edge = (
                "com.singularity.todo.core.sync",
                "com.singularity.todo.feature.projects.domain",
            )
            self.assertEqual(3, edges[task_edge].imports)
            self.assertEqual(1, edges[project_edge].qualified_usages)

    def test_comments_and_strings_do_not_create_qualified_dependencies(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.prepare(root, mapped=(":a", ":tasks"), excluded=())
            self.write(
                root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "/* package com.singularity.todo.wrong\n"
                "import com.singularity.todo.feature.tasks.domain.model.Fake */\n"
                "package com.singularity.todo.core.sync\n"
                "// com.singularity.todo.feature.tasks.domain.model.Task\n"
                "/** com.singularity.todo.feature.tasks.domain.model.Task */\n"
                "/* outer /* nested */ com.singularity.todo.feature.tasks.domain.model.Task */\n"
                'val plain = "com.singularity.todo.feature.tasks.domain.model.Task"\n'
                'val raw = """com.singularity.todo.feature.tasks.domain.model.Task"""\n'
                "import com.singularity.todo.feature.tasks.domain.model.Task\n"
                "val real = com.singularity.todo.feature.tasks.domain.model.Task\n",
            )
            self.write(
                root
                / "tasks/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt",
                "package com.singularity.todo.feature.tasks.domain.model\nclass Task\n",
            )

            scanned = graph.scan(root, self.model_path(root))
            packages = {file.package for file in scanned.files}
            edges, _ = graph.package_edges(list(scanned.files), packages)
            edge = (
                "com.singularity.todo.core.sync",
                "com.singularity.todo.feature.tasks.domain.model",
            )

            self.assertEqual(1, edges[edge].imports)
            self.assertEqual(1, edges[edge].qualified_usages)
            self.assertEqual(
                "com.singularity.todo.core.sync",
                next(file.package for file in scanned.files if file.module == ":a"),
            )

    def test_unresolved_project_imports_are_reported_without_becoming_edges(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.prepare(root, mapped=(":a",), excluded=())
            self.write(
                root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\n"
                "import com.singularity.todo.feature.missing.Missing\n",
            )

            generated, counts = self.render(root)

            self.assertEqual(1, counts["unresolved_internal_imports"])
            self.assertIn(
                "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt\t"
                "com.singularity.todo.core.sync\tcom.singularity.todo.feature.missing.Missing",
                generated["unresolved-internal-imports.tsv"],
            )
            self.assertNotIn("com.singularity.todo.feature.missing", generated["package-graph.tsv"])

    def test_missing_source_root_fails_closed(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.prepare(root, mapped=(":a",), excluded=())
            self.write(
                root / "config/source-roots.tsv",
                ":a\tcommonMain\ta/src/commonMain\t-\n",
            )

            with self.assertRaisesRegex(graph.source_roots.InventoryError, "does not exist"):
                graph.scan(root, self.model_path(root))

    def test_candidate_constraints_use_only_files_that_contain_the_edge(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.write(
                root / "config/source-roots.tsv",
                ":shared\tcommonMain\tshared/src/commonMain\t-\n"
                ":shared\tandroidMain\tshared/src/androidMain\t-\n",
            )
            self.write(root / "config/source-roots-excluded.tsv", "# none\n")
            self.prepare_required_inputs(root)
            self.write(
                root / "shared/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\nclass A\n",
            )
            self.write(
                root / "shared/src/androidMain/kotlin/com/singularity/todo/core/sync/PlatformA.kt",
                "package com.singularity.todo.core.sync\n"
                "import com.singularity.todo.feature.tasks.domain.model.Task\n",
            )
            self.write(
                root
                / "shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt",
                "package com.singularity.todo.feature.tasks.domain.model\nclass Task\n",
            )

            generated, _ = self.render(root)

            row = next(
                line
                for line in generated["package-cut-candidates.tsv"].splitlines()
                if line.startswith("core-to-feature\tcore.sync\tfeature.tasks")
            )
            columns = row.split("\t")
            self.assertEqual("1", columns[5])
            self.assertEqual("androidMain", columns[9])
            self.assertEqual("android", columns[10])
            self.assertEqual("commonMain", columns[12])

    def test_pro_is_conditional_and_auxiliary_roots_are_not_mixed_into_app_graph(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.prepare(
                root,
                mapped=(":a",),
                excluded=(":detekt-rules",),
                auxiliary=(":detekt-rules",),
            )
            self.write(
                root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\nclass A\n",
            )
            self.write(
                root / "pro/src/main/kotlin/com/singularity/todo/feature/pro/Pro.kt",
                "package com.singularity.todo.feature.pro\nclass Pro\n",
            )
            self.write(
                root / "detekt-rules/src/main/kotlin/com/example/Rule.kt",
                "package com.example\nclass Rule\n",
            )

            generated, counts = self.render(root)

            self.assertIn(
                "| `:pro` | conditional app production (-PwithPro=true) |", generated["report.md"]
            )
            self.assertIn(
                "| `:detekt-rules` | auxiliary production (outside app graph) |",
                generated["report.md"],
            )
            self.assertIn("com.singularity.todo.feature.pro", generated["package-fan.tsv"])
            self.assertNotIn("com.example", generated["package-fan.tsv"])
            self.assertGreaterEqual(counts["auxiliary_roots"], 1)

    def test_check_verifies_pinned_revision_inputs_and_strict_write(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.git(root, "init", "-q")
            self.git(root, "config", "user.email", "test@example.com")
            self.git(root, "config", "user.name", "Test")
            self.prepare(root, mapped=(":a",), excluded=())
            source = root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt"
            self.write(source, "package com.singularity.todo.core.sync\nclass A\n")
            self.git(root, "add", ".")
            self.git(root, "commit", "-qm", "fixture")
            script = Path(graph.__file__).resolve()

            write = self.run_script(script, root, "--write", "--commit", "HEAD")
            check = self.run_script(script, root, "--check")
            loader_input = root / "scripts/src/source_roots.py"
            self.write(loader_input, "# changed loader input\n")
            stale = self.run_script(script, root, "--check")
            self.write(loader_input, "# fixture loader marker\n")
            self.write(source, "package com.singularity.todo.core.sync\nclass AChanged\n")
            dirty_write = self.run_script(script, root, "--write", "--commit", "HEAD")
            self.write(source, "package com.singularity.todo.core.sync\nclass A\n")
            untracked = source.parent / "Untracked.kt"
            self.write(
                untracked,
                "package com.singularity.todo.core.sync\nclass Untracked\n",
            )
            untracked_write = self.run_script(script, root, "--write", "--commit", "HEAD")

            self.assertEqual(0, write.returncode, write.stderr)
            self.assertEqual(0, check.returncode, check.stderr)
            self.assertEqual(1, stale.returncode)
            self.assertIn("stale", stale.stderr)
            self.assertEqual(1, dirty_write.returncode)
            self.assertIn("clean tracked worktree", dirty_write.stderr)
            self.assertEqual(1, untracked_write.returncode)
            self.assertIn("untracked dependency-inventory inputs", untracked_write.stderr)
            self.assertIn("Untracked.kt", untracked_write.stderr)

    def test_strongly_connected_reports_only_real_cycles(self):
        groups = graph.strongly_connected(
            ["a", "b", "c"],
            {"a": {"b"}, "b": {"a"}, "c": set()},
        )

        self.assertEqual([["a", "b"]], groups)

    def prepare(self, root, mapped, excluded, auxiliary=()):
        self.write(
            root / "config/source-roots.tsv",
            "".join(f"{module}\tcommonMain\t{module[1:]}/src/commonMain\t-\n" for module in mapped),
        )
        self.write(
            root / "config/source-roots-excluded.tsv",
            "".join(f"{module}\tnot mapped by decision\tfixture\n" for module in excluded)
            or "# none\n",
        )
        self.prepare_required_inputs(root, auxiliary)

    def prepare_required_inputs(self, root, auxiliary=()):
        self.write(root / "scripts/src/source_roots.py", "# fixture loader marker\n")
        self.write(root / "config/source-roots-compilations.tsv", "# fixture\n")
        self.write(
            root / graph.MANUAL_ANALYSIS,
            "Manual ownership, runtime and generated-relation fixture.\n",
        )
        rows = [":pro\tpro\tmain\tyes\tpro/src/main/kotlin"]
        rows.extend(
            f"{module}\t{module[1:]}\tmain\tyes\t{module[1:]}/src/main/kotlin"
            for module in auxiliary
        )
        self.write(self.model_path(root), "\n".join(rows) + "\n")
        (root / "pro/src/main/kotlin").mkdir(parents=True, exist_ok=True)
        for module in auxiliary:
            (root / module[1:] / "src/main/kotlin").mkdir(parents=True, exist_ok=True)

    def render(self, root):
        return graph.render(root, "a" * 40, self.model_path(root))

    @staticmethod
    def model_path(root):
        return root / graph.DEFAULT_GRADLE_MODEL

    @staticmethod
    def run_script(script, root, *arguments):
        return subprocess.run(
            [sys.executable, str(script), "--root", str(root), *arguments],
            capture_output=True,
            text=True,
            check=False,
        )

    @staticmethod
    def git(root, *arguments):
        subprocess.run(["git", *arguments], cwd=root, check=True, capture_output=True, text=True)

    @staticmethod
    def write(path, text):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
