#!/usr/bin/env python3
"""Generate the package and declared-Gradle dependency inventory for #3505.

The tool is an investigation aid, not an architecture gate. It reads the
affected-test source-root inventory plus the production roots Gradle reports,
resolves Kotlin imports and conservative fully-qualified references, and keeps
the package graph and declared Gradle dependencies in separate projections.

The Kotlin scan is lexical. It does not resolve Koin runtime bindings, KSP/Room
generated code, reflection, annotations, string-based lookup, or every possible
Kotlin syntax.

Usage:
    ./gw :writeSourceRootsModel -PwithPro=true
    python3 scripts/package-dependency-graph.py --write --commit HEAD
    python3 scripts/package-dependency-graph.py --check
"""

from __future__ import annotations

import argparse
import hashlib
import pathlib
import re
import subprocess
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass

_scripts_src = str(pathlib.Path(__file__).resolve().parent / "src")
if _scripts_src not in sys.path:
    sys.path.insert(0, _scripts_src)

import source_roots  # noqa: E402

ROOT_PACKAGE = "com.singularity.todo"
DEFAULT_OUT = "build-investigation/dependency-graph"
DEFAULT_GRADLE_MODEL = "build/source-roots/model.tsv"
MANUAL_ANALYSIS = "build-investigation/dependency-graph/analysis.md"
CONDITIONAL_APP_MODULES = frozenset({":pro"})
PACKAGE_RE = re.compile(
    r"(?m)^[ \t]*package[ \t]+([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)",
)
IMPORT_RE = re.compile(
    r"(?m)^[ \t]*import[ \t]+(?P<path>[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)"
    r"(?:\.\*)?(?:[ \t]+as[ \t]+\w+)?[ \t]*(?://.*)?$",
)
QUALIFIED_USAGE_RE = re.compile(rf"(?<![\w.]){re.escape(ROOT_PACKAGE)}(?:\.\w+)+")
GRADLE_PROJECT_DEPENDENCY = re.compile(
    r"(?P<configuration>[A-Za-z_]\w*)\s*\(\s*project\(\s*\"(?P<target>:[^\"]+)\"\s*\)\s*\)",
)
BLOCK_COMMENT_RE = re.compile(r"/\*.*?\*/", re.DOTALL)
LINE_COMMENT_RE = re.compile(r"//[^\n]*")
SOURCE_COMMIT_RE = re.compile(r"Generated from source commit: `([0-9a-f]{40})`")
INPUT_FILES = (
    "config/source-roots.tsv",
    "config/source-roots-excluded.tsv",
    "config/source-roots-compilations.tsv",
    "scripts/src/source_roots.py",
    MANUAL_ANALYSIS,
)


@dataclass(frozen=True)
class KotlinFile:
    path: str
    module: str
    source_set: str
    package: str
    imports: tuple[str, ...]
    qualified_usages: tuple[str, ...]


@dataclass(frozen=True)
class BuildSourceRoot:
    module: str
    source_set: str
    path: str
    category: str


@dataclass(frozen=True)
class ScanResult:
    inventory: source_roots.Inventory
    files: tuple[KotlinFile, ...]
    analyzed_roots: tuple[BuildSourceRoot, ...]
    auxiliary_roots: tuple[BuildSourceRoot, ...]
    gradle_model_path: str


@dataclass(frozen=True)
class UnresolvedImport:
    path: str
    source_package: str
    imported_fqn: str


@dataclass(frozen=True)
class GradleDeclaration:
    source: str
    target: str
    configuration: str
    declaration_class: str
    build_file: str


@dataclass(frozen=True)
class EdgeStats:
    imports: int
    qualified_usages: int
    file_paths: tuple[str, ...]

    @property
    def files(self) -> int:
        return len(self.file_paths)


@dataclass(frozen=True)
class PackageCut:
    kind: str
    source_cluster: str
    target_cluster: str
    imports: int
    qualified_usages: int
    files: int
    source_packages: int
    target_packages: int
    source_modules: str
    source_sets: str
    source_platforms: str
    target_package_modules: str
    target_package_source_sets: str
    target_package_platforms: str

    @property
    def references(self) -> int:
        return self.imports + self.qualified_usages


def git_commit(root: pathlib.Path, override: str | None) -> str:
    """A full commit SHA the generated graph describes."""
    requested = override or "HEAD"
    result = subprocess.run(
        ["git", "rev-parse", "--verify", f"{requested}^{{commit}}"],
        cwd=root,
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        raise ValueError(f"source revision is not a commit: {requested}")
    return result.stdout.strip()


def require_ancestor(root: pathlib.Path, revision: str) -> None:
    """Refuse a report pinned to a revision HEAD does not contain."""
    result = subprocess.run(
        ["git", "merge-base", "--is-ancestor", revision, "HEAD"],
        cwd=root,
        capture_output=True,
        text=True,
    )
    if result.returncode == 1:
        raise ValueError(
            f"the graph is pinned to {revision}, which is not an ancestor of HEAD; regenerate it",
        )
    if result.returncode != 0:
        raise ValueError(result.stderr.strip() or f"could not compare {revision} with HEAD")


def require_clean_tracked_tree(root: pathlib.Path) -> None:
    """`--write` must describe a real commit, not an edited working tree."""
    result = subprocess.run(
        ["git", "status", "--porcelain", "--untracked-files=no"],
        cwd=root,
        capture_output=True,
        text=True,
        check=True,
    )
    if result.stdout.strip():
        raise ValueError(
            "--write requires a clean tracked worktree: commit the source changes first",
        )


def require_head(root: pathlib.Path, revision: str) -> None:
    """The pinned revision of a fresh report is the checked-out commit."""
    head = git_commit(root, None)
    if revision != head:
        raise ValueError(
            f"--write pins HEAD, got {revision}; pass --commit {head} or check out that revision",
        )


def require_no_untracked_inputs(root: pathlib.Path, scanned: ScanResult) -> None:
    """Untracked source inputs make a report describe something outside HEAD."""
    result = subprocess.run(
        ["git", "ls-files", "--others", "--exclude-standard", "-z"],
        cwd=root,
        capture_output=True,
        text=True,
        check=True,
    )
    untracked = {path for path in result.stdout.split("\0") if path}
    inputs = set(source_input_paths(root, scanned))
    offending = sorted(untracked & inputs)
    if offending:
        joined = "\n".join(f"  {path}" for path in offending)
        raise ValueError(
            "--write refuses untracked dependency-inventory inputs; commit them first:\n" + joined,
        )


def package_cluster(package: str) -> str | None:
    """`core.sync`, `feature.tasks`, `test.fakes`, or None outside that tree."""
    if not package.startswith(f"{ROOT_PACKAGE}."):
        return None
    parts = package.removeprefix(f"{ROOT_PACKAGE}.").split(".")
    if len(parts) >= 2 and parts[0] in {"core", "feature", "test"}:
        return f"{parts[0]}.{parts[1]}"
    return None


def feature_name(package: str) -> str | None:
    """The feature segment of `com.singularity.todo.feature.<name>...`."""
    parts = package.split(".")
    if len(parts) > 4 and parts[:4] == ["com", "singularity", "todo", "feature"]:
        return parts[4]
    return None


def strip_comments_and_strings(text: str) -> str:
    """Blank comments and string/char literals while preserving line breaks.

    This is deliberately a small lexical sanitizer, not a Kotlin parser. It
    keeps qualified FQNs found in executable code and excludes the same text
    inside documentation or string lookup values.
    """
    output: list[str] = []
    index = 0
    length = len(text)
    while index < length:
        if text.startswith("//", index):
            newline = text.find("\n", index + 2)
            if newline == -1:
                break
            output.append("\n")
            index = newline + 1
            continue
        if text.startswith("/*", index):
            depth = 1
            index += 2
            while index < length and depth:
                if text.startswith("/*", index):
                    depth += 1
                    index += 2
                elif text.startswith("*/", index):
                    depth -= 1
                    index += 2
                else:
                    if text[index] == "\n":
                        output.append("\n")
                    index += 1
            continue
        if text.startswith('"""', index):
            index += 3
            while index < length and not text.startswith('"""', index):
                if text[index] == "\n":
                    output.append("\n")
                index += 1
            index = min(index + 3, length)
            continue
        if text[index] in {'"', "'"}:
            quote = text[index]
            index += 1
            while index < length:
                character = text[index]
                if character == "\\" and index + 1 < length:
                    index += 2
                    continue
                if character == quote:
                    index += 1
                    break
                if character == "\n":
                    output.append("\n")
                    index += 1
                    break
                index += 1
            continue
        output.append(text[index])
        index += 1
    return "".join(output)


def gradle_model_roots(
    root: pathlib.Path,
    model_path: pathlib.Path,
    inventory: source_roots.Inventory,
) -> tuple[list[BuildSourceRoot], list[BuildSourceRoot]]:
    """Read production roots from the existing Gradle source-set model.

    Selector roots stay owned by `source-roots.tsv`. This parser adds the
    conditional app module (`:pro`) and explicitly lists auxiliary production
    modules instead of treating an exclusion from the selector as absence.
    """
    if not model_path.is_file():
        raise ValueError(
            f"Gradle source-root model is missing: {model_path.relative_to(root)}; "
            "run ./gw :writeSourceRootsModel -PwithPro=true",
        )
    selector_modules = {source_root.module for source_root in inventory.roots}
    analyzed: list[BuildSourceRoot] = []
    auxiliary: list[BuildSourceRoot] = []
    seen: set[tuple[str, str, str]] = set()
    for raw in model_path.read_text(encoding="utf-8").splitlines():
        if not raw.strip() or raw.startswith("#"):
            continue
        fields = raw.split("\t")
        if len(fields) != 5:
            raise ValueError(f"broken Gradle source-root model row: {raw}")
        module, _directory, source_set, production, directories = (
            field.strip() for field in fields
        )
        if production != "yes" or directories == "-":
            continue
        category = (
            "selector"
            if module in selector_modules
            else "conditional"
            if module in CONDITIONAL_APP_MODULES
            else "auxiliary"
        )
        if category == "selector":
            continue
        for directory in (part.strip() for part in directories.split(",")):
            if not directory or not (root / directory).is_dir():
                continue
            key = (module, source_set, directory)
            if key in seen:
                continue
            seen.add(key)
            row = BuildSourceRoot(module, source_set, directory, category)
            (analyzed if category == "conditional" else auxiliary).append(row)
    conditional_modules = {row.module for row in analyzed}
    missing = sorted(CONDITIONAL_APP_MODULES - conditional_modules)
    if missing:
        raise ValueError(
            "Gradle source-root model does not include conditional app module(s): "
            + ", ".join(missing)
            + "; run ./gw :writeSourceRootsModel -PwithPro=true",
        )
    return analyzed, auxiliary


def scan(root: pathlib.Path, model_path: pathlib.Path) -> ScanResult:
    """Read source roots from the selector inventory and the Gradle model."""
    inventory = source_roots.load(root)
    conditional_roots, auxiliary_roots = gradle_model_roots(root, model_path, inventory)
    analyzed_roots = [
        BuildSourceRoot(root.module, root.source_set, root.path, "selector")
        for root in inventory.roots
    ] + conditional_roots
    files: list[KotlinFile] = []
    package_problems: list[str] = []
    seen_files: set[str] = set()
    for source_root in analyzed_roots:
        source_dir = root / source_root.path
        for path in sorted(source_dir.rglob("*.kt")):
            relative = path.relative_to(root).as_posix()
            if relative in seen_files:
                continue
            seen_files.add(relative)
            text = path.read_text(encoding="utf-8")
            executable = strip_comments_and_strings(text)
            package_match = PACKAGE_RE.search(executable)
            if package_match is None:
                package_problems.append(relative)
                continue
            without_imports = IMPORT_RE.sub("", executable)
            without_declarations = PACKAGE_RE.sub("", without_imports)
            files.append(
                KotlinFile(
                    path=relative,
                    module=source_root.module,
                    source_set=source_root.source_set,
                    package=package_match.group(1),
                    imports=tuple(match.group("path") for match in IMPORT_RE.finditer(executable)),
                    qualified_usages=tuple(
                        match.group(0)
                        for match in QUALIFIED_USAGE_RE.finditer(without_declarations)
                    ),
                ),
            )
    if package_problems:
        joined = "\n".join(f"  {path}" for path in package_problems)
        raise ValueError(f"Kotlin production files without a package declaration:\n{joined}")
    return ScanResult(
        inventory=inventory,
        files=tuple(files),
        analyzed_roots=tuple(analyzed_roots),
        auxiliary_roots=tuple(auxiliary_roots),
        gradle_model_path=model_path.relative_to(root).as_posix(),
    )


def resolve(reference: str, packages: set[str]) -> str | None:
    """The longest declared package prefix of an imported/reference FQN."""
    parts = reference.split(".")
    for end in range(len(parts), 0, -1):
        candidate = ".".join(parts[:end])
        if candidate in packages:
            return candidate
    return None


def package_edges(
    files: list[KotlinFile],
    packages: set[str],
) -> tuple[dict[tuple[str, str], EdgeStats], list[UnresolvedImport]]:
    """Aggregate package references and name unresolved project imports."""
    import_counts: Counter[tuple[str, str]] = Counter()
    qualified_counts: Counter[tuple[str, str]] = Counter()
    sources: dict[tuple[str, str], set[str]] = defaultdict(set)
    unresolved: list[UnresolvedImport] = []
    for file in files:
        for imported_fqn in file.imports:
            target = resolve(imported_fqn, packages)
            if target is None:
                if imported_fqn.startswith(f"{ROOT_PACKAGE}."):
                    unresolved.append(UnresolvedImport(file.path, file.package, imported_fqn))
                continue
            if target != file.package:
                edge = (file.package, target)
                import_counts[edge] += 1
                sources[edge].add(file.path)
        for reference in file.qualified_usages:
            target = resolve(reference, packages)
            if target is None or target == file.package:
                continue
            edge = (file.package, target)
            qualified_counts[edge] += 1
            sources[edge].add(file.path)
    edges = {
        edge: EdgeStats(
            imports=import_counts[edge],
            qualified_usages=qualified_counts[edge],
            file_paths=tuple(sorted(sources[edge])),
        )
        for edge in sorted(set(import_counts) | set(qualified_counts))
    }
    return edges, sorted(unresolved, key=lambda row: (row.path, row.imported_fqn))


def strongly_connected(nodes: list[str], adjacency: dict[str, set[str]]) -> list[list[str]]:
    """Tarjan SCCs with two or more members, deterministic order."""
    index = 0
    indices: dict[str, int] = {}
    low: dict[str, int] = {}
    stack: list[str] = []
    on_stack: set[str] = set()
    groups: list[list[str]] = []

    def visit(node: str) -> None:
        nonlocal index
        indices[node] = index
        low[node] = index
        index += 1
        stack.append(node)
        on_stack.add(node)
        for target in sorted(adjacency.get(node, set())):
            if target not in indices:
                visit(target)
                low[node] = min(low[node], low[target])
            elif target in on_stack:
                low[node] = min(low[node], indices[target])
        if low[node] == indices[node]:
            group: list[str] = []
            while True:
                member = stack.pop()
                on_stack.remove(member)
                group.append(member)
                if member == node:
                    break
            if len(group) > 1:
                groups.append(sorted(group))

    for node in sorted(nodes):
        if node not in indices:
            visit(node)
    return sorted(groups, key=lambda group: (-len(group), group))


def platform_constraints(module: str, source_set: str) -> str:
    """A coarse KMP/JVM/Android constraint label for a candidate edge."""
    lowered = source_set.lower()
    platforms: set[str] = set()
    if "common" in lowered:
        platforms.add("common")
    if "android" in lowered:
        platforms.add("android")
    if "jvm" in lowered:
        platforms.add("jvm")
    if not platforms:
        if module in {":androidApp", ":pro"}:
            platforms.add("android")
        elif module in {":desktopApp", ":mcp-server", ":adr-cli", ":import-cli"}:
            platforms.add("jvm")
    return ",".join(sorted(platforms)) or "unknown"


def cut_candidates(
    files: list[KotlinFile],
    edges: dict[tuple[str, str], EdgeStats],
) -> list[PackageCut]:
    """Package-level core-to-feature and cross-feature reference candidates."""
    files_by_package: dict[str, list[KotlinFile]] = defaultdict(list)
    for file in files:
        files_by_package[file.package].append(file)

    grouped: dict[tuple[str, str, str], list[tuple[str, str]]] = defaultdict(list)
    for source, target in edges:
        source_cluster = package_cluster(source)
        target_cluster = package_cluster(target)
        if source_cluster is None or target_cluster is None:
            continue
        kind: str | None = None
        if source_cluster.startswith("core.") and target_cluster.startswith("feature."):
            kind = "core-to-feature"
        elif (
            source_cluster.startswith("feature.")
            and target_cluster.startswith("feature.")
            and feature_name(source) != feature_name(target)
        ):
            kind = "feature-to-feature"
        if kind is not None:
            grouped[(kind, source_cluster, target_cluster)].append((source, target))

    rows: list[PackageCut] = []
    for (kind, source_cluster, target_cluster), cut_edges in grouped.items():
        source_packages = {source for source, _ in cut_edges}
        target_packages = {target for _, target in cut_edges}
        source_file_paths = {path for edge in cut_edges for path in edges[edge].file_paths}
        source_files = [file for file in files if file.path in source_file_paths]
        target_files = [file for package in target_packages for file in files_by_package[package]]
        rows.append(
            PackageCut(
                kind=kind,
                source_cluster=source_cluster,
                target_cluster=target_cluster,
                imports=sum(edges[edge].imports for edge in cut_edges),
                qualified_usages=sum(edges[edge].qualified_usages for edge in cut_edges),
                files=len({file.path for file in source_files}),
                source_packages=len(source_packages),
                target_packages=len(target_packages),
                source_modules=",".join(sorted({file.module for file in source_files})),
                source_sets=",".join(sorted({file.source_set for file in source_files})),
                source_platforms=",".join(
                    sorted(
                        {
                            platform_constraints(file.module, file.source_set)
                            for file in source_files
                        },
                    ),
                ),
                target_package_modules=",".join(sorted({file.module for file in target_files})),
                target_package_source_sets=",".join(
                    sorted({file.source_set for file in target_files}),
                ),
                target_package_platforms=",".join(
                    sorted(
                        {
                            platform_constraints(file.module, file.source_set)
                            for file in target_files
                        },
                    ),
                ),
            ),
        )
    return sorted(
        rows,
        key=lambda row: (row.kind, -row.references, row.source_cluster, row.target_cluster),
    )


def configuration_class(configuration: str) -> str:
    """A text class for a declaration; never a resolved production verdict."""
    lowered = configuration.lower()
    if lowered in {"api", "implementation", "compileonly", "runtimeonly", "compileonlyapi"}:
        return "main-compile"
    if "test" in lowered:
        return "test"
    if "detekt" in lowered or "lint" in lowered:
        return "tooling"
    if "ksp" in lowered or "annotationprocessor" in lowered:
        return "codegen"
    return "other"


def inventoried_modules(inventory: source_roots.Inventory) -> dict[str, str]:
    """Every module the existing inventory names, mapped or excluded."""
    rows = {root.module: "mapped" for root in inventory.roots}
    rows.update({exclusion.module: exclusion.category for exclusion in inventory.excluded})
    return rows


def module_statuses(scanned: ScanResult) -> dict[str, str]:
    """Inventory modules plus roots Gradle reports outside the selector."""
    rows = inventoried_modules(scanned.inventory)
    for root in scanned.analyzed_roots:
        if root.category == "conditional":
            rows[root.module] = "conditional app production (-PwithPro=true)"
    for root in scanned.auxiliary_roots:
        rows[root.module] = "auxiliary production (outside app graph)"
    return rows


def gradle_declarations(
    root: pathlib.Path,
    modules: dict[str, str],
) -> list[GradleDeclaration]:
    """Project declarations in every inventoried module, including empty ones."""
    declarations: dict[tuple[str, str, str, str], set[str]] = defaultdict(set)
    for module in sorted(modules):
        build_file = root / source_roots.module_dir(module) / "build.gradle.kts"
        if not build_file.is_file():
            continue
        relative = build_file.relative_to(root).as_posix()
        text = build_file.read_text(encoding="utf-8")
        text = BLOCK_COMMENT_RE.sub("", text)
        text = LINE_COMMENT_RE.sub("", text)
        for match in GRADLE_PROJECT_DEPENDENCY.finditer(text):
            configuration = match.group("configuration")
            declarations[
                (
                    module,
                    match.group("target"),
                    configuration,
                    configuration_class(configuration),
                )
            ].add(relative)
    return [
        GradleDeclaration(source, target, configuration, kind, ",".join(sorted(paths)))
        for (source, target, configuration, kind), paths in sorted(declarations.items())
    ]


def source_input_paths(root: pathlib.Path, scanned: ScanResult) -> list[str]:
    """Every input whose bytes decide the generated inventory."""
    missing = [path for path in INPUT_FILES if not (root / path).is_file()]
    if missing:
        raise ValueError("missing dependency-inventory input(s): " + ", ".join(missing))
    paths = set(INPUT_FILES)
    paths.add(scanned.gradle_model_path)
    generator = pathlib.Path(__file__).resolve()
    try:
        paths.add(generator.relative_to(root).as_posix())
    except ValueError:
        pass
    paths.update(file.path for file in scanned.files)
    for module in module_statuses(scanned):
        build_file = root / source_roots.module_dir(module) / "build.gradle.kts"
        if build_file.is_file():
            paths.add(build_file.relative_to(root).as_posix())
    return sorted(paths)


def source_input_digest(root: pathlib.Path, scanned: ScanResult) -> str:
    """A stable sha256 digest over the files the generated inventory reads."""
    digest = hashlib.sha256()
    for relative in source_input_paths(root, scanned):
        digest.update(relative.encode("utf-8"))
        digest.update(b"\0")
        digest.update((root / relative).read_bytes())
        digest.update(b"\0")
    return digest.hexdigest()


def render(
    root: pathlib.Path,
    commit: str,
    model_path: pathlib.Path,
) -> tuple[dict[str, str], dict[str, int | str]]:
    """Render every generated file and the headline metrics."""
    scanned = scan(root, model_path)
    files = list(scanned.files)
    packages = {file.package for file in files}
    edges, unresolved = package_edges(files, packages)
    adjacency: dict[str, set[str]] = defaultdict(set)
    for source, target in edges:
        adjacency[source].add(target)
    package_sccs = strongly_connected(sorted(packages), adjacency)

    cluster_imports: Counter[tuple[str, str]] = Counter()
    cluster_qualified: Counter[tuple[str, str]] = Counter()
    for (source, target), stats in edges.items():
        source_cluster = package_cluster(source)
        target_cluster = package_cluster(target)
        if source_cluster and target_cluster and source_cluster != target_cluster:
            cluster_imports[(source_cluster, target_cluster)] += stats.imports
            cluster_qualified[(source_cluster, target_cluster)] += stats.qualified_usages
    cluster_adjacency: dict[str, set[str]] = defaultdict(set)
    for source, target in set(cluster_imports) | set(cluster_qualified):
        cluster_adjacency[source].add(target)
    cluster_sccs = strongly_connected(
        sorted({item for edge in cluster_adjacency for item in edge}),
        cluster_adjacency,
    )

    cuts = cut_candidates(files, edges)
    modules = module_statuses(scanned)
    declarations = gradle_declarations(root, modules)
    files_per_module = Counter(file.module for file in files)
    roots_by_module: dict[str, list[BuildSourceRoot]] = defaultdict(list)
    for source_root in scanned.analyzed_roots:
        roots_by_module[source_root.module].append(source_root)

    in_degree = Counter()
    out_degree = Counter()
    for source, target in edges:
        out_degree[source] += 1
        in_degree[target] += 1
    files_per_package = Counter(file.package for file in files)
    top_packages = sorted(packages, key=lambda package: (-in_degree[package], package))[:15]

    import_statements = sum(len(file.imports) for file in files)
    internal_imports = sum(
        imported.startswith(f"{ROOT_PACKAGE}.") for file in files for imported in file.imports
    )
    qualified_references = sum(len(file.qualified_usages) for file in files)
    core_refs = sum(row.references for row in cuts if row.kind == "core-to-feature")
    cross_feature_refs = sum(row.references for row in cuts if row.kind == "feature-to-feature")
    declaration_classes = Counter(row.declaration_class for row in declarations)
    input_digest = source_input_digest(root, scanned)
    analysis = (root / MANUAL_ANALYSIS).read_text(encoding="utf-8").strip()
    counts: dict[str, int | str] = {
        "source_commit": commit,
        "input_digest": input_digest,
        "source_roots": len(scanned.analyzed_roots),
        "auxiliary_roots": len(scanned.auxiliary_roots),
        "inventory_modules": len(modules),
        "modules_with_kotlin": len({file.module for file in files}),
        "conditional_modules": len(
            {root.module for root in scanned.analyzed_roots if root.category == "conditional"},
        ),
        "kotlin_files": len(files),
        "packages": len(packages),
        "import_statements": import_statements,
        "internal_import_statements": internal_imports,
        "qualified_internal_references": qualified_references,
        "unresolved_internal_imports": len(unresolved),
        "package_edges": len(edges),
        "package_sccs": len(package_sccs),
        "largest_package_scc": len(package_sccs[0]) if package_sccs else 0,
        "cluster_sccs": len(cluster_sccs),
        "largest_cluster_scc": len(cluster_sccs[0]) if cluster_sccs else 0,
        "core_to_feature_references": core_refs,
        "feature_to_feature_references": cross_feature_refs,
        "gradle_declarations": len(declarations),
        "gradle_main_declarations": declaration_classes["main-compile"],
        "gradle_test_declarations": declaration_classes["test"],
        "gradle_tooling_declarations": declaration_classes["tooling"],
    }

    package_rows = [
        f"{source}\t{target}\t{stats.imports}\t{stats.qualified_usages}\t{stats.files}"
        for (source, target), stats in sorted(edges.items())
    ]
    cut_rows = [
        f"{row.kind}\t{row.source_cluster}\t{row.target_cluster}\t{row.imports}\t"
        f"{row.qualified_usages}\t{row.files}\t{row.source_packages}\t"
        f"{row.target_packages}\t{row.source_modules}\t{row.source_sets}\t"
        f"{row.source_platforms}\t{row.target_package_modules}\t"
        f"{row.target_package_source_sets}\t{row.target_package_platforms}"
        for row in cuts
    ]
    gradle_rows = [
        f"{row.source}\t{row.target}\t{row.configuration}\t"
        f"{row.declaration_class}\t{row.build_file}"
        for row in declarations
    ]
    unresolved_rows = [
        f"{row.path}\t{row.source_package}\t{row.imported_fqn}" for row in unresolved
    ]
    scc_rows = [f"package\t{len(group)}\t{' '.join(group)}" for group in package_sccs] + [
        f"cluster\t{len(group)}\t{' '.join(group)}" for group in cluster_sccs
    ]

    report_cuts = [row for row in cuts if row.kind == "core-to-feature"][:12] + [
        row for row in cuts if row.kind == "feature-to-feature"
    ][:12]
    report: list[str] = [
        "# Dependency inventory",
        "",
        f"Generated from source commit: `{commit}`",
        f"Source input digest: `sha256:{input_digest}`",
        "",
        "Regenerate with `./gw :writeSourceRootsModel -PwithPro=true`, then",
        "`python3 scripts/package-dependency-graph.py --write --commit HEAD`; verify with `--check`.",
        "",
        "## Scope and limits",
        "",
        "This is an investigation inventory for #3505, not an architecture gate. It keeps three",
        "different projections separate: the module/source-root inventory, the package references",
        "inside Kotlin sources, and the project dependencies declared in `build.gradle.kts` files.",
        "",
        "The Kotlin scan is lexical. It resolves imports and conservative fully-qualified token",
        "references to declared packages; wildcard imports, aliases and nested type names are",
        "accepted by that resolver. Comments and string/char literals are removed before the",
        "qualified-reference scan. It cannot see Koin runtime bindings, KSP/Room generated code,",
        "reflection, annotations or string-based lookup. The separate manual analysis below names",
        "those non-import relations. The Gradle table records declarations, not resolved",
        "configurations. In particular, `main-compile` is a text class of the configuration name,",
        "not proof that the dependency is on a production classpath.",
        "",
        "## 1. Module and source-root inventory",
        "",
        f"The module list combines `config/source-roots.tsv`, its exclusion file, and the Gradle",
        f"source-set model at `{scanned.gradle_model_path}`. The model was requested with",
        "`-PwithPro=true`, so the conditional `:pro` variant is present. Modules with no Kotlin",
        "file still appear here.",
        "",
        "| module | inventory status | source sets | roots | Kotlin files |",
        "|---|---|---|---:|---:|",
        *(
            f"| `{module}` | {status} | "
            f"{', '.join(sorted({root.source_set for root in roots_by_module[module]})) or '-'} | "
            f"{len(roots_by_module[module])} | {files_per_module[module]} |"
            for module, status in sorted(modules.items())
        ),
        "",
        "| module | source set | root category | root | Kotlin files |",
        "|---|---|---|---|---:|",
        *(
            f"| `{root.module}` | `{root.source_set}` | `{root.category}` | `{root.path}` | "
            f"{sum(1 for file in files if file.module == root.module and file.source_set == root.source_set)} |"
            for root in sorted(
                scanned.analyzed_roots,
                key=lambda item: (item.module, item.source_set, item.path),
            )
        ),
        "",
        "Auxiliary production roots are listed but deliberately excluded from the app package",
        "graph. They are CLI, detekt-plugin and KSP-processor surfaces, not application ownership.",
        "",
        "| module | source set | root | disposition |",
        "|---|---|---|---|",
        *(
            f"| `{root.module}` | `{root.source_set}` | `{root.path}` | auxiliary production |"
            for root in sorted(
                scanned.auxiliary_roots,
                key=lambda item: (item.module, item.source_set, item.path),
            )
        ),
        "",
        "## 2. Kotlin package graph",
        "",
        f"- {counts['kotlin_files']} Kotlin files in {counts['modules_with_kotlin']} modules;",
        f"  {counts['source_roots']} analyzed roots, {counts['auxiliary_roots']} auxiliary roots,",
        f"  and {counts['inventory_modules']} inventory modules.",
        f"- {counts['packages']} declared packages, {counts['import_statements']} import statements,",
        f"  and {counts['package_edges']} unique package-to-package edges.",
        f"- {counts['internal_import_statements']} imports name the project namespace;",
        f"  {counts['qualified_internal_references']} fully-qualified project references were detected;",
        f"  {counts['unresolved_internal_imports']} project imports did not resolve to a declared package.",
        f"- {counts['package_sccs']} package SCCs; the largest has {counts['largest_package_scc']} packages.",
        f"- {counts['cluster_sccs']} cluster SCCs; the largest has {counts['largest_cluster_scc']} clusters.",
        f"- {counts['core_to_feature_references']} package references cross from core to feature;",
        f"  {counts['feature_to_feature_references']} cross between feature clusters.",
        "",
        "A package SCC is a source-level cycle. It is not an argument for creating another Gradle",
        "module, because it says nothing about public contracts, source-set reachability or runtime",
        "bindings.",
        "",
        "## Package fan-in",
        "",
        "| in-edge count | out-edge count | package |",
        "|---:|---:|---|",
        *(
            f"| {in_degree[package]} | {out_degree[package]} | `{package}` |"
            for package in top_packages
        ),
        "",
        "## Package-level candidate edges",
        "",
        "These are package references grouped by cluster, with the source sets and platform labels",
        "that constrain a possible extraction on each side. They are investigation candidates,",
        "not proposed Gradle modules.",
        "",
        "| kind | source | target | refs | files | source files constraints | target package source-set context |",
        "|---|---|---|---:|---:|---|---|",
        *(
            f"| `{row.kind}` | `{row.source_cluster}` | `{row.target_cluster}` | "
            f"{row.references} | {row.files} | {row.source_modules} / {row.source_sets} / "
            f"{row.source_platforms} | {row.target_package_modules} / "
            f"{row.target_package_source_sets} / {row.target_package_platforms} |"
            for row in report_cuts
        ),
        "",
        "Target context describes the packages named by the edge, not the exact files that expose",
        "the referenced types. Source file counts and source-set constraints come from the files",
        "that actually contain the reference.",
        "",
        "## 3. Ownership, runtime and extraction evidence",
        "",
        analysis,
        "",
        "## 4. Declared Gradle project dependencies",
        "",
        f"- {counts['gradle_declarations']} project-dependency declarations were found:",
        f"  {counts['gradle_main_declarations']} main-compile,",
        f"  {counts['gradle_test_declarations']} test, and",
        f"  {counts['gradle_tooling_declarations']} tooling by configuration name.",
        "- This table is not a resolved DAG and must not be read as one.",
        "",
        "| from | to | configuration | class | declaration file |",
        "|---|---|---|---|---|",
        *(
            f"| `{row.source}` | `{row.target}` | `{row.configuration}` | "
            f"`{row.declaration_class}` | `{row.build_file}` |"
            for row in declarations
        ),
        "",
        "## Machine-readable outputs",
        "",
        "- `package-graph.tsv` - package edges with import, qualified-reference and source-file counts.",
        "- `package-fan.tsv` - package fan-in/out and file counts.",
        "- `sccs.tsv` - package and cluster SCCs.",
        "- `package-cut-candidates.tsv` - package-level candidates with source-set/platform constraints.",
        "- `gradle-project-dependencies.tsv` - declared project dependencies, configuration classes and files.",
        "- `unresolved-internal-imports.tsv` - project imports not resolved to a declared source package.",
        "- `source-inputs.sha256` - the input paths and bytes checked by `--check`.",
        f"- `{pathlib.Path(MANUAL_ANALYSIS).name}` - the hand-written ownership/runtime input rendered above.",
        "",
    ]

    generated = {
        "report.md": "\n".join(report),
        "package-graph.tsv": "\n".join(
            [
                "source_package\ttarget_package\timports\tqualified_usages\tsource_files",
                *package_rows,
            ],
        )
        + "\n",
        "package-fan.tsv": "\n".join(
            [
                "package\tin\tout\tfiles",
                *(
                    f"{package}\t{in_degree[package]}\t{out_degree[package]}\t"
                    f"{files_per_package[package]}"
                    for package in sorted(packages, key=lambda item: (-in_degree[item], item))
                ),
            ],
        )
        + "\n",
        "sccs.tsv": "\n".join(["graph\tsize\tmembers", *scc_rows]) + "\n",
        "package-cut-candidates.tsv": "\n".join(
            [
                "kind\tsource_cluster\ttarget_cluster\timports\tqualified_usages\tfiles\t"
                "source_packages\ttarget_packages\tsource_modules\tsource_sets\t"
                "source_platforms\ttarget_package_modules\ttarget_package_source_sets\t"
                "target_package_platforms",
                *cut_rows,
            ],
        )
        + "\n",
        "gradle-project-dependencies.tsv": "\n".join(
            [
                "from_module\tto_module\tconfiguration\tdeclaration_class\tbuild_file",
                *gradle_rows,
            ],
        )
        + "\n",
        "unresolved-internal-imports.tsv": "\n".join(
            ["source_file\tsource_package\timported_fqn", *unresolved_rows],
        )
        + "\n",
        "source-inputs.sha256": "\n".join(
            f"{hashlib.sha256((root / path).read_bytes()).hexdigest()}  {path}"
            for path in source_input_paths(root, scanned)
        )
        + "\n",
    }
    return generated, counts


def pinned_commit(out: pathlib.Path) -> str | None:
    """The source commit already pinned by a generated report, if there is one."""
    report = out / "report.md"
    if not report.is_file():
        return None
    match = SOURCE_COMMIT_RE.search(report.read_text(encoding="utf-8"))
    return match.group(1) if match else None


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--write", action="store_true", help="write the generated graph")
    mode.add_argument("--check", action="store_true", help="compare checked-in files with the tree")
    parser.add_argument("--root", type=pathlib.Path, default=pathlib.Path.cwd())
    parser.add_argument("--out", type=pathlib.Path, default=None)
    parser.add_argument(
        "--gradle-model",
        type=pathlib.Path,
        default=None,
        help=f"source-set model written by writeSourceRootsModel (default: {DEFAULT_GRADLE_MODEL})",
    )
    parser.add_argument("--commit", help="pin a source revision instead of HEAD")
    args = parser.parse_args()

    root = args.root.resolve()
    out = (args.out or root / DEFAULT_OUT).resolve()
    model_path = (args.gradle_model or root / DEFAULT_GRADLE_MODEL).resolve()
    try:
        if args.write:
            commit = git_commit(root, args.commit)
            require_clean_tracked_tree(root)
            require_head(root, commit)
            scanned = scan(root, model_path)
            require_no_untracked_inputs(root, scanned)
        else:
            commit = args.commit or pinned_commit(out)
            if commit is None:
                raise ValueError("the generated report does not pin a source commit")
            commit = git_commit(root, commit)
            require_ancestor(root, commit)
        generated, counts = render(root, commit, model_path)
    except (OSError, ValueError, source_roots.InventoryError) as error:
        print(str(error), file=sys.stderr)
        return 1

    if args.write:
        out.mkdir(parents=True, exist_ok=True)
        for name, content in generated.items():
            (out / name).write_text(content, encoding="utf-8")
        print(f"wrote {len(generated)} files to {out.relative_to(root)}")
    else:
        stale = [
            name
            for name, content in generated.items()
            if not (out / name).is_file() or (out / name).read_text(encoding="utf-8") != content
        ]
        if stale:
            print(f"dependency inventory is stale: {', '.join(sorted(stale))}", file=sys.stderr)
            print("run: python3 scripts/package-dependency-graph.py --write", file=sys.stderr)
            return 1
        print(f"dependency inventory is current: {len(generated)} files")

    print(
        f"files={counts['kotlin_files']} modules={counts['modules_with_kotlin']} "
        f"packages={counts['packages']} package_edges={counts['package_edges']} "
        f"package_sccs={counts['package_sccs']} "
        f"unresolved_internal_imports={counts['unresolved_internal_imports']} "
        f"gradle_declarations={counts['gradle_declarations']}",
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
