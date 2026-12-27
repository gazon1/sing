---
title: "Link previews follow the document base and the live task draft"
date: 2026-12-27
status: accepted
tags: ["link-preview", "tasks", "cache"]
---

## Context

Link previews have three independent inputs. The page publishes metadata, the
cache stores derived metadata and images, and Task Detail selects links from
editable fields. Canonical links previously affected relative image resolution.
The card could also ask Coil to read the expected file while the download was
still in progress, leaving no new UI state when the file was eventually written.

## Idea

Keep the existing page fetcher, cache identity, rich-text conventions and
shared card. Make the HTML base, the current local image, and each selected
task address explicit at the layer that owns them.

## Decision

The metadata reader uses the final response URL and the first usable HTTP(S)
base declared in the parsed head. Open Graph secure images belong to the
preceding root image. The first usable group takes precedence over Twitter.
Publisher text uses the first usable source.

A Ready state carries optional local file availability and an in-process write
version. The cache publishes metadata immediately and updates availability when
the guarded image write completes. Metadata replacement removes the old image
before exposing the new entry. The shared card shows a cover only after Coil
decodes that local file.

Task Detail observes the live title and canonical description drafts. It takes
three distinct normalized addresses, in title order followed by description
anchor order. Each address owns a shared preview slot and at most one active
refresh. Removed addresses lose their slots and retained addresses keep theirs.

## Rationale

The response URL remains the resolution fallback even when the publisher gives a
different canonical location. A typed local path limits what Coil can load and
the write version lets it decode an overwritten file. Keeping the image optional
allows text to appear while an image is pending or unavailable. Three slots
bound preview work and maintain a predictable layout as more links are added.

## Consequences

The persisted metadata and image filename formats stay compatible with existing
cache entries. Notes keep their first-anchor selection and receive the shared
cover layout. The preview preference and dismissal remain repository decisions.
The third selected task address is the last that can start a preview refresh
until an edit changes the selection.

## Links

- Issues #4057, #4058, #4059, #4060, #4061, #4063, and #4064 (supersedes #3326).
- [Domain-neutral preview seam](2026-12-01-the-link-preview-seam-is-domain-neutral.md)
- [Guarded link-preview transport](2026-12-11-link-preview-dns-pinning-has-a-supported-seam.md)
