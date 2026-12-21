# The note body's links are read from the document, not from a table the editor keeps

**capability:** `notes` | **status:** proposed

> **One requirement is modified.** `REQ-NOTES-LINKS-1` said that a link in the
> body is found by walking the rich-text state's children. That was never what the
> code did: the editor's paragraph tree is not public API, so the links have
> always been read from the form the editor writes. The rule the requirement
> protects — the session keeps no table of inserted links — holds, and it is the
> rule that is restated here, with the way the links are actually found.
>
> The change that moves the editor behind one shared adapter leaves the rest of
> the `notes` capability alone: the rewrite contract, the bridge registry and the
> rewrite watcher's decisions are unchanged.

**ADRs:** `2026-10-02-note-body-canonical-html` (the amendment of 2026-12-12),
`2026-12-12-the-rich-text-engine-lives-behind-one-package`

---

## MODIFIED Requirements

### Requirement: REQ-NOTES-LINKS-1

The editor SHALL NOT keep a map of the links it has inserted.

The body session SHALL NOT carry a side table of inserted links: the links in the
body are read from the document itself — the form the editor writes — and a side
table is a second source of truth that drifts.

A link that cannot be acted on SHALL NOT be presented as one that can.

#### Scenario: A link in the body

- **Given** the body contains a link
- **When** the editor asks where the link is
- **Then** the answer comes from the body's own document
- **And** the session holds no link table
