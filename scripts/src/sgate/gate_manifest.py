"""sgate.gate_manifest — one table of placements for every gate.

The gates themselves are declared in ``sgate.commands._registry.GATES``: that is
the manifest — a gate's name, its mode, and how it is dispatched. What this
module holds is the other half of the declaration, the part that used to be
scattered over three tables and one shell file:

``scripts/ci/static-gates.sh``
    the gate lines ``sgate run-all`` reads, and what CI's ``static`` job runs;
``NOT_RUN_IN_STATIC``
    the gates that are deliberately not a line in that file, each with the place
    that runs it instead;
the membership of the cluster gates
    which gates run through a wrapper — inferred, until now, by reading the
    wrapper's source with a regex.

All three are the same fact: *where does this gate run?* One table answers it.

Why the table is not the shell file
-----------------------------------
The shell file was a second registry: 32 gate lines carrying a name, a mode and
a command that ``_registry.GATES`` already carried. Drift was possible, and
a check that proved two declarations agree stood in for removing the second
one. The shell file is now
a *generated* artifact: ``scripts/ci/static-gates.sh`` holds a generated
region, and ``sgate render-static-gates --write`` rewrites it. The prose that
explained each gate moved here with it: a comment above a gate line is part of
the declaration, and a declaration in two places is two declarations.

The cluster membership
----------------------
Three gates run through a cluster wrapper — one gate that runs several checks
and reports every failure, not the first. ``CLUSTERS`` declares the
membership. The two wrappers that were governance over other gates are gone
(issue #3350); their members are gates of their own again.

ADR: docs/decisions/2026-10-21-one-manifest-and-one-placement-table.md
"""
from __future__ import annotations

from dataclasses import dataclass
from enum import StrEnum


class GateMode(StrEnum):
    """Whether a gate failure blocks the pipeline or is only advisory."""

    BLOCKING = "blocking"
    ADVISORY = "advisory"


class PlacementKind(StrEnum):
    """Where a gate runs."""

    STATIC = "static"        # a line in scripts/ci/static-gates.sh
    CLUSTER = "cluster"      # runs through a cluster wrapper
    ELSEWHERE = "elsewhere"  # runs somewhere else, named by tracked_by


@dataclass(frozen=True, slots=True)
class Placement:
    """Where one gate runs.

    A reason in prose rots: the step it names gets renamed and the sentence
    still reads exactly as it did. ``tracked_by`` is the pointer that resolves —
    a path, and for a workflow the *name of a step*.
    """

    kind: PlacementKind
    #: The command the shell registry runs (STATIC).
    command: str = ""
    #: The prose rendered above the gate line (STATIC).
    note: str = ""
    #: The cluster gate that runs this one (CLUSTER).
    cluster: str = ""
    #: Why this gate is not a line in the shell registry (ELSEWHERE).
    reason: str = ""
    #: The pointer that resolves — a path, or a workflow step name (ELSEWHERE).
    tracked_by: str = ""


#: The cluster gates: the wrapper, and the gates it runs.
#:
#: A wrapper is one gate line that runs several checks and reports every
#: failure, not the first. Only the coverage contract still has one: the other
#: two wrappers were governance over other gates and are gone, and their
#: members are gates of their own again.
CLUSTERS: dict[str, tuple[str, ...]] = {
    "the coverage contract holds": (
        "coverage floor declaration",
        "coverage task list",
        "coverage timeout",
    ),
}


#: Where every registered gate runs. One entry per gate, keyed by display name.
#:
#: The keys are the gate names, so this table and ``_registry.GATES`` are joined
#: by name — and a name in one and not the other is a gate nobody can place.
PLACEMENTS: dict[str, Placement] = {
    
    "version catalog has no literals": Placement(
        kind=PlacementKind.STATIC,
        command='sgate version_catalog_has_no_literals',
        note="""Build hygiene""",
    ),
    
    
    "declared dependencies are used": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason="""Resolving Gradle configurations is a Gradle run: the check asks
Gradle which files each configuration resolved and reads the jars for the
package roots they contribute. That is minutes of the PR lane for a question
that does not change between two commits — a dependency that was unused
yesterday is still unused today, and nobody reads the answer between them.
The nightly run owns it, and a person can ask for it on demand.""",
        tracked_by=".github/workflows/ci.yml#Declared dependencies are used",
    ),
    
    
    "the memory budget is one record": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-memory-budget.py',
        note="""The heap of a test fork was a literal string in five build scripts, and the
heap of the Gradle daemon was a literal string in `gradle.properties`. The
measurement behind them lived in an ADR that no build read and no gate held.

This is the shape the coverage floor had before its declaration was moved to
the place Kover reads it: a number that nobody can check is a number nobody
enforces. The record is a file, the build reads it, and this compares every
test task in the tree with it.""",
    ),
    "the build toolchain matrix is declared": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-build-toolchain-matrix.py',
        note="""The pinned Kotlin/Gradle/AGP combination is a build contract, not an
accident of whatever resolved today. The Kotlin Multiplatform compatibility
guide publishes supported ranges; a version outside that range may still build,
but a successful build is not proof of upstream support.

The matrix is a file: pinned versions, official evidence, and an explicit
decision when the combination is outside a published range. This gate keeps
the record aligned with the version catalog and Gradle wrapper, and requires
an evidence-backed exception instead of silent drift.

The Kotlin range is not the only constraint on the pair. Each AGP release has
a minimum Gradle version of its own, and a Gradle/AGP pair can sit inside the
published Kotlin range and still be refused by AGP. The gate checks that
minimum separately, from the matrix' own table of them, and a missing table or
row is missing evidence — it fails rather than passes.""",
    ),
    "room schema integrity": Placement(
        kind=PlacementKind.STATIC,
        command='sgate room_schema_integrity',
    ),
    "tag entity constructions include nameNormalized": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/ci/check-tag-entity-normalized.py',
    ),
    "migration index names follow convention": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/ci/check-migration-naming.py',
    ),
    
    
    "profile reset inventory is true": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/ci/check-profile-reset-inventory.py',
        note="""The E2E suite isolates one flow from the next by wiping the app's content
between flows, and the list of tables that wipe reaches is a list of
exceptions. Exceptions rot silently: a table added to the Room schema is not a
row in a document, so the document keeps claiming the wipe reaches the whole
profile while the code has stopped reaching it — and the next flow finds the
leftover row and blames the test.

So the schema, the wipe's own list and the inventory document are held to
each other. A table nobody decided about fails; a table the document names and
the schema no longer has fails; a table the code wipes and the document calls
"not profile content" fails.""",
    ),
    
    
    "unwired surfaces": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason=(
            "a person runs it when the wiring changes: `python3 scripts/"
            "find-unwired-surfaces.py`. The scan reads every Kotlin file in the tree "
            "and cost 140 s of runner time on every push — the price of a ratchet "
            "nobody read in the run it was paid for. The gate is still a gate: it "
            "still reports the count and still compares it with the floor, and a "
            "person who wires something runs it and writes the new floor down."
        ),
        tracked_by="scripts/find-unwired-surfaces.py",
    ),
    "settings read by a feature": Placement(
        kind=PlacementKind.STATIC,
        command='sgate settings_read_by_a_feature',
    ),
    "coverage task list": Placement(
        kind=PlacementKind.CLUSTER,
        cluster="the coverage contract holds",
        note="""The coverage report measures every module that is in it.

The list of test tasks that feed the aggregated report is written by hand,
in the root build script. A module added to the build is not added to that
list, so its tests never run in the coverage job — and a module whose
classes ARE in the denominator is then scored as 0% covered, which reads
like a coverage problem and is a measurement one.
""",
    ),
    "coverage floor declaration": Placement(
        kind=PlacementKind.CLUSTER,
        cluster="the coverage contract holds",
        note="""The coverage floor is declared where Kover reads it.

The app coverage floors lived in the root build script for months, in a
`plugins.withId("…kover")` block that never executed — the root project has
no Kover extension to configure, so the floors were evaluated by no task.
The declaration now lives in settings.gradle.kts, and this gate is what
stops it from moving back.
""",
    ),
    "coverage timeout": Placement(
        kind=PlacementKind.CLUSTER,
        cluster="the coverage contract holds",
        note="""The timeout covers the run it was set for.

The instrumented coverage run takes 37 minutes on the development host and
longer on a CI runner, and the job's timeout was a literal that nobody
compared with that number. This gate reads the measured cost and the
timeout and says so when the timeout cannot cover the measurement — before
the job is killed at the moment it was about to report.
""",
    ),
    "the coverage contract holds": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-coverage-contract.py',
        note="""What the coverage job promises, in one row.

Three checks read the coverage configuration: the report measures every module
in it, the floor is declared where Kover reads it, and the timeout covers the
measured run. They were three shell rows for one subject, and the wrapper runs
all three and reports every failure rather than the first. The members keep
their own scripts, tests and controls.
""",
    ),
    "selectable text coverage": Placement(
        kind=PlacementKind.STATIC,
        command='sgate selectable_text_coverage',
        note="""The prose a person cannot copy.

The inventory table in the selectable-text skill says which surfaces render
their text with a widget that makes it selectable, and which are excluded on
purpose. The blocking reader of that table is a JVM test, so it cannot be a
line here — this gate is the half that needs no JVM: it finds the prose that
no row covers.

It was advisory while the inventory was open: it had to guess what "prose"
means from the text of a call, and a guess is wrong in more ways than a
comparison is. The inventory is closed now, so the remaining findings are
decisions rather than gaps, and the empty list is the assertion."""),
    
    
    
    
    "GitHub workflows are valid": Placement(
        kind=PlacementKind.STATIC,
        command='github_workflows_valid',
        note="""
Workflow + YAML lint, two real tools over the corpus the gates above only
parse. actionlint checks GitHub Actions *semantics* — expressions, action
inputs, and script-injection: on 2026-10-15 it flagged adr-gate.yml for
splicing the attacker-controlled PR title straight into a `run:` block
(`TITLE="${{ github.event.pull_request.title }}"`), which no in-repo gate
caught. yamllint re-parses every tracked YAML with ruamel, a stricter parser
than the PyYAML the duplicate-key gate uses, so a defect one parser accepts
silently still fails here. Its config (.yamllint.yml) is structure-only: the
default profile was 213/220 line-length noise, and a gate that is red on the
day it lands is a gate nobody reads. Both binaries must be on PATH — CI's
static job installs them (pinned in mise.toml) through
.github/actions/setup-python-tools; a missing binary is a loud 127, not a
skip, because an unreachable gate is worse than an absent one.

shellcheck is named explicitly, and its absence is a failure. actionlint
DISABLES its shellcheck integration when the binary is not found, without
saying so — so the gate's verdict silently depended on the image: green on a
developer machine with no shellcheck, red on a runner that has one, same code.
`command -v` turns that invisibility into a message. One line, because the
registry parser is a single-line regex: a gate command split across lines is
read as a command ending in an unterminated quote.""",
    ),
    "YAML is structurally valid": Placement(
        kind=PlacementKind.STATIC,
        command='yaml_is_structurally_valid',
    ),
    "doc links": Placement(
        kind=PlacementKind.STATIC,
        command='sgate doc_links',
        note="""
Markdown links resolve. The gate is scripts/check-doc-links.sh, which wraps
lychee; the reasoning for the flags it passes lives in that script's header.

It is not a replacement for scripts/check-doc-dead-refs.py, which checks the
*other* shape of reference — a path inside backticks, and a dated ADR slug
cited without its `.md`. That script's PATH_RE matches backticks only, so
Markdown links were never in its scope. This gate is coverage the repository
did not have.

It is not a replacement because of how the two resolve. lychee resolves a
relative link against the file that contains it, which is what a Markdown
reader's editor does. The script resolves against the repository root and
falls back to matching on basename alone, so a link written one directory too
high ("../AGENTS.md" from docs/decisions/) still lands on a file of that name
and is reported as "drift" — a warning, never a failure. Fifteen such links
sat in ADRs and skills on 2026-10-19, invisible to every gate. They were
fixed, not accepted.

The binary must be on PATH, for the same reason actionlint needs shellcheck:
a gate that cannot run looks exactly like a gate that has nothing to report.
CI installs it pinned (mise.toml holds the version) through
.github/actions/setup-python-tools.""",
    ),
    
    "DI fixture matches the definitions": Placement(
        kind=PlacementKind.STATIC,
        command='sgate di_fixture_matches_the_definitions',
        note="""
The DI fixture table says what to hand a Koin definition that takes its
arguments at runtime. The definition lives in `shared/.../core/di/`, the
fixture in `desktopApp/.../jvmTest/`, and nothing kept them in step.

On 2026-10-22 `TaskDetailCoordinator` was given a route instead of a
`TaskId`, the definition was updated, and the fixture was not — so the graph
could not be created. The test that catches it lives in the full desktop
suite: an hour of wall clock away on a loaded host, at the very end of the
work.

This gate reads the same two facts from the sources and compares them without
a JVM, so it runs in seconds, in the static gates and in the pre-push hook.
It is a text comparison, so it is a floor and not a proof: it catches a
definition and a fixture that disagree about which type they are talking
about, and leaves a value built by a factory function to the runtime test.""",
    ),
    "doc dead refs": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-doc-dead-refs.py --strict',
        note="""
The other reference shape: a path inside backticks, and a dated ADR slug
cited without its `.md`. It was registered in the Python registry with a
positive control and a green run, and no gate line anywhere invoked it —
`check-gate-wiring.py` counted it as "wired" because a *comment* in this
file named the script, and a prose mention is not an invocation. A gate that
runs on no one reports success forever.

The script resolves against the repository root and falls back to matching on
basename alone, so a path written one directory too high is reported as
"drift" — a warning under the default flags, a failure under `--strict`.
`--strict` is the flag CI uses: drift is a reference pointing at the wrong
place, and a warning does not stop anything.""",
    ),
    
    
    
    "a git command that reads a tree controls its environment": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-git-environment.py',
        note="""Git exports GIT_DIR (and GIT_WORK_TREE, GIT_INDEX_FILE,
GIT_COMMON_DIR) to every hook it runs, and those variables override the
directory a git command was pointed at. A digest computed that way is a
digest of a tree nobody asked for — and a `git config` in a test's temporary
repository lands in the shared config of the checkout, which is how
core.sshCommand was once replaced by a test fixture.

A script that reads a tree that is not its own checkout's root must remove
those variables from the environment the command inherits.""",
    ),
    "the checkout can work": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-checkout-invariants.py',
        note="""The checkout has to be able to commit, to run its hooks, and to
keep the SSH connection alive through a long pre-push hook. A bare checkout
refuses every command, a hooks path that leads nowhere runs no hooks at all,
and a lost keepalive kills the push after the hook said the tree was clean.

The expected values are written down in config/checkout-invariants.json, and
scripts/doctor.sh reads the same file to diagnose a checkout that drifted.""",
    ),
    
    
    
    
    "coverage holes did not grow": Placement(
        kind=PlacementKind.STATIC,
        command='sgate coverage_holes_did_not_grow',
    ),
    "supabase schema is self-consistent": Placement(
        kind=PlacementKind.STATIC,
        command='sgate supabase_schema_is_self_consistent',
        note="""
Server schema""",
    ),
    "sync allowlist seed matches contract": Placement(
        kind=PlacementKind.STATIC,
        command='sgate sync_allowlist_seed_matches_contract',
    ),
    "maestro selectors valid": Placement(
        kind=PlacementKind.STATIC,
        command='sgate maestro_selectors_valid',
        note="""
Maestro""",
    ),
    "maestro flow catalogue is current": Placement(
        kind=PlacementKind.STATIC,
        command='sgate maestro_flow_catalogue_is_current',
        note="""The flow catalogue: the flows this repository promises to have, written down.
A flow deleted without a word leaves the suite smaller and every run green,
because a suite reports the flows that are left.""",
    ),

    "maestro flows are qualified for blocking scopes": Placement(
        kind=PlacementKind.STATIC,
        command="python3 scripts/check-maestro-flow-qualification.py",
        note="""A new or materially changed flow does not enter a blocking automated
scope until it is qualified by a bounded repeat run (or explicitly excepted
with evidence) for its current fingerprint. The gate admits baselined pre-rule
flows, qualified records in config/docs/maestro-flow-qualification.yaml, and
evidence-backed exceptions; it never rewrites them.""",
    ),
    "ui wait budgets are consistent": Placement(
        kind=PlacementKind.STATIC,
        command='sgate ui_wait_budgets_are_consistent',
        note="""The wait budgets: one written number for the screen both UI layers wait for.
The instrumented suite and the Maestro flows cannot share a constant — separate
runners — and they drifted: forty-one waits for the same shell carried five
different timeouts, and the instrumented suite's 8 s is the reason
`android-device-tests` was red on every run of `main`.""",
    ),
    
    "workflow steps keep their exit status": Placement(
        kind=PlacementKind.STATIC,
        command='sgate workflow_steps_keep_their_exit_status',
        note="""
Workflow semantics. actionlint reads a workflow as YAML plus GitHub's expression
language; neither knows that in POSIX a pipeline's status is the *last* command's.
Four CI steps piped, so their failures could not fail them.""",
    ),
    "workflow env context resolves": Placement(
        kind=PlacementKind.STATIC,
        command='sgate workflow_env_context_resolves',
        note="""
The `env` context holds the variables a workflow defines — not the runner's
environment. `${{ env.ANDROID_HOME }}` expands to the empty string, silently,
and a path built from it names nothing. That is not a theory: the Maestro
shards failed a release cycle with "emulator binary not found in PATH"
because the cache paths were written `${{ env.ANDROID_HOME }}/…`.""",
    ),
    "releases describe themselves": Placement(
        kind=PlacementKind.STATIC,
        command='sgate releases_describe_themselves',
        note="""
Releases. `meta` proves a tag was on main with a green CI run; it says nothing
about whether a release came out of it, nor whether the release that exists
describes the assets it actually carries. `publish` had never run, so neither
half had ever been checked by anything.""",
    ),
    "pro licence boundary": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-pro-licence-boundary.py',
        note="""
Provenance and licensing. Both were registered in `_registry.py` with a positive
control and a sabotage that can fail, and neither had a line here — so `run-all`,
which reads this file, never ran them. A control for a gate that never executes
proves nothing about the gate.""",
    ),
    "provenance": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-provenance.py',
    ),
    "adr references are valid": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-adr-references.py',
        note="""
ADR references: a prose mention of a dated-ADR slug carries no path, so a moved or
deleted decision leaves a dangling claim nothing else sees.""",
    ),
    
    "compose stability contract": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-compose-stability-config.py',
        note="""
The Compose stability contract — `config/compose/stability_config.conf` — is
the only thing that tells the Compose compiler which types are stable. It is
what makes a list row skip a recomposition when its task did not change.

A name in that file which resolves to no type is not an error for the
compiler: it matches nothing and is ignored. The contract then says less than
it appears to say, and the only symptom is that rows keep recomposing — a
performance fact with no error message attached to it. The second failure is
quieter still: a contract that no module reads leaves every "stable" claim in
the repository a claim about a file the compiler never saw.

The gate reads the contract and the sources, and nothing else. It does not
run the compiler and does not read the compiler's stability report: that
report is a build artifact, and a gate that depends on build output is the
fragility this repository already has a gate for.""",
    ),
    # ── Promoted members ───────────────────────────────────────────────────────
    # They ran through a wrapper gate. The wrapper is gone, and each of them is
    # a gate of its own again: one line, one check, one failure to read.
    "build-output readers precede the invocations that rewrite them": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-build-output-readers.py',
        note="""A step that reads build output must read it after the invocation that
rewrites it. The traceability step read a stale matrix that way, and the flake
step would have done it silently.""",
    ),
    "gradle invocations keep one test population": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-gradle-test-population.py',
        note="""One test population per job. A later Gradle invocation re-ran
:desktopApp:test without -Ptest.tags, and the Gradle default for that flag
excludes the slow population — the scenario classes were skipped rather than
executed, and the traceability step reported a target that had produced
nothing.""",
    ),
    "test-task external inputs declared": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-test-task-inputs.py',
        note="""A test task that reads a tree must declare it as an input, or Gradle
runs it against a tree it never looked at.""",
    ),
    "detekt baseline ratchet": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-baseline-ratchet.py',
        note="""A detekt baseline may shrink, never grow. It never runs detekt: it
compares the file against git, which is the only claim it can make.""",
    ),
    "detekt rule registry": Placement(
        kind=PlacementKind.STATIC,
        command='bash scripts/check-detekt-registrations.sh',
        note="""Every custom rule has a registration. A rule that is written and never
registered is a rule that never runs.""",
    ),
    "detekt rules config is current": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/gen-detekt-rules-config.py --check',
        note="""The generated detekt config is the one detekt reads. A stale copy is
detekt enforcing rules the tree no longer declares.""",
    ),
    "detekt rule inventory is current": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/gen-detekt-rule-table.py --check',
        note="""Every rule the build enforces has a positive control. A rule nobody
tests is a rule that cannot fire, and the inventory is where that shows.""",
    ),
    "lint rules are declared decisions": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-rule-intent.py',
        note="""A rule that reports findings must be a rule somebody chose.
A detekt rule that appears nowhere in detekt.yml runs on detekt's built-in
default: not off, not misconfigured, simply default-on. Nobody decided it
applies, and 18 such rules once produced 247 of the 428 baseline entries.
Two of them were actively wrong. This compares the rules the baseline says
are reporting against the rules detekt.yml declares.""",
    ),
    "file-level suppressions explain themselves": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-suppression-intent.py',
        note="""A file-level suppression must say what it is hiding.
@file:Suppress is the widest tool the language offers: it does not say this
call is acceptable, it says nothing in this file is checked - including
every future call nobody has written yet. The reason is written down, or
the exemption is registered as structural.""",
    ),

    # ── Not a line in the shell registry ───────────────────────────────────────
    # Each of these runs somewhere else, and the place is named. A gate that
    # runs on no one reports success forever, so the reason is not decoration:
    # it says which surface runs it.
    
    "flaky tests are acknowledged": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason=(
            "CI runs it as a step of the `tests` job, after the JUnit XML it reads "
            "exists: `python3 scripts/check-flaky-tests.py --current shared/build/"
            "test-results/jvmTest`. It cannot be a gate line: the static job runs "
            "before any test has run, so the directory it reads does not exist."
        ),
        tracked_by=".github/workflows/ci.yml#Late flake pass (advisory)",
    ),
    "gate scripts' own unit tests": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason=(
            "CI runs them as a step of the `Gate tooling` job: "
            "`python3 scripts/run-gate-tests.py`, which writes the JUnit XML the "
            "job publishes as an artifact. The suite is about the gates, not about "
            "the app, so it belongs beside the gates and not behind the JVM "
            "tests."
        ),
        tracked_by=".github/workflows/ci.yml#Gate scripts' own unit tests",
    ),
    "the edge functions' own tests": Placement(
        kind=PlacementKind.STATIC,
        command="deno test infra/supabase/functions/google-oauth-exchange/",
        note="""The server half of the Google OAuth exchange, under test.

The function holds a client secret, redeems a one-time code and stores a
refresh token, and it is the only half of that exchange that nobody could see
working. Its three failures — a redirect URI that does not match, a code that
was already spent, and a call to Google that never came back — used to reach
the device as one answer: "the connection failed".

The tool is Deno, and it is not on every machine: the gate is skipped where
Deno is absent, and the skip says so rather than passing quietly.""",
    ),
    "instrumented test floor": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason=(
            "CI runs it in android-device-tests.yml, the only job with an emulator. It "
            "needs the instrumented XML that job produces."
        ),
        tracked_by=".github/workflows/android-device-tests.yml#Check the instrumented suite's floor",
    ),
    "maestro keyboard commands have something to hide": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-maestro-keyboard-commands.py',
        note="""
A `hideKeyboard` is a BACK keypress when there is no keyboard to hide.

Measured on a phone (2026-10-28): a flow's second `hideKeyboard` dismissed the
editor dialog, and the run failed on an element the editor was holding. The
editors are dialogs, so BACK closes them — the command that means "dismiss" and
the command that means "hide the keyboard" are the same key.

So a `hideKeyboard` follows a text input, one per text input, and never
follows anything else.""",
    ),
    "maestro flows do not name a pixel": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-maestro-screen-geometry.py',
        note="""
A flow that names a pixel is a claim about one display.

Measured on a phone (2026-10-28): the flows that scrolled the settings rail
by pixel never reached the trailing tabs, and the flows that tapped the menu
sheet's last item tapped the system navigation bar instead. On the CI
emulator they are green - a statement about the emulator that reads like a
statement about the app.

A swipe may be a share of the screen, or the element that scrolls. Both mean
the same gesture on every display.""",
    ),
    "maestro seeded titles are stable": Placement(
        kind=PlacementKind.STATIC,
        command='python3 scripts/check-maestro-seeded-titles.py',
        note="""
A seeded title names the row the seed replaces, so it carries no run id.

The runner mints a fresh `${RUN_ID}` on every attempt, and the seed replaces
the row its title names: `task=${RUN_ID}_MyFixture` therefore names a row that
has never existed. The seed creates a new task instead of updating the old
one, and every run leaves its own row behind — the litter the replace-in-place
rule exists to remove. The failure is reported under the run id too
(`"r5869995730 PinnedTask2026" is visible`), which is a fixture whose name
nobody can read.

A title a flow *types* into the editor is the flow's own row and reaches no
seed, so the run id there stays available. The gate reads `QUERY` lines only.""",
    ),
    "a pull request carries the review of an agent": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason=(
            "CI runs it as the `Agent review` job of ci.yml, on the pull request and on "
            "the comments it carries: the review is a comment, and a comment arrives "
            "after the pull request was opened. It asks GitHub about a pull request, so "
            "there is nothing for it to read in a checkout — a local run would have "
            "nothing to read and would say so."
        ),
        tracked_by=".github/workflows/ci.yml#The review the agent left on the pull request",
    ),
    "maestro results are within the floor": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason=(
            "CI runs it as the `maestro-results` job of e2e.yml, after the shards: it "
            "reads the JUnit XML the run wrote, and that XML does not exist until a "
            "shard has run. It runs on the shards' combined reports rather than "
            "inside a shard, because the floor in "
            "config/docs/maestro-failure-floor.txt is a number for the whole suite — "
            "a gate that ran inside one of the four nightly shards would measure a "
            "quarter of the suite against the whole suite's floor, and pass on debt "
            "it could not see."
        ),
        tracked_by=".github/workflows/e2e.yml#Maestro results gate",
    ),
    "rebase compiles": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason=(
            "CI runs it as a step of the `tests` job, after the Gradle invocation it "
            "compiles: it needs the build output to exist."
        ),
        tracked_by=".github/workflows/ci.yml#Post-rebase DI compile",
    ),
    "test runs": Placement(
        kind=PlacementKind.ELSEWHERE,
        reason=(
            "CI runs it as a step of the `tests` job, against the JUnit XML that "
            "Gradle has just written, with the run stamp the job records before it "
            "starts. A gate line would read a directory that does not exist yet."
        ),
        tracked_by=".github/workflows/ci.yml#Executed test counts",
    ),
    
    
        'the mobile build carries no external-agent code': Placement(
            kind=PlacementKind.STATIC,
            command="sgate the_mobile_build_carries_no_external_agent_code",
            note=(
                'The external-agent feature is desktop-only — the protocol library needs JDK 21, and this project keeps the Android target at JVM_11 bytecode.'
            ),
        ),
        'a specification and the tree agree': Placement(
            kind=PlacementKind.STATIC,
            command="sgate a_specification_and_the_tree_agree",
            note=(
                'The gate reads the spec-kit feature specifications and checks that every requirement is traced and every promised check is a file in the tree.'
            ),
        ),
        'hideKeyboard follows an input': Placement(
            kind=PlacementKind.STATIC,
            command="sgate hidekeyboard_follows_an_input",
            note=(
                'The flows are in Maestro/flows; the lint was added with the hideKeyboard fix.'
            ),
        ),
        'maestro smoke suite matches the doc': Placement(
            kind=PlacementKind.STATIC,
            command="sgate maestro_smoke_suite_matches_the_doc",
            note=(
                'The conventions carry the number; this gate holds it to the tag, and holds a smoke shard to costing no more than a full-suite shard.'
            ),
        ),
        'touch targets meet minimum': Placement(
            kind=PlacementKind.STATIC,
            command="python3 scripts/check-touch-targets.py",
            note=(
                'A touch target is 48 dp, and the order of the modifier chain decides '
                'whether a fixed size caps the hit area or only shapes the picture: '
                'the expansion has to come before the size.'
            ),
        ),
        'the test profiles agree with the repository': Placement(
            kind=PlacementKind.STATIC,
            command="sgate the_test_profiles_agree_with_the_repository",
            note=(
                'The profiles file names what a run is, and this compares the name with the tasks the repository actually runs.'
            ),
        ),
}

#: The gates that are deliberately NOT a line in ``scripts/ci/static-gates.sh``.
#:
#: A view over :data:`PLACEMENTS`, not a second table: the entries and their
#: reasons live in one place, and this is the subset of them that runs
#: elsewhere. A gate with no placement at all is a gate nobody can find.
NOT_RUN_IN_STATIC: dict[str, Placement] = {
    name: placement
    for name, placement in PLACEMENTS.items()
    if placement.kind is PlacementKind.ELSEWHERE
}


def static_placements() -> list[tuple[str, Placement]]:
    """The gates that are a line in the shell registry, in registry order."""
    return [
        (name, placement)
        for name, placement in PLACEMENTS.items()
        if placement.kind is PlacementKind.STATIC
    ]


def comment_lines(note: str) -> list[str]:
    """A note as the shell registry spells it: every line is a comment.

    The marker is added here and only here. A note that has to remember to
    carry its own ``#`` is a note that one day does not — and a note without
    the marker is not a comment but a command: the shell registry is a shell
    file, and the shell reads the prose above a gate line as much as a person
    does. The result was a registry that ran ``The`` as a command and still
    reported every gate as passed.
    """
    return [f"# {line}".rstrip() for line in note.split("\n")]


def render_static_registry(modes: dict[str, str]) -> str:
    """The gate lines of ``scripts/ci/static-gates.sh``, generated.

    ``modes`` maps a gate name to its mode (``blocking`` / ``advisory``); the
    mode belongs to the gate, not to its placement, so it is read from the
    manifest rather than stored twice.

    The prose above each gate line is part of the declaration and travels with
    it: a comment that explains why a gate exists is not decoration around a
    registry entry, it is the reason the entry exists.
    """
    lines: list[str] = []
    for name, placement in static_placements():
        if placement.note:
            lines.extend(comment_lines(placement.note))
        lines.append(f'gate {modes[name]} "{name}" {placement.command}')
    return "\n".join(lines) + "\n"
