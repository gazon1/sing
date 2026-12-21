---
title: "A role is a named argument of the call"
date: 2026-12-16
status: accepted
tags: [accessibility, testing, arch]
---

## Context

`ClickableRoleConventionTest` asks every `clickable` and `combinedClickable`
in the audited features to name a semantics role. The check looked for the
word in the call's argument text:

```kotlin
if (!arguments.contains("role")) {
    offenders += "$path: ${match.value} without a role"
}
```

The word can be anywhere inside a call. A `role` in a nested lambda belongs to
that lambda:

```kotlin
Modifier.clickable(onClick = { semantics { role = Role.Button } })
```

The clickable itself passes no role — it is the bare node the gate is about —
and the gate passed it anyway. The check therefore did not prove what it
claimed to prove: that the role is an argument *of the call*.

## Idea

1. **Look for the word anywhere, but only in code.** Cheap, and still wrong: a
   `role` in a nested lambda is code.
2. **Parse the call.** A real parser knows an argument from an expression; the
   repository has no Kotlin PSI in the test sources, and adding one for a single
   rule is a dependency the gate does not need.
3. **Count the nesting.** An argument of the call is at the call's own level.
   The text between the parentheses is walked, the brackets are counted, and a
   `role` counts only where the depth is zero and an `=` follows it.

## Decision

**A role counts when it is a named argument of the call.**
`RoleArgumentScan.isNamedArgument` walks the argument text, tracks the nesting
of `()`, `[]` and `{}`, and accepts a `role` only at depth zero, standing on its
own, followed by `=`.

The scan reuses what the repository already has: `SourceScan.closingParen`
finds the end of the argument list and `KotlinText.stripCode` blanks the comments
and the string literals, so a `role` in prose is not an argument. No new
library, no Kotlin PSI.

The rule keeps its shape otherwise: the same fourteen audited features, the
same floor of clickables the scan has to see (a scan that sees nothing passes
vacuously), the same separate check for `toggleable`, and the same readable
message per violation.

## Rationale

**Why the nesting and not the parser.** The question the gate asks is a
question about one call's arguments, and the answer is a question about the
*level* a word sits at. Counting brackets answers it exactly, and the counting
is the part that is easy to get wrong — so it is pinned by its own cases
(`RoleArgumentScanTest`), including the nested-lambda case that the old check
got wrong.

**Why not simply require `role =`.** A substring check for `role =` would still
pass `onClick = { semantics { role = Role.Button } }`, because the text is
there. The nesting is what tells the two apart.

## Consequences

- A `role` in a nested lambda no longer satisfies the rule, and a clickable
  that only sets a role inside a lambda is reported.
- A `role` passed as a named argument of the call — in any position — satisfies
  it.
- The gate is stricter than before, so a clickable that was passing on a nested
  `role` is now a violation to fix.

## Links

- Issue [#2104](https://github.com/gazon1/sing/issues/2104)
- Issue [#2105](https://github.com/gazon1/sing/issues/2105)
- `docs/decisions/2026-12-16-a-tag-row-is-the-switch-it-draws.md`
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/RoleArgumentScan.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/RoleArgumentScanTest.kt`
- `shared/src/jvmTest/kotlin/com/singularity/todo/arch/ClickableRoleConventionTest.kt`
