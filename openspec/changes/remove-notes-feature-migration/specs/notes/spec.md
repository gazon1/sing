# notes — the capability is retired with the feature it described

**capability:** `notes` | **status:** proposed

> **Every requirement of this capability is removed.** The capability described
> the note editor: how a bridged text field tells a replacement from a
> keystroke, who may rewrite the field, and how the links in a body are read.
> The editor is going away with the feature, so the rules that protected it
> have nothing left to protect.
>
> The data the editor owned does not vanish quietly: what happens to it — on
> the device, in synchronization, in a backup, in search and in links — is
> stated by the new `notes/removal` capability.

**ADRs:** the ADR that records why the notes data is removed and how a removal
can be undone.

---

## REMOVED Requirements

### Requirement: REQ-NOTES-REWRITE-1 A bridged text field tells a replacement from a keystroke

**Reason:** the requirement described the note editor's own field — how a
replacement is told from a keystroke, and whose edits win. The editor is
removed with the feature; the rule survives for the other screens that own a
bridged field, and it is restated there by the `text-input` capability.

### Requirement: REQ-NOTES-REWRITE-2 Every bridged field site records who may rewrite the field

**Reason:** the requirement made the note editor's sites answer for
themselves. There are no such sites once the editor is gone, and the rule
itself is owned by the `text-input` capability for the fields that remain.

### Requirement: REQ-NOTES-REWRITE-3 The editor's own save does not move the draft's revision

**Reason:** the requirement stated that a round trip through the editor's own
save is not a rewrite. With the editor removed there is no such round trip to
protect.

### Requirement: REQ-NOTES-LINKS-1 The links in a body are read from the document, not from a table the editor keeps

**Reason:** the requirement was about how the editor reads the links it wrote.
The editor is removed; the links that other records carry towards notes are
governed by the `notes/removal` capability instead.

### Requirement: REQ-NOTES-E2E-1 The note editor's flow holds from the list to the body

**Reason:** the requirement described the end-to-end behaviour of the note
editor. The editor and the screens that host it are removed by the sibling
change that removes the interface.
