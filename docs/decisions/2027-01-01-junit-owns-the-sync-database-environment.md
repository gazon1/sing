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
class-scoped databases. The SQL catalog assigns each upgrade script an
explicit initial state and its own database.

## Rationale

The tests share the database through constructor and parameter injection.
Testcontainers allocates the ports and JUnit records every SQL script as a
test. JDBC and PostgREST tests use distinct accounts per test. JUnit resource
locks protect the scenarios that alter the shared SQL schema or grants.

## Consequences

The live suite uses Docker and the pinned Supabase CLI. Gradle owns discovery
and evidence, and a partial run fails the suite minimum. The required CI
job publishes the XML after failures. The older task names delegate to the
same task for existing callers.

## Links

- [Local Supabase stack](../architecture/local-stack.md)
- [Required database job](2026-12-28-sync-sql-runs-in-the-required-database-job.md)
- [PR #4132](https://github.com/gazon1/sing/pull/4132)
