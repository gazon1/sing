---
title: "The Android host-test lane is compiled as a whole, not a file at a time"
date: 2026-12-23
status: accepted
tags: [android, tests, build, compose]
---

# Context

`:shared:testAndroidHostTest` compiles the ADK tests twice: once into the
JVM variant (`jvmTest`) and once into the Android host-test variant. The
Android variant runs the Compose compiler, and the Compose compiler records
its stability verdict in the class file (`$stable`).

The verdict is not a property of one class alone. A class that holds an
unstable value reads the verdict of that value in its own `<clinit>`, so the
writer and the reader have to agree on it. An **inner** class cannot carry a
static field, so the compiler cannot always write the verdict into the class
the reader expects it in.

When the variant is compiled as a whole, the compiler sees every source at
once and the verdicts agree. When the variant is compiled **incrementally**,
the reader can be recompiled against a verdict read from the classpath while
the writer is recompiled from source with a different one. The lane then
fails at runtime with `java.lang.NoSuchFieldError: Class
com.singularity.todo.core.adk.AdkRuntimeTest$Cancellation does not have member
field 'int $stable'` — a failure in a test that never touched the change that
provoked it.

# Idea

The Android host-test lane is one compilation, and it is compiled as a whole.
The verdict a class reads is the verdict the writer wrote, and the only way to
guarantee that is to let the compiler see both sides in the same run.

# Decision

**When the Android host-test variant has to be recompiled after a change to
its sources, it is compiled without incremental compilation.**

- `./gw :shared:testAndroidHostTest -Pkotlin.incremental=false` compiles the
  variant from all of its sources and runs the lane against a consistent set
  of verdicts.
- A clean checkout (CI, or a fresh clone) compiles the variant as a whole by
  itself and needs no extra flag.
- The failure above is an artifact of the local build, not a defect in the
  code under test: it reproduces on an unchanged checkout, and it disappears
  when the variant is compiled as a whole.

# Rationale

- The symptom points at the wrong thing. `NoSuchFieldError` on a `$stable`
  field reads like a broken class, and the class it names is a test helper
  that the change never touched.
- The verdict travels in the class file, so it can only be trusted when the
  file that reads it and the file that writes it are produced by the same
  run. That is a property of the build, not of the source.
- The flag costs a full recompile of one variant, and it is only needed when
  the variant's own sources changed.

# Consequences

- Editing a test under `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/`
  and running the Android host-test lane locally needs the non-incremental
  form. The JVM lane is unaffected: the class that reads the verdict
  (`AdkCancellationAndroidTest`) lives in the Android host-test source set
  only, so no JVM test reads a verdict the writer did not write.
- CI needs nothing extra: it compiles the variant as a whole.
- The failure is reproducible on an unchanged checkout, so a report of it is
  a report about the local build, not about the change.

# Links

- `docs/architecture/compose-stability.md` — where the verdict is decided and
  where the contract lives.
- `docs/decisions/2026-10-22-compose-stability-contract.md` — the contract
  the verdict is measured against.
- `shared/src/androidHostTest/kotlin/com/singularity/todo/core/adk/AdkCancellationAndroidTest.kt`
  — the reader whose `<clinit>` names the verdict.
