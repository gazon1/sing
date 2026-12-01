---
title: "The link preview seam is domain-neutral: text in, address out, card out"
date: 2026-12-01
status: accepted
---

# The link preview seam is domain-neutral: text in, address out, card out

## Context

Link previews grew inside the task feature: the address was picked out of the
task title by `PreviewUrls.primaryIn(title)`, the card was
`feature/tasks/presentation/components/detail/LinkPreviewCard.kt`, the wrapper
around it was `TaskLinkPreview`, and the settings toggle read "Preview links in
task titles".

A second surface — a note preview — wants the same three things: pick an
address out of some text, fetch and cache it, show the card. Every part that
mentions *tasks* is a part the note cannot reuse, and the reuse that was
possible still carried task naming in it.

## Idea

The seam can be cut in three places, each on an existing boundary:

- **Recognition** stays where it is: `TextLinkDetector` remains the authority
  on what is an address. `PreviewUrls.firstIn(text)` is a thin pick of the
  first address the detector found in a piece of text — it does not know what
  kind of text it is reading.
- **Observation** becomes a shared object: a slot that owns the collection of
  the repository's cache for the address being watched, the guarded refresh and
  the dismissal.
- **Presentation** becomes a shared composable: the card, plus the wrapper
  that reads the cache and the platform URI handler.

## Decision

`PreviewUrls.firstIn(text)` replaces `primaryIn(title)`. The name no longer
says what the text is, and the shared extractor carries no task wording.

`core/linkpreview/LinkPreviewSlot` is the shared slot:

    class LinkPreviewSlot(previews, scope, urls: Flow<String?>, currentUrl: () -> String?)

It takes the address source as a flow, publishes `StateFlow<LinkPreviewState>`,
offers `refresh(url)` and `hide()`, and is owned by the caller's scope — the
collection and the fetch both die with it. It knows nothing about tasks: the
caller says which address is current.

The address comes in two parts on purpose. The flow says what changes; the
accessor says what the text names *now*. The guard against a late answer needs
the second one: the collector of the flow runs one step behind its source, so
the address it saw last can still be the old one when a late answer arrives.
The task adapter answers the accessor from the draft, which is the truth about
the title and is read synchronously.

`core/ui/linkpreview` holds the shared presentation: `LinkPreviewCard` (the
card) and `LinkPreview` (the wrapper that reads the koin `LinkPreviewCache`
and opens addresses through `rememberAppUriHandler`). The test tags moved with
it: `LINK_PREVIEW*` / `link_preview*`.

The task feature keeps `TaskLinkPreviewSlot` as an adapter: it derives the
address from the draft title and routes the task intents (`RefreshLinkPreview`,
`HideLinkPreview`) to the shared slot.

The settings toggle moved from the task settings screen to the general
Interface tab, under a "Links" section, with the wording "Preview links". The
persisted key (`LINK_PREVIEWS_ENABLED`), the default, the repository property
and the intent are unchanged; the bundle field
`SettingsBundle.Tasks.linkPreviewsEnabled` stays where it was.

## Rationale

The alternative was to leave the task wording in place and let the note
feature copy it. That produces two implementations of the same three
behaviours and a third copy when the next surface arrives; the duplication is
what this decision removes.

The slot deliberately does not own the *text*. Owning the text would put the
recognition inside the slot and make it a task-shaped thing again: a note
would have to feed it a different text type, and the stale-answer guard would
have to know how the text is derived. Keeping "text in, address out" makes the
guard exact — the answer is dropped when the address the slot observes now is
not the address it was asked for — and leaves recognition with the detector,
which already owns it.

`refresh(url)` takes the address instead of recomputing it: the slot cannot
know the text, so only the caller can name the address. The task adapter
computes it from the draft, which is where the text lives.

The settings move keeps the persisted contract intact. Renaming the key or the
bundle field would migrate stored preferences for no functional gain; the
issue allows the bundle field to move only if needed, and it was not.

## Consequences

- `PreviewUrls.primaryIn` no longer exists; every caller uses `firstIn`.
- The shared presentation lives in `core/ui/linkpreview` and imports no task
  type. `LinkPreviewCard` takes the ready state rather than the `LinkPreview`
  data class, so the shared package does not depend on the domain model of the
  same name.
- `TaskLinkPreviewSlot` is now an adapter, not the owner of the logic: the
  stale-answer guard, the dismissal and the lifecycle live in the shared slot.
  `LinkPreviewSlotTest` covers the shared behaviour — late answer dropped, hide
  dismisses the shown address, owner scope ends the collection, in-flight fetch
  cancelled with the owner, and a late answer for an address the source has
  already dropped.
- `Maestro/TAGS.md` was regenerated: the preview tags moved out of the "Tasks"
  section.
- Residual nuance: the guard compares the address the caller names now with the
  address the fetch was asked for, so it is exact for a caller whose accessor is
  synchronous. A caller that answers the accessor asynchronously would weaken it
  again — that is the contract the slot asks for.

## Links

- Issues: #3218 (neutral text selection), #3219 (shared slot), #3220 (shared
  presentation), #3223 (neutral settings surface).
- `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewSlot.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/linkpreview/`
- `shared/src/commonTest/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewSlotTest.kt`
