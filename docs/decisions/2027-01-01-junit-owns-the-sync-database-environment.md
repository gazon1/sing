---
title: "JUnit owns the sync database environment"
date: 2027-01-01
status: accepted
tags: [ci, sync, postgres, testing]
issue: "#3730"
---

## Context

The live database gate copied the test classpath into a staging directory. A
Java runner started Supabase and invoked a second Gradle process for the
transport suites. SQL results were recorded in that runner's console output.

## Idea

Put the SQL and transport tests in the same Gradle Test task. A single JUnit
root store can give them one migrated database and release it after the run.

## Decision

The native `syncDatabaseTest` task in `:integration-tests` runs all three
suites. The root JUnit store owns one disposable PostgreSQL, GoTrue and
PostgREST environment for the run. Ordinary migration tests keep their
class-scoped databases. The SQL catalog assigns isolated databases to upgrade
scripts and scenarios that commit through independent `dblink` sessions. The
commits of a failed scenario go away with its database.

## Rationale

The tests share the database through constructor and parameter injection.
Testcontainers allocates the ports and JUnit records every SQL script as a
test. The shared suite runs sequentially because some tests change global
grants, extensions and constraints across connections. JDBC and PostgREST
tests use distinct accounts per test. Tests exercising database races still
open concurrent sessions. Current-schema SQL regressions check shared data,
migration history and extensions at each scenario boundary.

## Consequences

The live suite uses Docker and the pinned Supabase CLI. Gradle owns discovery
and evidence. The task checks Gradle's effective test selection before running.
Empty discovery, skipped cases and missing XML for any of the three suites
fail independently. The task runs on every invocation and never restores its
results from the build cache. The required CI job publishes XML after failures.

JUnit 5.12 closes Store entries implementing `Store.CloseableResource`.
The live fixture implements this contract. The migration extension registers
a Store close callback for its `AutoCloseable` fixture. The live fixture closes
PostgREST, GoTrue, PostgreSQL and its network in that order. On startup
failure, it closes the resources it has already acquired.

## Links

- [Local Supabase stack](../architecture/local-stack.md)
- [Required database job](2026-12-28-sync-sql-runs-in-the-required-database-job.md)
- [PR #4132](https://github.com/gazon1/sing/pull/4132)
