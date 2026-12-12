#!/usr/bin/env bash
#
# Measures the cost of the synthetic dataset generator (#3449).
#
#   scripts/measure-generator-resources.sh [evidence-dir]
#
# The script runs the generator's own benchmark (the :import-cli:generatorBench
# task) on the profiles the issue names — 10k, 50k, 100k — plus the dataset
# directory form of the largest one and the largest fixture the generator can
# produce at all, and writes the reports where the document that reads them
# can find them.
#
# Each measurement is run **several times, in separate JVMs**, and the report
# that is kept is merged from them by kind: the **minimum** of the runs for the
# times, the **maximum** for the peaks. The reason is the machine: a shared,
# busy one makes the same measurement differ by a factor of two between runs,
# and a report that quotes one run quotes the noise. The fastest run is the
# closest thing to the cost of the code itself; the greediest run is what the
# generator really costs in memory, and a peak reported as the smallest of the
# runs understates the very thing the measurement exists for. The spread of the
# runs is written next to the report, so the noise is visible instead of hidden.
#
# The numbers belong to the machine that ran them. The report says which one,
# and the script writes that machine down next to the numbers, so a report
# nobody can reproduce says so instead of pretending otherwise.
#
# Nothing here is a gate: the reports are read by a person, and a slow machine
# produces a slow report, not a failure.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$repo_root"

evidence_dir="${1:-docs/architecture/generator-resource-usage}"
mkdir -p "$evidence_dir"

seed="${BENCH_SEED:-4242}"
heap="${BENCH_HEAP:-8g}"
runs="${BENCH_RUNS:-5}"
work_dir="$(mktemp -d)"
trap 'rm -rf "$work_dir"' EXIT

# The machine the numbers belong to.
{
  echo "date=$(date -Is)"
  echo "uname=$(uname -srm)"
  echo "cpu=$(awk -F: '/model name/ { print $2; exit }' /proc/cpuinfo 2>/dev/null || echo unknown)"
  echo "cores=$(nproc 2>/dev/null || echo unknown)"
  echo "memoryKb=$(awk '/MemTotal/ { print $2 }' /proc/meminfo 2>/dev/null || echo unknown)"
  echo "loadAverage=$(cut -d' ' -f1-3 /proc/loadavg)"
  echo "gitCommit=$(git rev-parse HEAD)"
  echo "gitDirty=$(git status --porcelain | wc -l)"
  echo "runs=$runs"
  echo "seed=$seed"
  echo "heap=$heap"
} > "$evidence_dir/machine.txt"

# Measures one configuration and writes the best report of the runs.
#
#   measure <name> <gradle properties...>
measure() {
  local name="$1"
  shift
  echo "measuring $name..."
  local reports=()
  for run in $(seq 1 "$runs"); do
    local log="$work_dir/$name.$run.log"
    ./gw :import-cli:generatorBench "$@" > "$log" 2>&1
    # Only the report itself is kept: the build log around it says nothing
    # about the generator.
    grep -E '^[A-Za-z][A-Za-z0-9.]*=' "$log" > "$work_dir/$name.$run.txt"
    reports+=("$work_dir/$name.$run.txt")
  done
  python3 "$repo_root/scripts/merge-bench-reports.py" \
    "${reports[@]}" > "$evidence_dir/$name.txt"
  # The spread of the runs, so that the noise is part of the evidence.
  {
    echo "# runs of the $name measurement, one line per run"
    echo "# the merged report takes the minimum of the runs for the times and the"
    echo "# maximum for the peaks: a run that reached 2.4 GB is what the generator"
    echo "# costs, and the fastest run is what it takes"
    for report in "${reports[@]}"; do
      awk -F= '
        /^phase\.(generate|validate|prepare|publish|total)\.minMs=/ { phase[$1] = $2 }
        /^heap\.peakPoolSumMb=/ { heap = $2 }
        /^rss\.peakMb=/ { rss = $2 }
        END {
          printf "generate=%s validate=%s prepare=%s publish=%s total=%s heap=%s rss=%s\n",
            phase["phase.generate.minMs"], phase["phase.validate.minMs"],
            phase["phase.prepare.minMs"], phase["phase.publish.minMs"],
            phase["phase.total.minMs"], heap, rss
        }' "$report"
    done
  } > "$evidence_dir/$name.runs.txt"
}

for profile in 10k 50k 100k; do
  measure "$profile-zip" \
    -Pbench.profile="$profile" \
    -Pbench.seed="$seed" \
    -Pbench.heap="$heap" \
    -Pbench.output="build/perf/generator-bench-$profile"
done

# The dataset directory form of the largest profile: the form the generator
# writes when the dataset does not fit the backup archive budget (#3197).
measure "100k-dir" \
  -Pbench.profile=100k \
  -Pbench.seed="$seed" \
  -Pbench.heap="$heap" \
  -Pbench.format=dir \
  -Pbench.output="build/perf/generator-bench-100k-dir"

# The largest fixture the generator can produce at all: 200k tasks as a dataset
# directory. The archive form cannot hold it (the archive budget is 64 MB), but
# the directory form has no ceiling — so this is the practical end of the
# scale, and the number that says whether the heap is a problem.
measure "200k-dir" \
  -Pbench.tasks=200000 \
  -Pbench.seed="$seed" \
  -Pbench.heap="$heap" \
  -Pbench.format=dir \
  -Pbench.output="build/perf/generator-bench-200k-dir"

echo "wrote the reports to $evidence_dir"
