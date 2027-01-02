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

The protected `CI gate` requires `Sync database` on PRs into `main` and on
affected PRs into `dev`. The job and aggregate share one requirement
expression. A `dev` PR may skip the job when both the sync and build path
classifiers explicitly report `false`. Push, scheduled and manual runs may
skip the PR job.

The job runs the [single Gradle database suite](2027-01-01-junit-owns-the-sync-database-environment.md)
and uploads all SQL and transport JUnit results, including after test failures.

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
