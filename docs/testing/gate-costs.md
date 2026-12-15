# What the verification loop costs

The local loop is the sum of decisions nobody priced. This page publishes what it
costs, so that the next decision is priced too.

The numbers come from the runs that happened anyway: the loop's steps are declared
in `hk.pkl`, whose `HK_TIMING_JSON` records
the wall time of every step — the Gradle ones and the ones that are not Gradle at all,
like the formatting check. The report reads that record as it is; nothing translates
it on the way. Nothing is executed twice to
be measured, and the baseline in `config/docs/gate-benchmarks.json` records the
machine the numbers came from — a duration measured on one machine says nothing about
another, so the comparison refuses to conclude anything when the environment changed.

Two caveats, so the numbers are read as what they are: they are **one run on one
machine**, and a warm Gradle cache makes them lower than a cold one, a busy machine
higher than an idle one. Re-record after a cold, quiet run if that is the number you
want to compare against.

To refresh the numbers:

    ./check.sh                       # measure the loop
    sgate gate-costs --record        # write the baseline and re-render this page
    sgate gate-costs --record-ci     # record the branch's last finished CI run

The block below is generated. A hand-edited number is a failing gate, not a fact.

<!-- BEGIN GENERATED: sgate gate-costs -->

Recorded on 2026-11-03T15:13:39Z — cpus=16, javaHome=/usr/lib/jvm/java-25-openjdk, os=Linux, python=3.12.15.

| What | Median |
|------|--------|
| Step: adr-cli:detekt | 1.0 s |
| Step: adr-core+core-base:detekt | 961 ms |
| Step: androidApp:assembleDebug | 34.4 s |
| Step: androidApp:compileDebugKotlin | 27.0 s |
| Step: desktopApp:test | 13.1 s |
| Step: detekt | 1.0 s |
| Step: detekt-rules:koverVerify | 1.3 s |
| Step: detekt-rules:test | 1.7 s |
| Step: gate script tests | 1 min 45 s |
| Step: gate wiring | 2 min 27 s |
| Step: ktlint (formatting) | 13.0 s |
| Step: mcp-server:compileKotlin | 3.4 s |
| Step: mcp-server:detekt | 969 ms |
| Step: shared:jvmTest | 6 min 44 s |
| Step: shared:testAndroidHostTest | 35.8 s |
| Step: static gates | 38.3 s |

## The instrumented coverage run

Measured on 2026-10-22 — 16 vCPU, warm Gradle cache.

| Population | Cost |
|---|---|
| fast | 37 min 25 s |
| full | 33 min 23 s |

The uninstrumented `:shared:jvmTest` in the table above is a different run: the Kover agent multiplies the cost of every test, and this is the number a timeout has to be set from.

### The recorded run of `main`

The CI loop is the one that blocks merges, so it is priced too — 2026-10-28T19:07:23Z — https://github.com/gazon1/sing/actions/runs/40751424731.

The record need not be the newest run: it is the run it names. It is stale when the workflow's jobs change: a job renamed, added or removed turns it into a price of a loop that no longer exists. It is not stale when `main` moves — a later run with the same jobs is another sample of the same loop, so re-recording it would move the numbers without making the page truer. Nothing on the page hides that: a recorded job the workflow no longer declares — a rename or a removal — makes the record a history of a loop that no longer runs. An addition is not visible to it: a job the record does not name is indistinguishable from a job the run did not run.

| Job | Duration |
|------|----------|
| Android (free) | 1 min 53 s |
| Android (pro) | 1 min 42 s |
| CI gate | 2.0 s |
| Gate tooling | 3 min 44 s |
| JVM tests | 6 min 13 s |
| Static gates | 7 min 43 s |
| adr-gate | 1 min 52 s |
| changes | 8.0 s |
| detekt | 4 min 31 s |

The run finished as **failure**.
<!-- END GENERATED: sgate gate-costs -->
