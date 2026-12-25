# Registering a gate

**What this file is:** the order in which a gate is declared. A gate lives in
three places, and each of them answers a different question; reading them in
the wrong order is how a gate ends up in CI and missing locally, or the other
way round.

| Where | The question it answers |
|---|---|
| `.github/workflows/ci.yml` — a step in the `static` job | *Where* it runs in CI |
| `hk.pkl` — a `gate: <name>` step | *Where* it runs locally |
| `scripts/tests/test_check_<name>.py` | *That* it can fail: a case that plants the defect it exists to catch |

Without the third, a gate nobody has seen fail is a gate that is green by
accident.

There is no registry and nothing is generated: both surfaces are written by
hand, so a gate that lives on one and is forgotten on the other is a defect the
review has to catch. CI owns its own orchestration, and `hk.pkl` owns the
local selection (ADR
`docs/decisions/2026-12-04-ci-declares-its-own-checks.md`).

## 1. The script — `scripts/check-<name>.py`

Click, not argparse; a `--quiet` flag; distinct exit codes (0 clean, 1 findings,
2 = the tool could not read its input). Its own unit test goes to
`scripts/tests/test_check_<name>.py`.

## 2. The CI step — `.github/workflows/ci.yml`

```yaml
- name: My gate says something
  run: python3 scripts/check-my-gate.py --quiet
```

The `static` job is the CI declaration: one readable step per retained check,
and no step calls a runner. A step that needs a binary (actionlint, yamllint,
lychee) calls it directly — the actionlint step passes the shellcheck binary
explicitly, because actionlint disables that pass without saying so.

## 3. The local step — `hk.pkl`

```pkl
["gate: my gate says something"] {
  exclusive = true
  check = "python3 scripts/check-my-gate.py --quiet"
}
```

`exclusive = true`: the steps run one after another, so the loop does not
start fifty interpreters at once, and a failure is the failure of the step that
found it. A step without a `profiles` line runs in every lane — `full`,
`affected` and `fast` — so the gate is part of the local loop whatever the
lane is.

## 4. The test

```bash
python3 scripts/tests/test_check_my_gate.py
```

## 5. A check that is not about the application

A check about the RELEASE pipeline is not an application invariant, and putting it
in the static lane makes every unrelated pull request depend on release
bookkeeping. Such a check is declared where the thing it judges lives:

- the release being published is checked in `.github/workflows/release.yml`, in
  the job that stages it (`publish`), against the files the release is made of:
  `python3 scripts/check-release-tags.py --dist dist --tag "$GITHUB_REF_NAME"`;
- a committed record of past releases is checked where that record changes. The
  snapshot check runs in CI only when `config/docs/releases-snapshot.json`
  changed, so a pull request that does not touch it does not pay for it.

In the local lane the snapshot check stays unconditional: it reads one committed
file, costs less than a second, and gives immediate feedback to whoever edits
the snapshot.

## Traps

- **The names are not the same string.** CI names the step after the gate in
  prose (`My gate says something`); the local step is prefixed (`gate: my gate
  says something`) so it sorts with the other gates and is recognisable in
  `hk --step`.

## Who owns which check

Every check this repository runs has one owner, and the owner is either a
required CI status check on a protected branch or an explicitly advisory local
step. The table below says what each check does, which CI job runs it, and
which status context has to be green before a pull request can merge.

`main` is protected. Six contexts have to be green:

| Context | Workflow | Job | What it means |
|---|---|---|---|
| `CI gate` | CI (`.github/workflows/ci.yml`) | `ci-gate` | The event-specific aggregate: a dev PR requires the affected-test signal and accepts path-filtered static/Android compile skips; dev -> main and scheduled/manual runs require the full static, test, detekt, Android and concurrency leaves; a push requires the minimal fast exact-SHA gate. |
| `Semantic release` | CI (`.github/workflows/ci.yml`) | `release` | Not a required context: the production release job that calls the reusable `semantic-release.yml` after `CI gate` succeeded, on a push to `main` only. |
| `easement` | easement (`.github/workflows/easement.yml`) | `check` | The architecture boundaries hold on the merge result. |
| `Migrations` | migrations (`.github/workflows/supabase-migrations.yml`) | `migrations` | The migration chain still applies on a real PostgreSQL. The lane runs BEFORE the merge of `dev` into `main` and blocks it. |
| `maestro-results` | E2E (`.github/workflows/e2e.yml`) | `maestro-results` | The verdict of the Maestro lane: the debt floor and the cause registry. The lane runs on every pull request into `main` and on every push to `main`. |
| `osv` | osv-scanner (`.github/workflows/osv-scanner.yml`) | `osv` | The dependency scan found nothing to publish. |
| `instrumented` | android-device-tests (`.github/workflows/android-device-tests.yml`) | `instrumented` | The device tier: the app starts and the phone reads the bundle. |

The rule lives on the branch, not in a file:

```bash
gh api repos/gazon1/sing/branches/main/protection \
  -X PUT -F required_status_checks='{"contexts":["CI gate","easement","Migrations","maestro-results","osv","instrumented"]}'
```

| Check | What it judges | CI owner | Required context |
|---|---|---|---|
| version catalogue | a hardcoded version literal in the tree | CI → `Static gates` → "version catalog has no literals" | `CI gate` |
| maestro selectors | an unknown id: selector in a Maestro flow | CI → `Static gates` → "maestro selectors valid" | `CI gate` |
| UI wait budgets | the instrumented and Maestro budgets disagree | CI → `Static gates` → "ui wait budgets are consistent" | `CI gate` |
| maestro flow catalogue | the catalogue does not match the flows | CI → `Static gates` → "maestro flow catalogue is current" | `CI gate` |
| DI fixture sync | a Koin definition and the fixture table disagree | CI → `Static gates` → "DI fixture matches the definitions" | `CI gate` |
| the Protobuf schema | the contract breaks the base branch's contract | CI → `Static gates` → `the Protobuf contract breaks no schema` | `CI gate` |
| ktlint | the formatting of the Kotlin sources | CI → `detekt` → "ktlint (formatting)" | `CI gate` |
| detekt | the semantics of the modules the change reaches | CI → `detekt` → "Gradle (detekt)" | `CI gate` |
| the toolchain itself | the project compiles, and the analyser runs, with the pinned versions | CI → `Toolchain build` → "Compile every module" / "detekt" | `CI gate` — required when the pull request changes the build, skipped otherwise |
| the gate suite's own tests | the tooling's tests | CI → `Static gates` → "the tooling's own tests" | `CI gate` |
| the release policy | the configured release policy, and the workflows that apply it, are not the ones semantic-release applies | CI → `Static gates` → "the release policy is the one semantic-release applies" | `CI gate` |
| the pull request title | the squash-merge subject is not a Conventional Commit | CI → `Conventional Commit title` | `CI gate` |
| the application tests | the JVM, Android and E2E lanes | CI → `JVM tests`, `Android (free|pro)`, `e2e.yml` | `CI gate` for the JVM and Android lanes; `maestro-results` for the E2E lane (the lane's verdict, not its shards) |
| the migrations on a real PostgreSQL | that the migration chain still applies | CI → `Supabase migrations` → `migrations` | `Migrations` — required on `main`: the lane runs BEFORE the merge of `dev` into `main` and blocks it (ADR `docs/decisions/2026-12-18-the-migration-suite-guards-the-merge.md`) |
| easement | the architecture boundaries | easement → `check` | `easement` |
| markdown formatting (rumdl) | the formatting of the Markdown | no CI owner — the commit hook runs it as an advisory step | advisory |
| the CI verdict of a commit | what GitHub thinks of a commit | none — it is a query, not a check | advisory |

Three things are worth naming about the table:

- **CI judges the merge result, not the branch tip.** The retired pre-push
  hook judged the tree that was being pushed, in a throwaway detached
  worktree. That tree is not the tree GitHub merges, which is why the hook
  could only ever be partial.
- **Advisory is a decision, not a gap.** rumdl is advisory because the
  repository's Markdown policy has called it opt-in since it was introduced
  (ADR `docs/decisions/2026-12-15-the-commit-runs-only-cheap-staged-checks.md`),
  and the CI verdict of a commit is a report, run by hand.
- **A lane that runs before the merge is a required context.** The
  migration lane is expensive on purpose (it pulls a 2.9 GB image and starts
  five containers), so it runs at ONE event — the pull request that merges `dev`
  into `main` — and nowhere else. Its verdict arrives while the merge can still
  be refused, so the check `Migrations` is required on `main`. The cost stays
  out of the everyday pull request because the lane is not in it.
- **The title check is a job of the pipeline, not a workflow of its own.** The
  title of a pull request is the commit subject of its squash merge, so it is
  part of the merge verdict. A separate workflow is a separate check run, and
  a third check run that nothing requires blocks nothing, however green it
  is. The `pr-title` job of `ci.yml` therefore lints the title with commitlint,
  and `ci-gate` waits for it: a title that is not a Conventional Commit fails
  the gate, and the merge is blocked. The job holds no secret and asks for no
  write permission, so it also runs for pull requests from forks.

  The pipeline listens to `edited` as well as to `opened`, `synchronize` and
  `reopened`, because a title can be fixed — or broken — without a push, and
  the check run of a commit is what the branch protection reads. No change to
  the branch protection is needed for any of this: the required contexts of
  `dev` stay `CI gate` and `easement`, and `main` carries those two plus
  `Migrations`.

## The rule was proved, not assumed

A rule that was only written down is a rule nobody has seen work. On 2026-12-15
pull request #3657 carried one file that breaks a required check on purpose —
`scripts/proof_required_check.py`, which violates the repository's ruff rules.
The result:

- `Static gates` failed on the violation, and `CI gate`, the aggregate that judges
  it, failed with it — a required context, red;
- `easement`, the other required context, stayed green, so the block belonged to
  the failing check and not to something else that happened to be red;
- the pull request's merge state was `BLOCKED`;
- GitHub refused the merge outright:
  `2 of 2 required status checks have not succeeded: 1 expected and 1 failing.`
  (HTTP 405 from `PUT /repos/gazon1/sing/pulls/3657/merge`).

The pull request was closed and its branch deleted after the verdict was read.
What it proves is the one thing the local pre-push hook could not: the merge
result is what GitHub checks, and a red required check stops the merge on the
server, not on somebody's machine.
