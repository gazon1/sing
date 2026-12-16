---
title: 'The approval payload carries the whole plan'
date: 2026-12-17
status: accepted
tags: ['ai', 'architecture', 'desktop']
issue: '#3571'
---

# The approval payload carries the whole plan

## Context

The spike's graph asks the model what it wants to do, and a plan that wants to write
is interrupted for a human. The plan is a list of tool calls; the question the human
is asked covers the writes in it.

The interruption carries the question, and the question carried only the writes. A
plan that asked for a read *and* a write therefore reached the human with the write
in it and the read already gone - the resumed run had nothing left to read, and a
run that was told to read and to write silently did less than it was asked. A
declined write had the same shape, and there the loss was quieter still: the answer
said that nothing was written, which was true, and said nothing about the read that
was never made.

The write permit was never at fault: it names the writes the human approved, and a
read-only tool was never in it. The loss was in the plan that reached the execution
node.

## Idea

The interruption has to carry the plan it interrupted, not only the part of it the
human was asked about.

## Decision

- The approval payload carries two lists: the writes the question names, and the
  whole plan the question was built from. The question still asks about the writes
  only.
- The split between "what writes" and "what does not" is made once, by
  `SpringToolBridge.needsPermit()` — the application's own catalogue. There is no
  second registry of permissions and no second classifier anywhere in the spike.
- An approved write runs the whole plan: the reads and the writes, in the order the
  model asked for them.
- A declined write runs the reads and skips the writes. The human was asked about
  the write, so the decline is about the write and about nothing else.
- The permit still names only the writes, and only after an approval. A read-only
  tool is never named in it.
- The approval desk does not classify tools. It carries the plan and the question;
  which call writes is the application's answer to give, and the desk must not
  pretend to know it.

## Rationale

The alternative was to carry only the writes and to lose the reads, which is what
the spike did: a plan is what the model asked for in one turn, and dropping part of
it because part of it needed a human is a silent change of what the run does. The
run would report an answer that covers a write and a read, while only the write
ever happened.

The split belongs to the application's catalogue and to nowhere else. The bridge
already answers "does this tool write" for the MCP server and for the in-app agent,
from `McpToolCatalog`; a second list inside the spike would be a second answer to
the same question, and it would drift from the first one the first time a tool
changed its behaviour.

The desk stays ignorant of tools on purpose. It turns a question into an answer and
it echoes the plan the question was built from; the writes of that plan are the
writes the question named, because both come from the same plan. A desk that
classified tools would have to know the catalogue, and the spike's own boundary is
that the application owns the rule.

## Consequences

- A plan that mixes reads and writes does more of what it was asked after an
  approval, and still does the reads after a decline.
- The payload is bigger: it carries the plan twice, once as the question's calls and
  once as the plan. The spike measures this shape, and the size is not a cost worth
  optimising.
- A decision cannot widen the set of writes: the plan it carries is the plan the
  question was built from.
- The application's rule stays in one place. A tool that changes how it writes
  changes the split with it, and nothing in the spike has to be told.

## Links

- desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/SpikeAgent.kt - the
  plan, the split and the execution.
- desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/SpikeProtocol.kt - the
  payload and the answer.
- desktop-ai/src/main/kotlin/com/singularity/todo/desktopai/SpringToolBridge.kt -
  `needsPermit()`, the one classifier.
- docs/decisions/2026-12-16-advanced-orchestration-stays-app-owned.md - the spike
  this protocol belongs to.
- docs/research/3571-spring-ai-agent-evaluation.md - the measurements.
- Issue #3571 - the spike and its acceptance criteria.
