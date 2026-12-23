#!/usr/bin/env python3
"""test-impact-map.py — which tests a change actually requires.

Why
---
The local verification loop costs about thirteen minutes, and the whole-tree test
run is most of it. Running "everything" on every change is safe and useless: it
teaches the developer to skip the suite, and the suite is the only thing that
says the change did not break anything.

`changed-modules.py` answers a coarser question — *which module's checks have to
run* — and it answers it from the module graph the build files declare. This
script answers the finer one: **which test classes can this change break?**

The answer is computed, not guessed:

* a change in a scope can break the tests of that scope — the feature's own
  tests are the ones that know its rules;
* a change in a named class can break every test that *mentions* that class, and
  a test that mentions a class is the test that can break because of it;
* a change can break every gate that READS THE WHOLE TREE it is in — a gate
  that walks `commonMain` reads every file in it, so it can break because of
  any change in that root, whatever the change is about;
* a changed test is a test that has to run — it may now say something different
  about the code it checks;
* a change in the gates is not a change to the app, and the gate suite is what
  has to run;
* a change in production code the map cannot READ — a Java file, a resource —
  falls back to the tests of the module that owns it and of the modules that
  compile against it, plus every tree-wide gate. The Kotlin rules name the
  classes a file declares and the scope it belongs to, and neither is
  available for a file that is not Kotlin; an empty selection for production
  code is the failure this map refuses to produce, because the change then
  looks harmless and the test that would have said otherwise never ran.

Everything the map says is a **candidate**, not a verdict. The map is narrow
where it can be and wide where it must be: it never claims that a test outside
the map is safe, it only says which ones are worth running first.

The map names a POPULATION, not a tag list. The populations are declared in
`config/test-populations.properties`, and the command the map prints asks for
one of them by name — so the command cannot select a population the repository
has not declared, and the same tool cannot answer two different questions in
two places. A class whose tag is outside the chosen population is dropped from
the command and named in the report: a `--tests` filter that names a class the
population excludes runs nothing and reports green.

Three failures are loud, because a silent one is indistinguishable from a
change that breaks nothing:

* a base reference that does not resolve is an error, not an empty selection;
* a selection that is empty is reported on stdout, where the caller reads it;
* a population that is not declared is an error.

The command names the TASK that runs the class, and the task belongs to the
SOURCE SET: `shared` carries `commonTest`, `jvmTest` and `androidHostTest`,
and each of them has its own task. A class of `androidHostTest` does not
exist under `:shared:jvmTest` — the filter that names it selects nothing
there, and a run that ran nothing reports green.

One task is not narrowed by the POPULATION, and the map says so rather than
letting the reader assume otherwise: `:shared:testAndroidHostTest` is exempt
from the tag filter (`shared/build.gradle.kts`), so the population does not
narrow that task — a class the population excludes would still run if the map
named it. What narrows it is the map's own `--tests` filter, which Gradle
applies to the task: the command runs exactly the class it names. The
population selects the candidate set; the filter runs it.

Usage:
    python3 scripts/test-impact-map.py                  # the test classes, one per line
    python3 scripts/test-impact-map.py --explain        # the same, with the reasons
    python3 scripts/test-impact-map.py --command        # the gradle commands to run them
    python3 scripts/test-impact-map.py --run            # run those commands
    python3 scripts/test-impact-map.py --base origin/main
    python3 scripts/test-impact-map.py --population fast
    python3 scripts/test-impact-map.py --gradle ./gw    # the private wrapper, not ./gradlew
"""

from __future__ import annotations

import argparse
import importlib.util
import pathlib
import re
import subprocess
import sys

ROOT: pathlib.Path = pathlib.Path(__file__).resolve().parent.parent

#: The gate scripts live next to this one, and the scanner package under
#: `scripts/src` is what knows how a test class is tagged. The bootstrap is the
#: one `scripts/scanning.py` documents: a checkout that has not installed the
#: repository tools still has to be able to ask the question.
_SCRIPTS_DIR = str(pathlib.Path(__file__).resolve().parent)
if _SCRIPTS_DIR not in sys.path:
    sys.path.insert(0, _SCRIPTS_DIR)

import arch_suite  # noqa: E402 — the path entry above is the reason for the late import
import scanning  # noqa: E402 — the path entry above is the reason for the late import

#: The model of the source roots inventory, shared with the judge that
#: checks it against the build (`scripts/check-source-roots.py`). Both
#: readers use ONE copy of the rules: a rule written down twice is a rule
#: that can disagree with itself.
_SCRIPTS_SRC = str(pathlib.Path(__file__).resolve().parent / 'src')
if _SCRIPTS_SRC not in sys.path:
    sys.path.insert(0, _SCRIPTS_SRC)

import source_roots  # noqa: E402 — the path entry above is the reason for the late import
import workflow_gradle as wg  # noqa: E402 — one reader for the population contract

#: The directory the arch suite lives in. A test there is a statement about the
#: TREE, not about one class: `CommonMainJvmApiTest` walks every file of
#: `commonMain`, `TestTagCoverageTest` walks every test root, and the Konsist and
#: `SourceScan` gates read their whole source set the same way.
#:
#: The map's other rules are name-shaped: a scope owns its tests, and a mention
#: is a coupling. A tree-wide gate has neither — its scope is empty (it belongs
#: to no feature), and it mentions a class only in the sense that it reads every
#: class. So neither rule can select it, and a change that breaks it selects
#: nothing: the map says "these first", the developer runs them, and the gate
#: that would have said "this is broken" is not among them.
#:
#: That is not hypothetical. A change that replaced `java.util.UUID` with the
#: multiplatform `nextId()` in `DataStoreSessionStore` broke
#: `CommonMainJvmApiTest` — the gate that forbids JVM-only APIs in `commonMain`
#: — and the map did not select it.
#:
#: The DIRECTORY is the marker, not a list of calls. The first version of this
#: rule named four calls (`walkTopDown()` and friends), and it missed
#: `DroppedResultIsReportedTest` (`SourceScan.productionFiles()`),
#: `SingleOfKotlinDefaultsTest` (`Konsist.scopeFromExternalDirectory`) and the
#: `TextField*` scans: about ten fast gates still absent from the map of a
#: `commonMain` change, and each of them reads the tree as literally as the one
#: the rule was written for. A list of calls is a list the next helper escapes.
#:
#: The directory itself is DECLARED — `config/docs/arch-suite.properties` — and
#: read from there, because the build filters its test tasks by the same
#: package. A marker written down twice is a marker that can disagree with the
#: build about which classes the architecture task owns.
ARCH_SUITE = arch_suite.directory_marker()

#: Calls that read a whole tree, for a test that is NOT in the arch suite — a
#: fixture-corpus test, for example. Matched against the FILE and not against
#: the class body: the walk usually sits in a top-level or companion helper, so
#: the class that calls it does not contain the call.
#:
#: These are the CALLS, not the names of the classes under test: a gate that
#: names `java.io.File` in a list of forbidden imports mentions `File` without
#: reading every file that uses it.
#:
#: Four of these markers also appear in `ROOT_MARKERS`, and the overlap is
#: deliberate rather than a duplication: this table says the gate reads EVERY
#: tree, that one says WHICH tree it names. `Konsist.scopeFromExternalDirectory`
#: is both — a gate that reads the whole of `commonMain` — and the two facts
#: cannot be one table, because a marker that reads every tree is not the same
#: marker as one that names a root.
TREE_WIDE_MARKERS: tuple[str, ...] = (
    'walkTopDown()',
    'Files.walk',
    'Files.list',
    'commonMainRoot()',
    'jvmTestSourcesRoot()',
    'SourceScan.',
    'Konsist.scopeFromExternalDirectory',
    'TextFieldShapeScan.',
    'SelectableTextScan.',
)

#: The tree a gate reads, and the marker in the gate's own source that says so.
#:
#: The marker is the NAME of the root the build hands the test — the same name
#: the build sets as a system property (`commonMain.root`, `maestro.root`,
#: `skills.root`). A gate that reads the flows asks for `maestro.root`; a gate
#: that reads the skills asks for `skills.root`. The tree is therefore derived
#: from the gate's own text, not from a list of calls somebody has to remember
#: to update: the ADR's objection to a list of CALLS was that the next helper
#: escapes it, and a root NAME is not a helper — it is the question the gate
#: asks the build, and a gate that asks for a root says so in its source.
#:
#: The helper names are here because the gates reach their roots through them:
#: `SourceScan.commonMainRoot()` is the `commonMain.root` property behind a
#: function, and a gate that calls it reads the same tree the property names.
#:
#: A gate that names NO root reads a tree this table does not know — and then
#: it is selected for every change, which is the safe answer. A narrower
#: selection that leaves out a gate is worse than a wide one: the gate that
#: would have said "this is broken" is not among the ones that ran.
ROOT_MARKERS: tuple[tuple[str, str], ...] = (
    ('commonMain.root', 'commonMain'),
    ('SourceScan.commonMainRoot', 'commonMain'),
    ('TextFieldShapeScan', 'commonMain'),
    ('SelectableTextScan', 'commonMain'),
    ('CommonMainKonsistScope', 'commonMain'),
    ('Konsist.scopeFromExternalDirectory', 'commonMain'),
    ('jvmTestSources.root', 'testSources'),
    ('SourceScan.jvmTestSourcesRoot', 'testSources'),
    ('jvmTestResources.root', 'testResources'),
    ('SourceScan.jvmTestResourcesRoot', 'testResources'),
    ('maestro.root', 'maestro'),
    ('skills.root', 'skills'),
    ('backupBucketPolicy.migration', 'backupMigration'),
    ('desktopAppJvmTest.root', 'desktopAppTests'),
    ('mcpServerTestSources', 'mcpServerTests'),
    ('searchQueryGrammar.spec', 'searchGrammar'),
    # A gate that names a tree by its PATH reads it too. The root name is how
    # a gate asks the build for a tree it knows by name; the path is how a gate
    # that walks it says so.
    ('Maestro/', 'maestro'),
    ('.agents/skills', 'skills'),
    ('desktopApp/src/jvmTest', 'desktopAppTests'),
    ('mcp-server/src/test', 'mcpServerTests'),
    ('infra/supabase/migrations', 'backupMigration'),
    ('docs/specs/search-query-grammar.md', 'searchGrammar'),
    ('src/commonTest', 'testSources'),
    ('androidApp/src/main/res', 'androidRes'),
    ('androidRes()', 'androidRes'),
    ('build.gradle.kts', 'buildFiles'),
)

#: The paths each tree is made of, apart from the tree of the production code.
#:
#: The tree of `commonMain` is not written down here: it is the production
#: roots of the modules, and those live in the inventory the build declares
#: (`config/source-roots.tsv`). The build files are not here either: a
#: module's build script is at any depth, so that tree is matched by the NAME
#: of the file (`BUILD_FILE_NAMES`) and not by a path.
#:
#: `core-database/schemas/` is NOT a tree, and the omission is deliberate
#: rather than an oversight: the migration tests that read the exports reach
#: them through `applyExportedSchema(N, …)`, a helper in another file, and they
#: are `@Tag("slow")` — so no rule here selects them, and listing the directory
#: would select only gates that never open it. That gap is recorded in the ADR.
STATIC_TREE_PATHS: dict[str, tuple[str, ...]] = {
    'testSources': ('shared/src/jvmTest/', 'shared/src/commonTest/'),
    'testResources': ('shared/src/jvmTest/resources/',),
    'maestro': ('Maestro/',),
    'skills': ('.agents/skills/',),
    'backupMigration': ('infra/supabase/migrations/',),
    'desktopAppTests': ('desktopApp/src/jvmTest/',),
    'mcpServerTests': ('mcp-server/src/test/',),
    'searchGrammar': ('docs/specs/search-query-grammar.md',),
    'androidRes': ('androidApp/src/main/res/',),
}

#: The trees the map knows. A root of the inventory names the trees it
#: belongs to, and a name that is not in this list is a typo that would take
#: the root out of every tree — the root would keep existing and stop being
#: read.
KNOWN_TREES: frozenset[str] = frozenset(STATIC_TREE_PATHS) | {'commonMain', 'buildFiles'}

#: The production source roots of the repository — the ONE inventory the map
#: reads, instead of keeping its own list of roots.
#:
#: The inventory is a FILE and not a rule, because a rule cannot be checked
#: against the build: "a source set whose name ends in `Main` is production"
#: covers the platforms of today and says nothing about a module the rule
#: never reaches, and nothing about a platform that appears tomorrow. The
#: file says which root belongs to which module and to which source set, and
#: the Gradle task (`verifySourceRootsInventory`) compares it with the model
#: the build reports — so a new production source set cannot drop out of the
#: inventory silently.
#:
#: It is read AT IMPORT TIME, and not on every call: the hot path of the
#: selector has to stay fast, and the inventory does not change while the
#: process runs. A broken inventory is a loud failure and not an empty one:
#: the problems travel with the module, and `main()` refuses to answer over
#: them — an inventory nobody wrote selects fewer tests and says nothing.
INVENTORY: source_roots.Inventory
INVENTORY_PROBLEMS: tuple[str, ...] = ()
try:
    INVENTORY = source_roots.load(ROOT, known_trees=set(KNOWN_TREES))
except source_roots.InventoryError as error:
    INVENTORY = source_roots.Inventory()
    INVENTORY_PROBLEMS = error.problems

#: The paths each tree is made of. A change touches a tree when it touches one
#: of its paths.
TREE_PATHS: dict[str, tuple[str, ...]] = {
    'commonMain': INVENTORY.tree_roots('commonMain'),
    **STATIC_TREE_PATHS,
}


def _load_changed_modules():
    """The reach of a change in a module — read from the module graph.

    The graph lives in `scripts/changed-modules.py`, and it is READ here and
    not written again: the detekt lane, the test lane and the compile
    gate all read that one copy, and a second copy of it is a second opinion
    about what a change reaches — and the two can disagree.

    A graph that cannot be read is an EMPTY reach, and an empty reach is not
    a narrow one: the fallback then selects every test, which is the safe
    direction of the mistake.
    """
    path = pathlib.Path(__file__).resolve().parent / 'changed-modules.py'
    spec = importlib.util.spec_from_file_location('changed_modules', path)
    if spec is None or spec.loader is None:
        return None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


_CHANGED_MODULES = _load_changed_modules()


def _load_reach() -> dict[str, list[str]]:
    """The reach of a change in a module — read from the module graph."""
    if _CHANGED_MODULES is None:
        return {}
    return dict(_CHANGED_MODULES.DOWNSTREAM)


#: What a change in a module can break — the modules that compile against it.
REACH: dict[str, list[str]] = _load_reach()

#: The build files the build declares — the root build script, the settings
#: script, and the build script of every module.
#:
#: The build-file tree is matched by the NAME of the file and not by a path:
#: a module's own build script sits at `shared/build.gradle.kts`, and the root
#: script at `build.gradle.kts` — the same tree, at two depths. A change to a
#: module's build file used to select NOTHING while the module-level plan
#: selected eleven tasks for the same path, so the two strategies disagreed
#: exactly where a build file changed.
BUILD_FILE_NAMES: tuple[str, ...] = (
    'build.gradle.kts',
    'settings.gradle.kts',
)

#: The build areas — the DIRECTORIES that change the build itself: the version
#: catalogue and the build logic. The module-level plan calls these the build
#: areas, and a change in one of them affects everything downstream — so the
#: map answers about them and does not say that nothing claims them.
#:
#: A directory carries its trailing slash, because a prefix match is not a
#: path match: `gradle/` is the catalogue, and `gradle-wrapper` is not it.
BUILD_AREAS: tuple[str, ...] = (
    'gradle/',
    'build-logic/',
)

#: The FILES at the repository root that change the build itself: the wrapper
#: and the properties. They are matched EXACTLY, because a prefix match is
#: not a file match: `gradlew-wrapper` is not the wrapper, and
#: `gradle.properties.backup` is not the properties file. A look-alike that
#: lands in the build tree widens the selection for a file that changes
#: nothing.
BUILD_ROOT_FILES: tuple[str, ...] = (
    'gradle.properties',
    'gradlew',
    'gradlew.bat',
)

#: The Gradle property that switches the coverage agent off. The property
#: DEFAULTS to on (`settings.gradle.kts`), so a run that does not name it is
#: instrumented.
COVERAGE_OFF = '-Pcoverage.enabled=false'

#: The source sets that hold tests, and the module each belongs to.
#:
#: A source set the map does not know is a test file the map cannot place: the
#: change reads as "this change claims no test class", the CI job is green,
#: and the tests the change touched never ran. The set is therefore the
#: repository's, not the map's memory of it — and
#: `scripts/tests/test_test_impact_map.py` holds it to that: every test
#: source set of the repository has to be named here.
#:
#: The application instrumented source sets (`androidTest`) run in their own
#: lane. The shared device-test source set participates in impact selection;
#: its JUnit 4 tests run on a device, outside the tagged host populations.
TEST_SOURCE_DIRS: dict[str, str] = {
    'shared/src/commonTest': 'shared',
    'core-database/src/commonTest': 'core-database',
    'core-domain/src/commonTest': 'core-domain',
    'mvi/src/commonTest': 'mvi',
    'mvi-consumer/src/commonTest': 'mvi-consumer',
    'mvi-consumer/src/jvmTest': 'mvi-consumer',
    'shared/src/jvmTest': 'shared',
    'shared/src/androidHostTest': 'shared',
    'shared/src/androidDeviceTest': 'shared',
    'desktopApp/src/jvmTest': 'desktopApp',
    'mcp-server/src/test': 'mcp-server',
    'androidApp/src/test': 'androidApp',
    # The tooling modules carry their own tests, and their tests are the
    # gates' own: the ADR corpus, the CLI, the importer, the detekt rules.
    # A change to one of them is a change to a test — and the map that does
    # not know the source set answers "no test class claims it", which is
    # the answer that lets a changed test file go unrun.
    'adr-core/src/jvmTest': 'adr-core',
    'adr-cli/src/test': 'adr-cli',
    'import-cli/src/test': 'import-cli',
    'detekt-rules/src/test': 'detekt-rules',
    'tools/unwritten-properties/src/test': 'tools:unwritten-properties',
    # The Protobuf toolchain spike (#3753). It is in the default build, so its
    # tests are the repository's tests: a change to the spike's schema or to
    # its test is a change to a test class, and a map that cannot place the
    # source set answers "no test class claims it" — the answer that lets a
    # changed test file go unrun.
    'spike/protobuf/src/commonTest': 'spike:protobuf',
    # The Protobuf transport's own modules (#3755, #3756, #3757). They are in
    # the default build, so their tests are the repository's tests: a change
    # to the contract's Kotlin or to the ingress's suite is a change to a test
    # class, and a map that cannot place the source set answers "no test class
    # claims it" — the answer that lets a changed test file go unrun.
    'sync-proto/src/commonTest': 'sync-proto',
    'sync-ingress/src/test': 'sync-ingress',
}

#: The test source sets whose suite the default build does NOT run.
#:
#: `:pro` is included only with `-PwithPro=true` — the open-core rule: the
#: public repository builds and passes every gate without it. A command that
#: named `:pro:testDebugUnitTest` in the default build would name a task that
#: does not exist, and the affected-tests job would fail on a task instead of
#: on a test. The pro lane runs those tests, and the map does not answer for
#: a build it is not in.
#:
#: `:sync-integration` is in the default build, but its suite is not part of
#: it: the PostgreSQL proof needs a database with this repository's sync
#: schema applied, it FAILS when the DSN is missing instead of skipping, and
#: it is run by hand
#: (`./gw :sync-integration:integrationTest -Psync.postgres.dsn=...`). A map
#: that named its task would send the affected-tests lane after a database the
#: lane does not have — and the lane would go red on a suite that is supposed
#: to be red without one. The map answers for the builds that run the suite,
#: and this one does not.
#:
#: `:integration-tests` is in the default build too, and its suite is not part
#: of it either: the migrations are applied to a REAL PostgreSQL, so the
#: suite needs Docker and the Supabase CLI, it is the `migrations` profile
#: (`config/test-profiles.properties`) and its own lane — the workflow that
#: judges the merge of `dev` into `main` (ADR
#: `docs/decisions/2026-12-18-the-migration-suite-guards-the-merge.md`). A map
#: that named `:integration-tests:test` would send the affected-tests lane
#: after five containers the lane does not have, and the lane would go red on
#: a suite that is meant to run where a database exists.
CONDITIONAL_SOURCE_SETS: tuple[str, ...] = (
    'pro/src/test',
    'sync-integration/src/test',
    'integration-tests/src/test',
)

#: The source roots that hold production code — every root of the
#: inventory, the platform sets included.
#:
#: The roots come from the inventory and not from a rule, because a rule is
#: what the build cannot check: which source sets hold production code is a
#: fact of the build, and the build says which ones they are.
PRODUCTION_SOURCE_DIRS: tuple[str, ...] = INVENTORY.production_paths()

#: The areas where a change is a change to the *gates*, not to the app.
GATE_AREAS: tuple[str, ...] = (
    'scripts/',
    '.github/',
    'docs/',
    'config/',
    '.specify/',
    'openspec/',
)

#: The configuration directories that are production INPUTS of a module.
#:
#: `config/app-config/` holds the Pkl modules of the application
#: configuration: the build evaluates them, generates the Kotlin of them, and
#: `commonMain` compiles the result. A change there can break the tests of
#: `:shared` and of the modules that compile against it, so the map selects
#: them — a map that selected nothing for a Pkl edit would report a change
#: that breaks nothing.
#:
#: The rule is NARROW on purpose: the other files under `config/` are the
#: tools' own configuration, and they keep the gate-only routing they have.
#:
#: The areas are the EXTERNAL INPUTS of `changed-modules.py`: one fact, read
#: in two places — the routing of the plan and the ownership of a path — and
#: not two facts that can drift apart.
PRODUCTION_CONFIG_AREAS: tuple[str, ...] = (
    tuple(getattr(_CHANGED_MODULES, 'PRODUCTION_CONFIG_AREAS', ()))
    if _CHANGED_MODULES is not None
    else ('config/app-config/',)
)

#: The gradle task that runs the test classes of each SOURCE SET.
#:
#: The task belongs to the source set and not to the module: `shared` carries
#: `commonTest`, `jvmTest` and `androidHostTest`, and each of them has its own
#: task. A class of `androidHostTest` does not exist under `:shared:jvmTest` —
#: the filter that names it selects nothing there, and Gradle fails a test task
#: that ran no test. The class was named, the run was green, and the class
#: never ran.
#:
#: `:shared:testAndroidHostTest` is not narrowed by the POPULATION: it is
#: exempt from the tag filter (`shared/build.gradle.kts`), so a class the
#: population excludes would still run if the map named it. What narrows it is
#: the `--tests` filter the map puts on the command — the run is exactly the
#: class the map names. The population selects the candidate set; the filter
#: runs it.
SOURCE_SET_TASKS: dict[str, str] = {
    'shared/src/commonTest': ':shared:jvmTest',
    'core-database/src/commonTest': ':core-database:jvmTest',
    'core-domain/src/commonTest': ':core-domain:jvmTest',
    'mvi/src/commonTest': ':mvi:jvmTest',
    'mvi-consumer/src/commonTest': ':mvi-consumer:jvmTest',
    'mvi-consumer/src/jvmTest': ':mvi-consumer:jvmTest',
    'shared/src/jvmTest': ':shared:jvmTest',
    'shared/src/androidHostTest': ':shared:testAndroidHostTest',
    'shared/src/androidDeviceTest': ':shared:connectedAndroidDeviceTest',
    'desktopApp/src/jvmTest': ':desktopApp:test',
    'mcp-server/src/test': ':mcp-server:test',
    'adr-core/src/jvmTest': ':adr-core:jvmTest',
    'adr-cli/src/test': ':adr-cli:test',
    'import-cli/src/test': ':import-cli:test',
    'detekt-rules/src/test': ':detekt-rules:test',
    'tools/unwritten-properties/src/test': ':tools:unwritten-properties:test',
    # The spike's tests are common tests: the JVM run is the one that draws
    # the test cases and takes the `--tests` filter the map puts on it.
    'spike/protobuf/src/commonTest': ':spike:protobuf:jvmTest',
    # The Protobuf transport's own modules (#3755, #3756). The contract's
    # tests are common tests, so the JVM run is the one that draws the test
    # cases; the ingress is a JVM service, and its suite is its `test` task.
    'sync-proto/src/commonTest': ':sync-proto:jvmTest',
    'sync-ingress/src/test': ':sync-ingress:test',
    # `:androidApp:test` is a LIFECYCLE task in the Android Gradle plugin: it
    # depends on `testDebugUnitTest` and `testReleaseUnitTest` and runs
    # neither. Gradle rejects `--tests` on it — "Unknown command-line option
    # '--tests'" — and the filter is how this map narrows a run. The task that
    # draws the testcases and takes the filter is `testDebugUnitTest`.
    'androidApp/src/test': ':androidApp:testDebugUnitTest',
}

#: The task the architecture gates run in.
#:
#: They have a task of their own because they read the whole tree: the Konsist
#: scope they build is per-JVM, and four forks built it four times. The split
#: is by package, so the map has to know it — a class that names a task the
#: build does not have produces a command that fails.
ARCH_TASK = ':shared:archTest'

#: The package the architecture gates live in.
ARCH_PACKAGE = arch_suite.package()


def _task_for(source_dir: str, qualified_name: str) -> str:
    """The Gradle task that runs this test class."""
    if qualified_name.startswith(f'{ARCH_PACKAGE}.'):
        return ARCH_TASK
    return SOURCE_SET_TASKS[source_dir]

#: The file that names the populations and the tags each one selects. The same
#: file the build reads, so the map and the build cannot disagree about what
#: `fast` means.
POPULATIONS_FILE = 'config/test-populations.properties'

#: The Gradle entry point the emitted commands name.
#:
#: Overridable, because the local recipe must reach this repository's private
#: wrapper (`./gw`) and not the shared `~/.gradle` that the wrapper exists to
#: avoid — "Parallel git worktrees share `~/.gradle` by default, and sharing it
#: has two costs that are easy to mistake for something else".
GRADLE = './gradlew'

#: The branch the change is measured against when no base is named.
DEFAULT_BASE = 'origin/main'

#: The revision a push event carries when the branch did not exist before the
#: push: the all-zero SHA. It names no commit, so it is the absence of a
#: baseline and not a measurement that found nothing wrong.
ZERO_REVISION = '0' * 40

#: What the map prints on stdout when the change selects no test class.
#:
#: The caller reads stdout, so this line is what tells it that the selection
#: was EMPTY — as opposed to a comparison that failed, which is an error and a
#: non-zero exit code. A selection that failed and a selection that found
#: nothing used to look the same, and the difference is the whole answer.
EMPTY_SELECTION = 'test-impact-map: the change selects no test class'

#: What the map prints on stdout when there is nothing to COMPARE — the change
#: is already inside the base.
#:
#: This is a third answer, and it is not the second one. After a push the
#: branch IS the base, so `base...HEAD` is empty and the map used to answer
#: "this change claims no test class" — which reads like "your change touches
#: no test", and is really "your change is already published, there is no
#: longer a difference to measure". A caller that treats those as the same
#: thing prints a green line about tests it never ran.
BASE_CONTAINS_HEAD = 'test-impact-map: the change is already contained in the base'

#: The prefix of the line that names a class the population excludes.
DROPPED = 'dropped:'

#: A top-level class declaration in Kotlin. The indentation is part of the
#: pattern on purpose: a nested class is not a test class a `--tests` filter
#: can name.
CLASS_DECLARATION = re.compile(
    r'^(?:public\s+|internal\s+|private\s+|abstract\s+|open\s+|sealed\s+|data\s+)*'
    r'class\s+([A-Za-z_][A-Za-z0-9_]*)',
    re.MULTILINE,
)

#: A test member — the thing that makes a class a test class.
TEST_MEMBER = re.compile(r'^\s*@(?:Test|ParameterizedTest|RepeatedTest|TestFactory)\b', re.MULTILINE)

#: The package a file declares.
PACKAGE_DECLARATION = re.compile(r'^\s*package\s+([\w.]+)', re.MULTILINE)


class TestClass:
    """One test class: its name, its file, its module, its task, its scope, its body.

    The file's whole source is carried too, because the class-level `@Tag`
    sits ABOVE the declaration — a body that starts at the declaration cannot
    see it, and the population intersection asks exactly that question.
    """

    def __init__(
        self,
        qualified_name: str,
        path: pathlib.Path,
        module: str,
        task: str,
        scope: str,
        body: str,
        source: str = '',
    ) -> None:
        self.qualified_name = qualified_name
        self.path = path
        self.module = module
        self.task = task
        self.scope = scope
        self.body = body
        self.source = source

    def __repr__(self) -> str:  # pragma: no cover — debugging aid
        return f'TestClass({self.qualified_name})'


class UnresolvableBaseRef(Exception):
    """The base reference does not resolve.

    A comparison that could not be made is not a comparison that found
    nothing. The tool used to swallow the failure and report an empty
    selection with exit code 0 — the same answer it gives for a change that
    genuinely touches no test.
    """


class UnknownPopulation(Exception):
    """The population is not declared in `config/test-populations.properties`."""


def populations() -> dict[str, list[str]]:
    """The declared populations: a name -> the tags it selects.

    The contract and its validation live in `workflow_gradle`, the same reader
    the build-facing gates use. A malformed or duplicate key is an error, not
    an empty or partial mapping.
    """
    try:
        declared = wg.load_populations(ROOT / POPULATIONS_FILE)
    except RuntimeError as error:
        raise UnknownPopulation(str(error)) from error
    return {name: list(tags) for name, tags in declared.items()}


def default_population() -> str:
    """The population the tool uses when none is named: the first declared one.

    `config/test-populations.properties` declares `fast` first, and `fast` is
    what a pull request runs.
    """
    declared = populations()
    if not declared:
        raise UnknownPopulation(
            f'{POPULATIONS_FILE} declares no population, so the map has none to '
            'select. A tool that names a population the repository has not '
            'declared cannot be checked against it.'
        )
    return next(iter(declared))


def population_tags(population: str) -> list[str]:
    """The tags of a named population; an undeclared one is an error."""
    declared = populations()
    if population not in declared:
        known = ', '.join(sorted(declared)) or 'none'
        raise UnknownPopulation(
            f"the population '{population}' is not declared in {POPULATIONS_FILE} "
            f'(declared: {known}). A command that names a population nobody '
            'declared selects nothing and reports green.'
        )
    return declared[population]


def _is_tree_wide(test: TestClass) -> bool:
    """Does this test read a source tree, rather than one class?

    A gate in the arch suite decides what the tree is allowed to contain, so any
    change to a tree it reads can break it. Outside that suite, the CALL that
    reads a root is the marker — matched against the file, because the walk
    usually sits in a helper above the class.
    """
    if ARCH_SUITE in test.path.as_posix():
        return True
    return any(marker in test.source for marker in TREE_WIDE_MARKERS)


def roots_read_by(test: TestClass) -> set[str] | None:
    """The trees this test reads, or None when it reads a tree we cannot name.

    None is the answer for a test that names no root: it reads something this
    table does not know, so it is selected for every change. A selection that
    leaves a gate out is worse than a wide one — the gate that would have said
    "this is broken" is not among the ones that ran.
    """
    found: set[str] = set()
    for marker, root in ROOT_MARKERS:
        if marker in test.source:
            found.add(root)
    return found or None


def _roots_for_path(path: str) -> set[str] | None:
    """The trees a change to this file touches, or None when it touches one
    this map does not name.

    None means "every tree": the map does not know what the file is for, so
    every gate that reads a tree is a candidate. A file the map knows is read
    by exactly the gates that read that tree.

    A platform source set of a KMP module — `core-base/src/androidMain` —
    belongs to the tree of the module's `commonMain`: it is the same
    production code, and a gate that reads one can be broken by the other.
    Which roots those are is the inventory's fact (`config/source-roots.tsv`),
    and the Gradle task checks the inventory against the build — so a platform
    root that appears tomorrow is a missing entry the build reports, and not a
    change the map silently stops seeing.
    """
    for root, prefixes in TREE_PATHS.items():
        if any(path.startswith(prefix) for prefix in prefixes):
            return {root}
    if _is_build_file(path):
        # A build file is a build file at any depth: the root script and a
        # module's own script belong to the same tree.
        return {'buildFiles'}
    return None


def _is_build_file(path: str) -> bool:
    """Is this path a file that changes the build?

    Three rules, and each of them is exact:

    * a build AREA — a directory of the build — matched by its path WITH the
      trailing slash, so `gradle/` is the version catalogue and
      `gradle-wrapper` is not it;
    * a build file at the repository ROOT — `gradlew`, `gradle.properties` —
      matched exactly, so `gradlew-wrapper` and `gradle.properties.backup`
      are not the files they look like;
    * a build SCRIPT, matched by its NAME at any depth, because a module's
      own build script sits at `shared/build.gradle.kts` and the root script
      at `build.gradle.kts` — the same tree, at two depths.

    A prefix match is not a path match, and a look-alike that lands in the
    build tree widens the selection for a file that changes nothing.
    """
    if path in BUILD_ROOT_FILES:
        return True
    if path.startswith(BUILD_AREAS):
        return True
    return path.rsplit('/', 1)[-1] in BUILD_FILE_NAMES


def _reads_roots(test: TestClass, roots: set[str] | None) -> bool:
    """Does this test read one of these trees?

    A test that reads an unnamed tree reads everything, so it always qualifies.
    """
    if roots is None:
        return True
    read = roots_read_by(test)
    if read is None:
        return True
    return bool(read & roots)


def _scope_from_tail(tail: str) -> str:
    """The scope of a path below a source root — `feature.tasks`, `core.database`.

    The scope is the part of the path after `feature/` or `core/`: the feature
    is the unit a developer thinks in, and the tests of a feature are the ones
    that know its rules.
    """
    parts = [part for part in tail.split('/') if part]
    for marker in ('feature', 'core'):
        if marker in parts:
            index = parts.index(marker)
            if marker == 'core' and index + 1 < len(parts):
                return f'core.{parts[index + 1]}'
            if index + 1 < len(parts):
                return f'{marker}.{parts[index + 1]}'
            return marker
    return ''


def _is_zero_revision(ref: str) -> bool:
    """Whether the ref is the all-zero revision — the absence of a commit."""
    return ref == ZERO_REVISION


def changed_paths(base: str) -> list[str]:
    """The paths this change touches: committed and uncommitted alike.

    A change that is not committed yet is still a change, and a map that only
    looked at the commits would name nothing for the work in front of the
    developer.

    A base reference that does not resolve is an ERROR. The comparison could
    not be made, and a comparison that could not be made is not a comparison
    that found nothing: the tool used to swallow the failed `git diff` and
    report an empty selection with exit code 0 — the same answer it gives for
    a change that genuinely touches no test.
    """
    resolved = subprocess.run(
        ['git', 'rev-parse', '--verify', '--quiet', f'{base}^{{commit}}'],
        cwd=ROOT, capture_output=True, text=True, check=False,
    )
    if resolved.returncode != 0:
        raise UnresolvableBaseRef(
            f"the base reference '{base}' does not resolve in this checkout. A "
            'comparison that could not be made is not a comparison that found '
            'nothing, so the map refuses to report an empty selection for it.'
        )

    paths: list[str] = []
    committed = subprocess.run(
        ['git', 'diff', '--name-only', f'{base}...HEAD'],
        cwd=ROOT, capture_output=True, text=True, check=False,
    )
    if committed.returncode != 0:
        detail = committed.stderr.strip() or f'git diff exited with {committed.returncode}'
        raise UnresolvableBaseRef(
            f"the comparison against the base reference '{base}' failed: {detail}. "
            'A comparison that could not be made is not a comparison that found '
            'nothing.'
        )
    paths.extend(line.strip() for line in committed.stdout.splitlines() if line.strip())
    working = subprocess.run(
        ['git', 'status', '--porcelain'],
        cwd=ROOT, capture_output=True, text=True, check=False,
    )
    if working.returncode == 0:
        for line in working.stdout.splitlines():
            name = line[3:].strip()
            if ' -> ' in name:
                name = name.split(' -> ', 1)[1].strip()
            if name:
                paths.append(name)
    seen: set[str] = set()
    ordered: list[str] = []
    for path in paths:
        if path not in seen:
            seen.add(path)
            ordered.append(path)
    return ordered


def base_contains_head(base: str) -> bool:
    """Is HEAD already inside the base?

    The merge base of the base and HEAD is HEAD itself: the branch has been
    published, and there is no longer a difference to measure. That is a
    different answer from "this change touches no test", and a caller that
    cannot tell the two apart prints a green line about tests it never ran.
    """
    merge_base = subprocess.run(
        ['git', 'merge-base', base, 'HEAD'],
        cwd=ROOT, capture_output=True, text=True, check=False,
    )
    head = subprocess.run(
        ['git', 'rev-parse', 'HEAD'],
        cwd=ROOT, capture_output=True, text=True, check=False,
    )
    if merge_base.returncode != 0 or head.returncode != 0:
        return False
    return merge_base.stdout.strip() == head.stdout.strip()


def _class_blocks(text: str) -> list[tuple[str, str]]:
    """The top-level classes of a file: their name and their body.

    A nested class is not a test class a `--tests` filter can name, so only the
    top-level ones are collected — the pattern matches the declaration at the
    left margin.
    """
    matches = list(CLASS_DECLARATION.finditer(text))
    blocks: list[tuple[str, str]] = []
    for index, match in enumerate(matches):
        end = matches[index + 1].start() if index + 1 < len(matches) else len(text)
        blocks.append((match.group(1), text[match.start():end]))
    return blocks


def test_classes() -> list[TestClass]:
    """Every test class of the repository, with its module, its task and its scope."""
    found: list[TestClass] = []
    for source_dir, module in TEST_SOURCE_DIRS.items():
        root = ROOT / source_dir
        if not root.is_dir():
            continue
        for path in sorted(root.rglob('*.kt')):
            text = path.read_text(encoding='utf-8', errors='replace')
            package_match = PACKAGE_DECLARATION.search(text)
            package = package_match.group(1) if package_match else ''
            scope = _scope_from_tail(path.relative_to(ROOT / source_dir).as_posix())
            for name, body in _class_blocks(text):
                if 'Test' not in name and not TEST_MEMBER.search(body):
                    continue
                qualified = f'{package}.{name}' if package else name
                found.append(
                    TestClass(
                        qualified,
                        path,
                        module,
                        _task_for(source_dir, qualified),
                        scope,
                        body,
                        text,
                    )
                )
    return found


def _declared_names(path: str) -> list[str]:
    """The names a production file declares — the ones another file can mention."""
    file_path = ROOT / path
    if not file_path.is_file() or file_path.suffix != '.kt':
        return []
    text = file_path.read_text(encoding='utf-8', errors='replace')
    return [name for name, _ in _class_blocks(text)]


def _is_production(path: str) -> bool:
    """Is this path in the production code of the repository?

    The roots are the inventory's — every production source set of every
    module the selector maps, the platform sets included.
    """
    return any(
        path.startswith(directory) for directory in PRODUCTION_SOURCE_DIRS
    )


def _test_source_of(path: str) -> str | None:
    for source_dir in TEST_SOURCE_DIRS:
        if path.startswith(source_dir):
            return source_dir
    return None


def _reach_of(module: str) -> set[str] | None:
    """The modules a change in this module can break, or None when unknown.

    None means "nobody can say": the module graph does not name the module,
    so the modules that compile against it are unknown — and a selection that
    leaves a test out is worse than a wide one.
    """
    reach = REACH.get(module.lstrip(':'))
    return set(reach) if reach else None


def _select_production_fallback(
    path: str,
    tests: list[TestClass],
    tree_wide: list[TestClass],
    selected: dict[str, str],
) -> str:
    """Production code the selector cannot narrow — the conservative fallback.

    A Java file, a resource, a properties file: production code that the
    Kotlin rules cannot read. The map does not parse it to find the classes it
    declares, so it cannot say which test mentions it — and a selection that
    leaves a test out is the failure this map refuses to produce: the change
    looks harmless, the suite is green, and the test that would have said
    otherwise never ran.

    The fallback is therefore wide: the tests of the module that owns the file
    and of the modules that compile against it (the reach the module graph
    declares), plus every tree-wide gate. When the reach is unknown, the
    answer is EVERY test — the whole population, and not the gates that happen
    to read a tree: a gate reads a tree, and a Java file is not a tree.
    """
    module = INVENTORY.module_of(path)
    reach = _reach_of(module) if module else None
    if reach is None:
        reason = (
            f'{path} — production code the selector cannot narrow — the '
            f'conservative fallback: every test, because the reach of '
            f'{module or "the module"} is unknown'
        )
        for test in tests:
            selected.setdefault(test.qualified_name, reason)
    else:
        reason = (
            f'{path} — production code the selector cannot narrow — the '
            f'conservative fallback: the tests of {module} and of the modules '
            f'it reaches'
        )
        for test in tests:
            if test.module in reach:
                selected.setdefault(test.qualified_name, reason)
    for test in tree_wide:
        selected.setdefault(test.qualified_name, reason)
    return reason


def _relative(path: pathlib.Path) -> str:
    """The path of a file relative to the repository root.

    A file outside the root has no relative path, and asking for one would
    raise — so the absolute path is used instead. The map compares paths, and a
    path it cannot place is a path that matches nothing.
    """
    try:
        return path.relative_to(ROOT).as_posix()
    except ValueError:
        return path.as_posix()


def map_tests(paths: list[str], tests: list[TestClass]) -> tuple[list[str], list[str]]:
    """The test classes the change can break, and why each one is in the map."""
    selected: dict[str, str] = {}
    reasons: list[str] = []
    tree_wide = [test for test in tests if _is_tree_wide(test)]

    for path in paths:
        if path.startswith(PRODUCTION_CONFIG_AREAS):
            # The application configuration is a production input of `:shared`,
            # so the tests that can break are the tests of `:shared` and of
            # the modules that compile against it, plus every tree-wide gate.
            reach = _reach_of('shared') or {test.module for test in tests}
            reason = (
                f'{path} — the application configuration is a production input of :shared, '
                'so the tests of :shared and of the modules it reaches can break'
            )
            for test in tests:
                if test.module in reach:
                    selected.setdefault(test.qualified_name, reason)
            for test in tree_wide:
                selected.setdefault(test.qualified_name, reason)
            continue

        if path.startswith(GATE_AREAS):
            reasons.append(f'{path} — a change to the gates, not to the app')
            continue

        if _test_source_of(path) is not None:
            # A changed test is a test that has to run: it may now say something
            # different about the code it checks.
            for test in tests:
                if _relative(test.path) == path:
                    selected.setdefault(test.qualified_name, f'{path} — the test itself changed')
            # And it can break a gate that reads the whole test tree — a gate
            # that asserts every test class carries a @Tag is broken by a test
            # class that does not, and the class that broke it is the one that
            # changed. A gate that reads a DIFFERENT tree cannot be broken by a
            # test file: the flows do not move because a test class gained a
            # line, and the gate that reads the flows is not among the ones that
            # need to run.
            for test in tree_wide:
                if not _reads_roots(test, {'testSources', 'testResources'}):
                    continue
                selected.setdefault(
                    test.qualified_name,
                    f'{path} — the gate reads the whole tree the change is in',
                )
            continue

        if not path.endswith('.kt'):
            # A file outside the Kotlin rules: a flow, a skill, a document, a
            # migration, a Java file, a resource.
            #
            # PRODUCTION CODE THE SELECTOR CANNOT READ is the case that needs
            # a decision: the Kotlin rules name the classes a file declares and
            # the scope it belongs to, and neither is available for a `.java`
            # or a `.xml`. The map does not parse Java to find the classes it
            # declares — so the honest answer is the WIDEST one the map can
            # give for production code: the tests of the module that owns the
            # file and of the modules that compile against it, plus every
            # tree-wide gate.
            if _is_production(path):
                reasons.append(
                    _select_production_fallback(path, tests, tree_wide, selected)
                )
                continue
            # A file that is NOT production code: the gates that read it are
            # the gates whose tree it is in, and no others — a change to a
            # Maestro flow cannot break a gate that reads `commonMain` and
            # never opens the flows.
            roots = _roots_for_path(path)
            if roots is None:
                reasons.append(
                    f'{path} — no test class claims it',
                )
                continue
            for test in tree_wide:
                if not _reads_roots(test, roots):
                    continue
                selected.setdefault(
                    test.qualified_name,
                    f'{path} — the gate reads the whole tree the change is in',
                )
            reasons.append(f'{path} — a tree a gate reads, not a Kotlin source')
            continue

        if not _is_production(path):
            reasons.append(f'{path} — no test class claims it')
            continue

        scope = _scope_from_tail(path.split('/src/', 1)[-1])
        names = _declared_names(path)
        for test in tests:
            if scope and test.scope == scope:
                selected.setdefault(test.qualified_name, f'{path} — the {scope} scope')
                continue
            if _is_tree_wide(test):
                selected.setdefault(
                    test.qualified_name,
                    f'{path} — the gate reads the whole tree the change is in',
                )
                continue
            if not names:
                continue
            if any(name in test.body for name in names):
                selected.setdefault(test.qualified_name, f'{path} — the test mentions it')

    for name in sorted(selected):
        reasons.append(f'{name} — {selected[name]}')
    return sorted(selected), reasons


def select_for_population(
    tests: list[TestClass],
    tags: list[str],
) -> tuple[list[TestClass], list[str]]:
    """The classes the population selects, and the ones it excludes.

    The build selects a class by its MAIN tag — `includeTags("fast")` is an
    exact match, and a class that carries only a sub-tag is selected by no run
    at all. The map asks the same question the same way, so a class the
    population excludes is dropped from the command and NAMED in the report:
    a `--tests` filter that names a class the population excludes runs
    nothing, and a run that ran nothing reports green.
    """
    selected = set(tags)
    kept: list[TestClass] = []
    dropped: list[str] = []
    for test in tests:
        simple = test.qualified_name.rsplit('.', 1)[-1]
        tag = scanning.read_tag(test.source, simple)
        if tag in selected:
            kept.append(test)
            continue
        dropped.append(
            f'{DROPPED} {test.qualified_name} — its tag is \'{tag}\', which the '
            f'population does not select'
        )
    return kept, dropped


def gradle_commands(
    tests: list[TestClass],
    population: str,
    gradle: str = GRADLE,
) -> list[list[str]]:
    """The gradle commands that run the mapped classes — one per task.

    One command per task, because `--tests` is a filter of the whole
    invocation: a filter that names a class of another task leaves that
    task's run with nothing to run, and Gradle fails a test task that ran no
    test. The grouping is by TASK and not by module: one module carries
    several source sets, and each of them has its own task — a class of
    `androidHostTest` does not exist under `:shared:jvmTest`.

    The command names the POPULATION, not a tag list. A tag list is a second
    spelling of a thing the repository already declares in one place, and the
    two spellings drift: the map used to answer a different question than the
    one asked, selecting the fast and slow half together.
    """
    by_task: dict[str, list[str]] = {}
    for test in tests:
        by_task.setdefault(test.task, []).append(test.qualified_name)

    commands: list[list[str]] = []
    for task in sorted(by_task):
        command = [gradle, task, f'-Ptest.population={population}']
        for name in sorted(by_task[task]):
            command += ['--tests', name]
        commands.append(command)
    return commands


def report_empty_selection() -> None:
    """Report an empty selection on stdout, where the caller reads it.

    An empty selection is an ANSWER — "this change claims no test class" — and
    the caller has to be able to tell it apart from a comparison that failed.
    The failure is an error and a non-zero exit code; the empty selection is
    this line and exit code 0.
    """
    print(EMPTY_SELECTION)
    print('nothing to run: the change claims no test class.', file=sys.stderr)


def report_base_contains_head(base: str) -> None:
    """Report that there is nothing to COMPARE, on stdout, where the caller reads it.

    The change is already inside the base — it has been published. The
    comparison is not empty because the change touches no test; it is empty
    because there is no difference left between the change and the base.
    """
    print(f'{BASE_CONTAINS_HEAD} ({base}) — there is nothing to compare')
    print(
        'nothing to run: the change is already inside the base.',
        file=sys.stderr,
    )


def main(argv: list[str], paths: list[str] | None = None) -> int:
    """The tool's entry point.

    `paths` overrides the changed-paths lookup. It exists so that the empty
    selection can be exercised without a change in the tree: the answer the
    caller reads has to be the same answer whatever the tree holds.
    """
    parser = argparse.ArgumentParser(description=__doc__.split('\n')[0])
    parser.add_argument('--base', default=DEFAULT_BASE,
                        help='What the change is measured against.')
    parser.add_argument('--explain', action='store_true',
                        help='Print why each test class is in the map.')
    parser.add_argument('--command', action='store_true',
                        help='Print the gradle commands that run the map.')
    parser.add_argument('--run', action='store_true',
                        help='Run those commands.')
    parser.add_argument('--population', default=None,
                        help=('The population the commands select, by name. '
                              f'Defaults to the first population declared in '
                              f'{POPULATIONS_FILE}.'))
    parser.add_argument('--gradle', default=GRADLE,
                        help=('The Gradle entry point the commands name. The '
                              'local recipe passes the private wrapper (./gw), '
                              'not the shared ~/.gradle.'))
    args = parser.parse_args(argv)

    # The first push of a branch has no previous revision: the push event
    # carries the zero SHA, which names no commit. It is the absence of a
    # baseline, not a measurement that found nothing - so the map falls back
    # to the default base branch and says so out loud.
    base = args.base
    if _is_zero_revision(base):
        print(
            'test-impact-map: the base is the zero revision — this push has no '
            'previous revision, so the change is measured against the default '
            'base branch instead',
            file=sys.stderr,
        )
        base = DEFAULT_BASE

    # The inventory of the production roots is the map's INPUT, and a broken
    # input is not an empty answer: a malformed line, a duplicate or a root
    # that does not exist would leave the map selecting fewer tests and say
    # nothing about it. The problems are reported, and the run refuses to
    # answer over them.
    if INVENTORY_PROBLEMS:
        print(
            'test-impact-map: the source roots inventory is broken, and the map '
            'cannot answer over it:',
            file=sys.stderr,
        )
        for problem in INVENTORY_PROBLEMS:
            print(f'  {problem}', file=sys.stderr)
        return 2

    try:
        population = args.population or default_population()
        tags = population_tags(population)
    except UnknownPopulation as error:
        print(f'test-impact-map: {error}', file=sys.stderr)
        return 2

    try:
        changed = changed_paths(base) if paths is None else paths
    except UnresolvableBaseRef as error:
        print(f'test-impact-map: {error}', file=sys.stderr)
        return 2

    # Nothing changed AND the head is inside the base: there is no difference
    # to measure. The check comes before the selection, because the selection
    # would answer a different question — and the answer it would give
    # ("this change claims no test class") is the one that reads like a
    # verdict about a change that was already published.
    if not changed and paths is None and base_contains_head(base):
        report_base_contains_head(base)
        return 0

    selected: list[str] = []
    reasons: list[str] = []
    chosen: list[TestClass] = []
    if changed:
        tests = test_classes()
        selected, reasons = map_tests(changed, tests)
        chosen = [test for test in tests if test.qualified_name in selected]
    kept, dropped = select_for_population(chosen, tags)

    for line in dropped:
        print(line, file=sys.stderr)

    if args.explain:
        for reason in reasons:
            print(f'  {reason}', file=sys.stderr)
        print('', file=sys.stderr)

    commands = gradle_commands(kept, population, args.gradle)
    if args.run:
        if not commands:
            report_empty_selection()
            return 0
        for command in commands:
            # `-Pcoverage.enabled=false`: this is the FAST LANE, and the Kover
            # agent is the difference between a signal and a wait — measured on
            # this tree, the instrumented suite is 1241 s and the uninstrumented
            # one 771 s. A run of a SUBSET of the suite measures a coverage
            # number that describes the subset, which is not a measurement
            # anybody can act on; the coverage job is where the measurement
            # belongs.
            #
            # The flag is added HERE and not to the emitted command: `--command`
            # prints the selection for a caller to run, and the caller decides
            # what to run it with (the CI `quick` job adds the same flag). This
            # path RUNS the command, so it decides for itself.
            # `--rerun`: a task whose inputs did not change is UP-TO-DATE, and an
            # UP-TO-DATE test task runs NO test. The caller reads "N class(es)
            # ran", so they have to run — a second pass over the same tree would
            # otherwise report a run that never happened.
            print(' '.join([*command, '--rerun', COVERAGE_OFF]), file=sys.stderr)
            result = subprocess.run(
                [*command, '--rerun', COVERAGE_OFF], cwd=ROOT, check=False,
            )
            if result.returncode != 0:
                return result.returncode
        return 0

    if args.command:
        if not commands:
            report_empty_selection()
            return 0
        for command in commands:
            print(' '.join(command))
        return 0

    for name in selected:
        print(name)
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv[1:]))
