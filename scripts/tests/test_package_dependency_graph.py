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
            self.write_inventory(root, mapped=(":a", ":b"), excluded=(":empty",))
            self.write(
                root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\n"
                "import com.singularity.todo.feature.tasks.domain.model.*\n",
            )
            self.write(
                root / "b/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt",
                "package com.singularity.todo.feature.tasks.domain.model\nclass Task\n",
            )
            self.write(
                root / "a/build.gradle.kts",
                'dependencies { implementation(project(":b")) }\n',
            )
            self.write(
                root / "empty/build.gradle.kts",
                'dependencies { detektPlugins(project(":a")) }\n',
            )

            generated, counts = graph.render(root, "a" * 40)

            self.assertEqual(2, counts["modules_with_kotlin"])
            self.assertEqual(3, counts["inventory_modules"])
            self.assertEqual(2, counts["gradle_declarations"])
            self.assertIn("| `:empty` | no production code |", generated["report.md"])
            self.assertIn(
                "com.singularity.todo.core.sync\tcom.singularity.todo.feature.tasks.domain.model\t1\t0\t1",
                generated["package-graph.tsv"],
            )
            self.assertIn(":a\t:b\timplementation\tmain-compile\ta/build.gradle.kts", generated["gradle-project-dependencies.tsv"])
            self.assertIn(":empty\t:a\tdetektPlugins\ttooling\tempty/build.gradle.kts", generated["gradle-project-dependencies.tsv"])
            self.assertIn("## 2. Kotlin package graph", generated["report.md"])
            self.assertIn("## 3. Declared Gradle project dependencies", generated["report.md"])

    def test_parser_handles_wildcards_aliases_nested_types_and_qualified_references(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.write_inventory(root, mapped=(":a", ":tasks", ":projects"), excluded=())
            self.write(
                root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\n"
                "import com.singularity.todo.feature.tasks.domain.model.*\n"
                "import com.singularity.todo.feature.tasks.domain.model.Task as ProjectTask\n"
                "import com.singularity.todo.feature.tasks.domain.model.Container.Nested\n"
                "val project = com.singularity.todo.feature.projects.domain.Project\n",
            )
            self.write(
                root / "tasks/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt",
                "package com.singularity.todo.feature.tasks.domain.model\nclass Task\n",
            )
            self.write(
                root / "projects/src/commonMain/kotlin/com/singularity/todo/feature/projects/domain/Project.kt",
                "package com.singularity.todo.feature.projects.domain\nclass Project\n",
            )

            inventory, files = graph.scan(root)
            packages = {file.package for file in files}
            edges, unresolved = graph.package_edges(files, packages)

            self.assertEqual(3, len(inventory.roots))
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

    def test_unresolved_project_imports_are_reported_without_becoming_edges(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.write_inventory(root, mapped=(":a",), excluded=())
            self.write(
                root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\n"
                "import com.singularity.todo.feature.missing.Missing\n",
            )

            generated, counts = graph.render(root, "a" * 40)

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
            self.write(
                root / "config/source-roots.tsv",
                ":a\tcommonMain\ta/src/commonMain\t-\n",
            )
            self.write(root / "config/source-roots-excluded.tsv", "# none\n")

            with self.assertRaisesRegex(graph.source_roots.InventoryError, "does not exist"):
                graph.scan(root)

    def test_candidate_rows_carry_source_set_and_platform_constraints(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.write(
                root / "config/source-roots.tsv",
                ":shared\tcommonMain\tshared/src/commonMain\t-\n"
                ":shared\tandroidMain\tshared/src/androidMain\t-\n",
            )
            self.write(root / "config/source-roots-excluded.tsv", "# none\n")
            self.write(
                root / "shared/src/androidMain/kotlin/com/singularity/todo/core/sync/A.kt",
                "package com.singularity.todo.core.sync\n"
                "import com.singularity.todo.feature.tasks.domain.model.Task\n",
            )
            self.write(
                root / "shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/domain/model/Task.kt",
                "package com.singularity.todo.feature.tasks.domain.model\nclass Task\n",
            )

            generated, _ = graph.render(root, "a" * 40)

            self.assertIn(
                "core-to-feature\tcore.sync\tfeature.tasks\t1\t0\t1\t1\t1\t"
                ":shared\tandroidMain\tandroid\t:shared\tcommonMain\tcommon",
                generated["package-cut-candidates.tsv"],
            )

    def test_check_verifies_pinned_revision_and_source_input_digest(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            self.git(root, "init", "-q")
            self.git(root, "config", "user.email", "test@example.com")
            self.git(root, "config", "user.name", "Test")
            self.write_inventory(root, mapped=(":a",), excluded=())
            source = root / "a/src/commonMain/kotlin/com/singularity/todo/core/sync/A.kt"
            self.write(source, "package com.singularity.todo.core.sync\nclass A\n")
            self.git(root, "add", ".")
            self.git(root, "commit", "-qm", "fixture")
            script = Path(graph.__file__).resolve()

            write = subprocess.run(
                [sys.executable, str(script), "--root", str(root), "--write", "--commit", "HEAD"],
                capture_output=True,
                text=True,
                check=False,
            )
            check = subprocess.run(
                [sys.executable, str(script), "--root", str(root), "--check"],
                capture_output=True,
                text=True,
                check=False,
            )
            self.write(source, "package com.singularity.todo.core.sync\nclass AChanged\n")
            stale = subprocess.run(
                [sys.executable, str(script), "--root", str(root), "--check"],
                capture_output=True,
                text=True,
                check=False,
            )

            self.assertEqual(0, write.returncode, write.stderr)
            self.assertEqual(0, check.returncode, check.stderr)
            self.assertEqual(1, stale.returncode)
            self.assertIn("stale", stale.stderr)

    def test_strongly_connected_reports_only_real_cycles(self):
        groups = graph.strongly_connected(
            ["a", "b", "c"],
            {"a": {"b"}, "b": {"a"}, "c": set()},
        )

        self.assertEqual([["a", "b"]], groups)

    def write_inventory(self, root, mapped, excluded):
        self.write(
            root / "config/source-roots.tsv",
            "".join(f"{module}\tcommonMain\t{module[1:]}/src/commonMain\t-\n" for module in mapped),
        )
        self.write(
            root / "config/source-roots-excluded.tsv",
            "".join(f"{module}\tno production code\tfixture\n" for module in excluded)
            or "# none\n",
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
