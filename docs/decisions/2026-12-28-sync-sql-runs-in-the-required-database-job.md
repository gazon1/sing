---
title: "Sync SQL runs in the required database job"
date: 2026-12-28
status: accepted
tags: [ci, sync, postgres, testing]
issue: "#3730"
---

## Context

Sync's SQL regression files assert authorization, event paging, idempotency and
rollback. These assertions require running the migrations and RPCs on
PostgreSQL.

## Idea

Run the SQL regressions on the pinned Supabase PostgreSQL image used by the
migration suite. Use the applied migration chain as the input to the RPC tests.
The profile upgrade regression starts with the legacy columns on its own
database.

## Decision

The `Sync database` job runs on sync and build pull requests into `dev` and on
pull requests into `main`. The protected `CI gate` includes its verdict. The
aggregate accepts a database-job skip on `dev` pull requests only when both
the sync and build outputs are explicitly false. Push, scheduled and manual
runs allow this pull-request job to be skipped.

The runner starts a fresh database with per-run credentials and checks the
exact migration chain. It waits for GoTrue before running each SQL file
through `psql` with errors enabled. It then starts the pinned PostgREST image
and runs both Gradle integration tasks against that database. Missing SQL
cases, undiscovered JVM tests or unavailable services fail the job. The job
uploads any JUnit results the transport tasks produced.

## Rationale

Using the existing image and migration loader exercises the same SQL, roles,
ACLs and `auth.uid()` as the migration chain. The same database gives JDBC and JWT-backed PostgREST requests a common schema.
The aggregate carries that evidence alongside the static and migration checks.

## Consequences

The SQL suite uses disposable Docker containers and test credentials. The
running database must accept startup and migration commands within the test
harness timeouts. The runbook provides the command used in CI.

## Links

- [Local Supabase stack](../architecture/local-stack.md)
- [Owner lock and profile snapshot](2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot.md)
