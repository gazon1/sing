#!/usr/bin/env bash
# Pure registry: every gate that needs no JVM and no build output.
#
# IMPORTANT: this file is NO LONGER executed as a script by CI.
# - CI's `static` job calls: sgate run-all
# - check.sh calls: sgate run-all
# - sgate run-all READS this file to get the gate registry, then executes gates.
#
# The gate() function below still works for local use:
#   bash scripts/ci/static-gates.sh --verbose   (runs all gates locally)
#
# A gate cannot exist in one place and be forgotten here — both sgate run-all
# and check.sh consume the same registry.
#
#   gate <blocking|advisory> <name> <command...>
#
# `advisory` is the only way to be non-blocking.  `|| true` is not an alternative:
# Part D of scripts/check-gate-wiring.py rejects it.
#
# THE REGISTRY BELOW IS GENERATED. The gate lines, and the prose that explains
# them, live in sgate/gate_manifest.py — one declaration of where every gate
# runs. The region between the generated markers is rendered from it:
#
#   sgate render-static-gates --write    # rewrite the region
#   sgate render-static-gates --check    # fail if it is stale (it is a gate)
#
# Edit the manifest, not this file. The prose moved with the lines it explains,
# because a comment that says why a gate exists belongs to the declaration of
# that gate, and a declaration kept in two places is two declarations.
set -uo pipefail
# Use BASH_SOURCE[0] (not $0) so cd works correctly both when this file is:
#   1. executed directly  ($0 = /path/to/static-gates.sh)
#   2. sourced           ($0 = bash, BASH_SOURCE[0] = /path/to/static-gates.sh)
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

# ─── Temp dir for all results ────────────────────────────────────────────────
RESULTS_DIR=$(mktemp -d)
trap 'rm -rf "$RESULTS_DIR"' EXIT

# ─── Shared state (written by background workers, read at the end) ───────────
declare -a ALL_NAMES=()     # all gate display names (order of declaration)
declare -A GATE_MODE=()     # name → blocking|advisory
declare -A GATE_RC=()        # name → exit code
declare -A GATE_OUT=()       # name → output file path

# ─── Gate helper ─────────────────────────────────────────────────────────────
# Each invocation starts one background subshell and records its name/mode.
# Output goes to a temp file; exit code is written there too.
gate() {
  local mode=$1 name=$2
  shift 2
  local slug
  slug=$(echo "$name" | sed 's/[^a-zA-Z0-9]/_/g' | tr '[:upper:]' '[:lower:]')

  local out_file="${RESULTS_DIR}/${slug}.out"
  local rc_file="${RESULTS_DIR}/${slug}.rc"

  ALL_NAMES+=("$name")
  GATE_MODE["$name"]=$mode
  GATE_OUT["$name"]=$out_file

  if [[ -n "${GITHUB_ACTIONS:-}" ]]; then
    echo "::group::$name"
  fi

  # Run in subshell so set -e does not kill the driver script.
  # `set +e` inside ensures the command's rc is captured, not propagated.
  (
    set +e
    # The gate scripts import `sgate`, and `sgate` is installed as an editable
    # package — which, on a host with several worktrees, is whichever checkout
    # was installed last. A gate that read another checkout's registry would
    # compare this repository's shell registry with a foreign Python registry
    # and report drift that does not exist. The local `scripts/src` goes first
    # on the path, so every gate below reads *this* checkout's code.
    PYTHONPATH="${PWD}/scripts/src${PYTHONPATH:+:${PYTHONPATH}}" \
      "$@" >"$out_file" 2>&1
    local rc=$?
    echo "$rc" >"$rc_file"
  ) &

  if [[ -n "${GITHUB_ACTIONS:-}" ]]; then
    echo "::endgroup::"
  fi
}

# ─── Wait and report ────────────────────────────────────────────────────────
collect_and_report() {
  local -a FAILED=() WARNED=() PASSED=()

  # Wait for every background subshell to finish.
  # `wait` without arguments waits for all current children.
  while [[ $(jobs -r | wc -l) -gt 0 ]]; do
    sleep 0.1
  done

  # Now read every result file.
  for name in "${ALL_NAMES[@]}"; do
    local slug
    slug=$(echo "$name" | sed 's/[^a-zA-Z0-9]/_/g' | tr '[:upper:]' '[:lower:]')
    local rc_file="${RESULTS_DIR}/${slug}.rc"
    local out_file="${GATE_OUT["$name"]}"
    local mode=${GATE_MODE["$name"]}

    local rc=0
    if [[ -f "$rc_file" ]]; then
      rc=$(cat "$rc_file")
    fi

    if ((rc == 0)); then
      PASSED+=("$name")
    elif [[ $mode == blocking ]]; then
      FAILED+=("$name")
      if [[ -n "${GITHUB_ACTIONS:-}" ]]; then
        echo "::error title=Gate failed::$name (exit $rc)"
      fi
      # Show failure output for blocking gates.  Full output, not a window:
      # unittest's epilogue (stderr) can sit thousands of lines above the
      # block-buffered stdout flush that ends the file, and a head/tail
      # window hid the failing test names in CI (#563).  The 5000-line cap
      # is a runaway guard, not a diagnostic cut.
      if [[ -f "$out_file" ]]; then
        local total_lines
        total_lines=$(wc -l <"$out_file")
        echo "--- $name (exit $rc) ---"
        if ((total_lines > 5000)); then
          head -100 "$out_file"
          echo "… ($((total_lines - 500)) lines omitted) …"
          tail -400 "$out_file"
        else
          cat "$out_file"
        fi
        echo
      fi
    else
      WARNED+=("$name")
      if [[ -n "${GITHUB_ACTIONS:-}" ]]; then
        echo "::warning title=Advisory gate failed::$name"
      fi
    fi
  done

  echo
  echo "gates: ${#PASSED[@]} passed, ${#FAILED[@]} failed, ${#WARNED[@]} advisory-failed"
  for n in "${FAILED[@]}"; do echo "  ❌ $n"; done
  for n in "${WARNED[@]}"; do echo "  ⚠️  $n (advisory)"; done

  if [[ -n ${GITHUB_STEP_SUMMARY:-} ]]; then
    {
      echo "### Static gates"
      echo "${#PASSED[@]} passed · ${#FAILED[@]} failed · ${#WARNED[@]} advisory"
      for n in "${FAILED[@]}"; do echo "- ❌ $n"; done
      for n in "${WARNED[@]}"; do echo "- ⚠️ $n (advisory)"; done
    } >>"$GITHUB_STEP_SUMMARY"
  fi

  ((${#FAILED[@]} == 0))
}

# ─── Gate helpers ────────────────────────────────────────────────────────────
# Multi-command gates defined as exported functions so they can be passed
# as the command to `gate`.  Each must be `export -f` so bash -c sees it.



traceability() {
  python3 -m traceability "$@"
}
export -f traceability

# The actionlint gate, as a named function.
#
# It is a function, not an inline `bash -c` snippet, because the Python registry
# has to name it too: a gate the CLI cannot dispatch is a gate that only one
# surface can run, and the two registries then disagree about what exists.
# `run_all` resolves a command token that names a function defined in this file
# by sourcing the file and calling it — the same way it resolves `traceability`.
github_workflows_valid() {
  command -v shellcheck >/dev/null || {
    echo "shellcheck is not on PATH; actionlint would silently skip its shellcheck pass and lint less than CI does" >&2
    exit 1
  }
  actionlint -shellcheck="$(command -v shellcheck)" .github/workflows/*.yml
}
export -f github_workflows_valid

# The yamllint gate, as a named function, for the same reason.
yaml_is_structurally_valid() {
  git ls-files -z -- '*.yml' '*.yaml' | xargs -0 -r yamllint -c .yamllint.yml
}
export -f yaml_is_structurally_valid

# ─── Registry ────────────────────────────────────────────────────────────────
# All gate calls are INSIDE main() so that sourcing this file (to call one of the
# helper functions: digest_no_double_suffix, adr_dry_run,
# traceability) does NOT execute all gates as a side-effect.
# The `|| [[ $? == 0 ]]` guard at the end of this file ensures main() is NOT called
# when sourced — only when the script runs as a command.
main() {
# ─── The tooling must serve this checkout ─────────────────────────────────────
# A gate run that measures ANOTHER tree is not a gate run that found nothing to
# report: it is green, quiet, and says nothing about the code in front of you.
#
# The `sgate` package is an editable install, so the venv on PATH decides which
# checkout's `scripts/src/sgate` the gate CLI is — and `sgate/repo.py` derives
# the repository root from its own file location, so a foreign CLI reads a
# foreign registry and measures a foreign tree.
#
# Measured on 2026-10-22: a run here reported "41 passed, 0 failed" while
# measuring another worktree, whose registry was three gates shorter than this
# checkout's — and the three that were missing were exactly the ones that
# failed in CI afterwards (the tag catalogue, the issue registry, the
# selectable-text coverage).
#
# So the check comes first, and it is a refusal rather than a warning: a run
# that cannot say which tree it measured has no verdict to give.
if ! python3 scripts/check-gate-tooling-origin.py; then
    echo "" >&2
    echo "the gate CLI does not serve this checkout — the run below would measure" >&2
    echo "another tree. Fix the venv (the message above names the command)." >&2
    return 1
fi
# >>> BEGIN GENERATED: sgate render-static-gates — do not edit by hand >>>
# Build hygiene
gate blocking "version catalog has no literals" sgate version_catalog_has_no_literals
# The heap of a test fork was a literal string in five build scripts, and the
# heap of the Gradle daemon was a literal string in `gradle.properties`. The
# measurement behind them lived in an ADR that no build read and no gate held.
#
# This is the shape the coverage floor had before its declaration was moved to
# the place Kover reads it: a number that nobody can check is a number nobody
# enforces. The record is a file, the build reads it, and this compares every
# test task in the tree with it.
gate blocking "the memory budget is one record" python3 scripts/check-memory-budget.py
# The pinned Kotlin/Gradle/AGP combination is a build contract, not an
# accident of whatever resolved today. The Kotlin Multiplatform compatibility
# guide publishes supported ranges; a version outside that range may still build,
# but a successful build is not proof of upstream support.
#
# The matrix is a file: pinned versions, official evidence, and an explicit
# decision when the combination is outside a published range. This gate keeps
# the record aligned with the version catalog and Gradle wrapper, and requires
# an evidence-backed exception instead of silent drift.
#
# The Kotlin range is not the only constraint on the pair. Each AGP release has
# a minimum Gradle version of its own, and a Gradle/AGP pair can sit inside the
# published Kotlin range and still be refused by AGP. The gate checks that
# minimum separately, from the matrix' own table of them, and a missing table or
# row is missing evidence — it fails rather than passes.
gate blocking "the build toolchain matrix is declared" python3 scripts/check-build-toolchain-matrix.py
gate blocking "room schema integrity" sgate room_schema_integrity
gate blocking "tag entity constructions include nameNormalized" python3 scripts/ci/check-tag-entity-normalized.py
gate blocking "migration index names follow convention" python3 scripts/ci/check-migration-naming.py
# The E2E suite isolates one flow from the next by wiping the app's content
# between flows, and the list of tables that wipe reaches is a list of
# exceptions. Exceptions rot silently: a table added to the Room schema is not a
# row in a document, so the document keeps claiming the wipe reaches the whole
# profile while the code has stopped reaching it — and the next flow finds the
# leftover row and blames the test.
#
# So the schema, the wipe's own list and the inventory document are held to
# each other. A table nobody decided about fails; a table the document names and
# the schema no longer has fails; a table the code wipes and the document calls
# "not profile content" fails.
gate blocking "profile reset inventory is true" python3 scripts/ci/check-profile-reset-inventory.py
gate blocking "settings read by a feature" sgate settings_read_by_a_feature
# What the coverage job promises, in one row.
#
# Three checks read the coverage configuration: the report measures every module
# in it, the floor is declared where Kover reads it, and the timeout covers the
# measured run. They were three shell rows for one subject, and the wrapper runs
# all three and reports every failure rather than the first. The members keep
# their own scripts, tests and controls.
#
gate blocking "the coverage contract holds" python3 scripts/check-coverage-contract.py
# The prose a person cannot copy.
#
# The inventory table in the selectable-text skill says which surfaces render
# their text with a widget that makes it selectable, and which are excluded on
# purpose. The blocking reader of that table is a JVM test, so it cannot be a
# line here — this gate is the half that needs no JVM: it finds the prose that
# no row covers.
#
# It was advisory while the inventory was open: it had to guess what "prose"
# means from the text of a call, and a guess is wrong in more ways than a
# comparison is. The inventory is closed now, so the remaining findings are
# decisions rather than gaps, and the empty list is the assertion.
gate blocking "selectable text coverage" sgate selectable_text_coverage
#
# Workflow + YAML lint, two real tools over the corpus the gates above only
# parse. actionlint checks GitHub Actions *semantics* — expressions, action
# inputs, and script-injection: on 2026-10-15 it flagged adr-gate.yml for
# splicing the attacker-controlled PR title straight into a `run:` block
# (`TITLE="${{ github.event.pull_request.title }}"`), which no in-repo gate
# caught. yamllint re-parses every tracked YAML with ruamel, a stricter parser
# than the PyYAML the duplicate-key gate uses, so a defect one parser accepts
# silently still fails here. Its config (.yamllint.yml) is structure-only: the
# default profile was 213/220 line-length noise, and a gate that is red on the
# day it lands is a gate nobody reads. Both binaries must be on PATH — CI's
# static job installs them (pinned in mise.toml) through
# .github/actions/setup-python-tools; a missing binary is a loud 127, not a
# skip, because an unreachable gate is worse than an absent one.
#
# shellcheck is named explicitly, and its absence is a failure. actionlint
# DISABLES its shellcheck integration when the binary is not found, without
# saying so — so the gate's verdict silently depended on the image: green on a
# developer machine with no shellcheck, red on a runner that has one, same code.
# `command -v` turns that invisibility into a message. One line, because the
# registry parser is a single-line regex: a gate command split across lines is
# read as a command ending in an unterminated quote.
gate blocking "GitHub workflows are valid" github_workflows_valid
gate blocking "YAML is structurally valid" yaml_is_structurally_valid
#
# Markdown links resolve. The gate is scripts/check-doc-links.sh, which wraps
# lychee; the reasoning for the flags it passes lives in that script's header.
#
# It is not a replacement for scripts/check-doc-dead-refs.py, which checks the
# *other* shape of reference — a path inside backticks, and a dated ADR slug
# cited without its `.md`. That script's PATH_RE matches backticks only, so
# Markdown links were never in its scope. This gate is coverage the repository
# did not have.
#
# It is not a replacement because of how the two resolve. lychee resolves a
# relative link against the file that contains it, which is what a Markdown
# reader's editor does. The script resolves against the repository root and
# falls back to matching on basename alone, so a link written one directory too
# high ("../AGENTS.md" from docs/decisions/) still lands on a file of that name
# and is reported as "drift" — a warning, never a failure. Fifteen such links
# sat in ADRs and skills on 2026-10-19, invisible to every gate. They were
# fixed, not accepted.
#
# The binary must be on PATH, for the same reason actionlint needs shellcheck:
# a gate that cannot run looks exactly like a gate that has nothing to report.
# CI installs it pinned (mise.toml holds the version) through
# .github/actions/setup-python-tools.
gate blocking "doc links" sgate doc_links
#
# The DI fixture table says what to hand a Koin definition that takes its
# arguments at runtime. The definition lives in `shared/.../core/di/`, the
# fixture in `desktopApp/.../jvmTest/`, and nothing kept them in step.
#
# On 2026-10-22 `TaskDetailCoordinator` was given a route instead of a
# `TaskId`, the definition was updated, and the fixture was not — so the graph
# could not be created. The test that catches it lives in the full desktop
# suite: an hour of wall clock away on a loaded host, at the very end of the
# work.
#
# This gate reads the same two facts from the sources and compares them without
# a JVM, so it runs in seconds, in the static gates and in the pre-push hook.
# It is a text comparison, so it is a floor and not a proof: it catches a
# definition and a fixture that disagree about which type they are talking
# about, and leaves a value built by a factory function to the runtime test.
gate blocking "DI fixture matches the definitions" sgate di_fixture_matches_the_definitions
#
# The other reference shape: a path inside backticks, and a dated ADR slug
# cited without its `.md`. It was registered in the Python registry with a
# positive control and a green run, and no gate line anywhere invoked it —
# `check-gate-wiring.py` counted it as "wired" because a *comment* in this
# file named the script, and a prose mention is not an invocation. A gate that
# runs on no one reports success forever.
#
# The script resolves against the repository root and falls back to matching on
# basename alone, so a path written one directory too high is reported as
# "drift" — a warning under the default flags, a failure under `--strict`.
# `--strict` is the flag CI uses: drift is a reference pointing at the wrong
# place, and a warning does not stop anything.
gate blocking "doc dead refs" python3 scripts/check-doc-dead-refs.py --strict
# Git exports GIT_DIR (and GIT_WORK_TREE, GIT_INDEX_FILE,
# GIT_COMMON_DIR) to every hook it runs, and those variables override the
# directory a git command was pointed at. A digest computed that way is a
# digest of a tree nobody asked for — and a `git config` in a test's temporary
# repository lands in the shared config of the checkout, which is how
# core.sshCommand was once replaced by a test fixture.
#
# A script that reads a tree that is not its own checkout's root must remove
# those variables from the environment the command inherits.
gate blocking "a git command that reads a tree controls its environment" python3 scripts/check-git-environment.py
# The checkout has to be able to commit, to run its hooks, and to
# keep the SSH connection alive through a long pre-push hook. A bare checkout
# refuses every command, a hooks path that leads nowhere runs no hooks at all,
# and a lost keepalive kills the push after the hook said the tree was clean.
#
# The expected values are written down in config/checkout-invariants.json, and
# scripts/doctor.sh reads the same file to diagnose a checkout that drifted.
gate blocking "the checkout can work" python3 scripts/check-checkout-invariants.py
gate blocking "coverage holes did not grow" sgate coverage_holes_did_not_grow
#
# Server schema
gate blocking "supabase schema is self-consistent" sgate supabase_schema_is_self_consistent
gate blocking "sync allowlist seed matches contract" sgate sync_allowlist_seed_matches_contract
#
# Maestro
gate blocking "maestro selectors valid" sgate maestro_selectors_valid
# The flow catalogue: the flows this repository promises to have, written down.
# A flow deleted without a word leaves the suite smaller and every run green,
# because a suite reports the flows that are left.
gate blocking "maestro flow catalogue is current" sgate maestro_flow_catalogue_is_current
# A new or materially changed flow does not enter a blocking automated
# scope until it is qualified by a bounded repeat run (or explicitly excepted
# with evidence) for its current fingerprint. The gate admits baselined pre-rule
# flows, qualified records in config/docs/maestro-flow-qualification.yaml, and
# evidence-backed exceptions; it never rewrites them.
gate blocking "maestro flows are qualified for blocking scopes" python3 scripts/check-maestro-flow-qualification.py
# The wait budgets: one written number for the screen both UI layers wait for.
# The instrumented suite and the Maestro flows cannot share a constant — separate
# runners — and they drifted: forty-one waits for the same shell carried five
# different timeouts, and the instrumented suite's 8 s is the reason
# `android-device-tests` was red on every run of `main`.
gate blocking "ui wait budgets are consistent" sgate ui_wait_budgets_are_consistent
#
# Workflow semantics. actionlint reads a workflow as YAML plus GitHub's expression
# language; neither knows that in POSIX a pipeline's status is the *last* command's.
# Four CI steps piped, so their failures could not fail them.
gate blocking "workflow steps keep their exit status" sgate workflow_steps_keep_their_exit_status
#
# The `env` context holds the variables a workflow defines — not the runner's
# environment. `${{ env.ANDROID_HOME }}` expands to the empty string, silently,
# and a path built from it names nothing. That is not a theory: the Maestro
# shards failed a release cycle with "emulator binary not found in PATH"
# because the cache paths were written `${{ env.ANDROID_HOME }}/…`.
gate blocking "workflow env context resolves" sgate workflow_env_context_resolves
#
# Releases. `meta` proves a tag was on main with a green CI run; it says nothing
# about whether a release came out of it, nor whether the release that exists
# describes the assets it actually carries. `publish` had never run, so neither
# half had ever been checked by anything.
gate blocking "releases describe themselves" sgate releases_describe_themselves
#
# Provenance and licensing. Both were registered in `_registry.py` with a positive
# control and a sabotage that can fail, and neither had a line here — so `run-all`,
# which reads this file, never ran them. A control for a gate that never executes
# proves nothing about the gate.
gate blocking "pro licence boundary" python3 scripts/check-pro-licence-boundary.py
gate blocking "provenance" python3 scripts/check-provenance.py
#
# ADR references: a prose mention of a dated-ADR slug carries no path, so a moved or
# deleted decision leaves a dangling claim nothing else sees.
gate blocking "adr references are valid" python3 scripts/check-adr-references.py
#
# The Compose stability contract — `config/compose/stability_config.conf` — is
# the only thing that tells the Compose compiler which types are stable. It is
# what makes a list row skip a recomposition when its task did not change.
#
# A name in that file which resolves to no type is not an error for the
# compiler: it matches nothing and is ignored. The contract then says less than
# it appears to say, and the only symptom is that rows keep recomposing — a
# performance fact with no error message attached to it. The second failure is
# quieter still: a contract that no module reads leaves every "stable" claim in
# the repository a claim about a file the compiler never saw.
#
# The gate reads the contract and the sources, and nothing else. It does not
# run the compiler and does not read the compiler's stability report: that
# report is a build artifact, and a gate that depends on build output is the
# fragility this repository already has a gate for.
gate blocking "compose stability contract" python3 scripts/check-compose-stability-config.py
# A step that reads build output must read it after the invocation that
# rewrites it. The traceability step read a stale matrix that way, and the flake
# step would have done it silently.
gate blocking "build-output readers precede the invocations that rewrite them" python3 scripts/check-build-output-readers.py
# One test population per job. A later Gradle invocation re-ran
# :desktopApp:test without -Ptest.tags, and the Gradle default for that flag
# excludes the slow population — the scenario classes were skipped rather than
# executed, and the traceability step reported a target that had produced
# nothing.
gate blocking "gradle invocations keep one test population" python3 scripts/check-gradle-test-population.py
# A test task that reads a tree must declare it as an input, or Gradle
# runs it against a tree it never looked at.
gate blocking "test-task external inputs declared" python3 scripts/check-test-task-inputs.py
# A detekt baseline may shrink, never grow. It never runs detekt: it
# compares the file against git, which is the only claim it can make.
gate blocking "detekt baseline ratchet" python3 scripts/check-baseline-ratchet.py
# Every custom rule has a registration. A rule that is written and never
# registered is a rule that never runs.
gate blocking "detekt rule registry" bash scripts/check-detekt-registrations.sh
# The generated detekt config is the one detekt reads. A stale copy is
# detekt enforcing rules the tree no longer declares.
gate blocking "detekt rules config is current" python3 scripts/gen-detekt-rules-config.py --check
# Every rule the build enforces has a positive control. A rule nobody
# tests is a rule that cannot fire, and the inventory is where that shows.
gate blocking "detekt rule inventory is current" python3 scripts/gen-detekt-rule-table.py --check
# A rule that reports findings must be a rule somebody chose.
# A detekt rule that appears nowhere in detekt.yml runs on detekt's built-in
# default: not off, not misconfigured, simply default-on. Nobody decided it
# applies, and 18 such rules once produced 247 of the 428 baseline entries.
# Two of them were actively wrong. This compares the rules the baseline says
# are reporting against the rules detekt.yml declares.
gate blocking "lint rules are declared decisions" python3 scripts/check-rule-intent.py
# A file-level suppression must say what it is hiding.
# @file:Suppress is the widest tool the language offers: it does not say this
# call is acceptable, it says nothing in this file is checked - including
# every future call nobody has written yet. The reason is written down, or
# the exemption is registered as structural.
gate blocking "file-level suppressions explain themselves" python3 scripts/check-suppression-intent.py
# The server half of the Google OAuth exchange, under test.
#
# The function holds a client secret, redeems a one-time code and stores a
# refresh token, and it is the only half of that exchange that nobody could see
# working. Its three failures — a redirect URI that does not match, a code that
# was already spent, and a call to Google that never came back — used to reach
# the device as one answer: "the connection failed".
#
# The tool is Deno, and it is not on every machine: the gate is skipped where
# Deno is absent, and the skip says so rather than passing quietly.
gate blocking "the edge functions' own tests" deno test infra/supabase/functions/google-oauth-exchange/
#
# A `hideKeyboard` is a BACK keypress when there is no keyboard to hide.
#
# Measured on a phone (2026-10-28): a flow's second `hideKeyboard` dismissed the
# editor dialog, and the run failed on an element the editor was holding. The
# editors are dialogs, so BACK closes them — the command that means "dismiss" and
# the command that means "hide the keyboard" are the same key.
#
# So a `hideKeyboard` follows a text input, one per text input, and never
# follows anything else.
gate blocking "maestro keyboard commands have something to hide" python3 scripts/check-maestro-keyboard-commands.py
#
# A flow that names a pixel is a claim about one display.
#
# Measured on a phone (2026-10-28): the flows that scrolled the settings rail
# by pixel never reached the trailing tabs, and the flows that tapped the menu
# sheet's last item tapped the system navigation bar instead. On the CI
# emulator they are green - a statement about the emulator that reads like a
# statement about the app.
#
# A swipe may be a share of the screen, or the element that scrolls. Both mean
# the same gesture on every display.
gate blocking "maestro flows do not name a pixel" python3 scripts/check-maestro-screen-geometry.py
#
# A seeded title names the row the seed replaces, so it carries no run id.
#
# The runner mints a fresh `${RUN_ID}` on every attempt, and the seed replaces
# the row its title names: `task=${RUN_ID}_MyFixture` therefore names a row that
# has never existed. The seed creates a new task instead of updating the old
# one, and every run leaves its own row behind — the litter the replace-in-place
# rule exists to remove. The failure is reported under the run id too
# (`"r5869995730 PinnedTask2026" is visible`), which is a fixture whose name
# nobody can read.
#
# A title a flow *types* into the editor is the flow's own row and reaches no
# seed, so the run id there stays available. The gate reads `QUERY` lines only.
gate blocking "maestro seeded titles are stable" python3 scripts/check-maestro-seeded-titles.py
# The external-agent feature is desktop-only — the protocol library needs JDK 21, and this project keeps the Android target at JVM_11 bytecode.
gate blocking "the mobile build carries no external-agent code" sgate the_mobile_build_carries_no_external_agent_code
# The gate reads the spec-kit feature specifications and checks that every requirement is traced and every promised check is a file in the tree.
gate blocking "a specification and the tree agree" sgate a_specification_and_the_tree_agree
# The flows are in Maestro/flows; the lint was added with the hideKeyboard fix.
gate blocking "hideKeyboard follows an input" sgate hidekeyboard_follows_an_input
# The conventions carry the number; this gate holds it to the tag, and holds a smoke shard to costing no more than a full-suite shard.
gate blocking "maestro smoke suite matches the doc" sgate maestro_smoke_suite_matches_the_doc
# A touch target is 48 dp, and the order of the modifier chain decides whether a fixed size caps the hit area or only shapes the picture: the expansion has to come before the size.
gate blocking "touch targets meet minimum" python3 scripts/check-touch-targets.py
# The profiles file names what a run is, and this compares the name with the tasks the repository actually runs.
gate blocking "the test profiles agree with the repository" sgate the_test_profiles_agree_with_the_repository
# <<< END GENERATED: sgate render-static-gates >>>

# ─── Collect all results and report ─────────────────────────────────────────
collect_and_report
}  # end main()

# Guard: run main() ONLY when this script is executed directly (not sourced).
# When sourced (e.g. by sgate run-all to call helper functions like
# digest_no_double_suffix), only function definitions are loaded.
# STATIC_GATES_SOURCED=1 signals "load only, don't run gates".
if [[ "${STATIC_GATES_SOURCED:-}" != "1" ]]; then
  main "$@"
fi
