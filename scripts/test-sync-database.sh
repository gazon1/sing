#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."
./gw :integration-tests:prepareSyncDatabaseRunner -Pcoverage.enabled=false

runner="$PWD/integration-tests/build/sync-database-runner"
exec java \
    "-Dsupabase.cli.path=$runner/supabase" \
    "-Dsupabase.migrations.dir=$PWD/infra/supabase/migrations" \
    -cp "$runner/classes:$runner/lib/*" \
    com.singularity.todo.integration.SyncDatabaseRunnerKt
