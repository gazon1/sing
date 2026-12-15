---
title: 'The saved-agenda editor says what it offers in the bundle, and the domain says only what a rule is'
date: 2026-12-15
status: accepted
tags: ['architecture', 'i18n', 'agenda']
issue: '#3466'
---

# The saved-agenda editor says what it offers in the bundle, and the domain says only what a rule is

## Context

The saved-agenda editor offers a list of section types and describes the rule
that each saved section holds. Both used to be English sentences that the
*domain* held:

- `SelectorTemplate.label` was the name of a template - 'By tag', 'By project',
  'By priority', 'By status', 'By text pattern', 'By date range' - and the
  catalogue repeated the same words for the fixed types.
- `Selector.typeDescription` was the sentence a section is described by - 'Any
  tag: 1', 'Work block: 09:00-12:59', 'All of (3 rules)' - and it was the only
  place that decided what a selector *means*.

A Russian reader therefore opened a Russian editor that listed its section types
in English and described its sections in English. The rest of the app had moved
to Compose Multiplatform Resources; this surface had not, because its words
happened to live in the wrong layer to be moved by editing a bundle.

Two things made the obvious fix wrong:

1. **A saved section's name is data.** It is written into the stored view and
   read back by every screen that renders that view, in whatever language the
   device is in. A localized name would make a saved view carry the language it
   was written in, and switching the device's language would leave half the
   view in the old one.
2. **The semantics of a selector must be decided once.** `SelectorDescriptor`
   documents `typeDescription` as the single source of what a selector means. A
   second table in the presentation layer would be a second algorithm, and the
   two could disagree: a section that says one thing and does another.

## Idea

Split the meaning of a rule from the words that say it, and let each layer own
one of them:

- `SelectorSemantic` (domain) - what a rule means, with no language attached:
  the shape of the rule and the data it holds. It mirrors the `Selector`
  variants one for one, so all nineteen of them have a semantic and a semantic
  without a rule cannot exist.
- `Selector.semantic` (domain) - the one algorithm that reads a rule. Every
  description of a selector, in every language, is a rendering of what it
  returns.
- `SelectorTemplateKind` (domain) - what a template *is*, before its parameters
  are chosen. The template no longer holds a label; it holds a kind.
- `SelectorCopy` (presentation) - the bundle's words for a kind and for a
  semantic. The mapping is exhaustive over the enum and over the sealed
  hierarchy, so a kind or a semantic without a word does not compile.
- `Selector.typeDescription` (domain) stays, and stays English: it is the name
  a newly added section is *saved* with, and saved data does not change with the
  device's language.

## Decision

- `SelectorTemplate.label` is removed. `SelectorTemplate.kind` replaces it, and
  the editor's sheet names each template with `selectorTemplateLabel(kind)`.
- `Selector.semantic` is the single algorithm that reads a rule;
  `SelectorDescriptor` renders it in English for the saved name, and
  `SelectorCopy` renders it in the bundle's words for the reader.
- The section editor card shows the saved `section.name` as the title and the
  localized description as the subtitle. The saved name is untouched.
- The template parameter sheet names its title and its options from the bundle:
  tags and projects keep the user's own names, priorities and statuses are
  bundle words.
- The rules that pick a plural form, that choose a date's wording and that name
  a status stay in the resource bundle; the domain holds no Russian grammar and
  no English sentences beyond the saved name.

## Rationale

The alternative - putting the words in the domain and translating them at the
edge - was rejected: it is what the defect was. The domain would have to know
what a language is, and every new section type would have to be taught two
languages at once, with the second one added later and missed often.

The alternative - a lookup table in the presentation layer mapping selectors to
strings, next to the one in the domain - was rejected as a second algorithm.
Two tables over the same nineteen variants can disagree, and a disagreement is a
section that describes itself wrongly. One semantic model, read by two
renderers, cannot disagree about what a rule is; it can only differ in wording,
which is the point.

Keeping `typeDescription` in English is not a leftover: a saved section's name
is part of the stored view, and the stored view has to mean the same thing in
every language it is opened in. The saved name is what the app calls the
section in every language, and the description next to it is what the section
means in the reader's language.

## Consequences

- `SelectorTemplate.label` is gone; its consumers name the template by kind.
  The template picker still offers the same eighteen templates in the same
  order, and every one of them resolves to the same selector as before.
- The saved form of a section does not change: the name is still the English
  description of the rule, the selector still serializes as it did, and a view
  saved before this change still opens and still reads the same way.
- A new selector needs a semantic (the compiler says so), and a new semantic
  needs a word in the bundle (the compiler says so). A new section type needs a
  kind and a word.
- `SelectorDescriptor` and `SelectorCopy` are two renderings of one semantic. A
  change to the *meaning* of a rule is made in `SelectorSemantic` and is felt by
  both; a change to the *wording* is made in the bundle.
- The English wording of the saved name is part of the saved data. Changing it
  changes what a newly added section is called - and only that; sections saved
  earlier keep the name they were saved with.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/domain/selector/SelectorSemantic.kt` -
  the meaning of a rule, and the one algorithm that reads it.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/domain/selector/SelectorDescriptor.kt` -
  the English rendering, used for the saved name.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/copy/SelectorCopy.kt` -
  the bundle's rendering, used for what the reader reads.
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/domain/selector/SelectorTemplate.kt` -
  the template and its kind.
- Issue #3466 - the saved views' static copy.
