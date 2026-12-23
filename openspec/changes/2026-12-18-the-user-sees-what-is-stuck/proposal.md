# the-user-sees-what-is-stuck

Decision: `2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself`.

## What

Tell the user what has not reached the server, and let it come back on its own:

- **A document that is not on the server yet says so, where the work is.** A
  task, note or any other synchronised document whose latest change has not been
  accepted by the server carries a visible marker that the change is waiting to
  be sent, in the list the document lives in.
- **"No connection" and "the server did not accept my change" are different
  states.** The sync status tells them apart, and neither of them is reported as
  a successful sync while a change of the user is unsent.
- **A change that was set aside comes back by itself.** A change whose retry
  budget ran out returns to the send queue without any user action, when a sync
  cycle runs and the server can be reached. There is no button.
- **A change the server refused for good is kept, and waits for the user.** It
  is never sent again by itself — the server already answered — and the user is
  told about it until their newer edit of the same document is accepted.

## Why

The data is already safe, and the user is already lost.

A change whose budget ran out is kept: the shelf row holds the owner, the
profile, the payload, the attempt count and the reason. But nothing reads the
shelf, and a cycle in which a change was set aside still **succeeds** - the
phase reports one failed patch inside an otherwise successful summary, the
status returns to idle, and the reason goes to the log. The application looks
healthy while the change sits on the shelf and never goes anywhere.

The status the user can see distinguishes four states - idle, syncing, no
connection, error - and none of them says "your change is not on the server".
Waiting and giving up look identical, so the only answer that feels safe -
create the task again by hand - is the one that produces a duplicate on the
other device.

## Scope

### In scope

- The marker that says a document is waiting to be sent, in the list the
  document lives in.
- The sync status states: no connection, and a change the server did not accept.
- The automatic return of a shelved outgoing change to the send queue, driven by
  the sync cycle.
- The observable behaviour of all three, stated as requirements and verified on
  the production path.

### Out of scope

- **The unreadable incoming event.** The server sends the same bytes on every
  delivery, so an event this device cannot read cannot be replayed. It stays on
  the shelf, and it is never turned into the device's own outgoing work.
- **A screen for the refusals.** A change the server refused for good is kept on
  the shelf and marked on its document, like any other unsent work; the decision
  on where the work is shown did not change.
- **A screen that lists the shelf.** The marker lives on the item; a separate
  screen is another place to look, and the decision rejected it.
- **A button that returns a shelved change.** The decision rejected it: the
  user is not a queue manager.
- **Reconciling a profile deletion with an incoming pull.** That is #3713 and it
  has its own decision.
- **The retry policy, the budget and the HTTP retry.** They stay as they are.

## How

The marker needs a truth that survives a restart: whether a document has an
unsent change. The send queue and the shelf together are that truth, and both
name the document they belong to.

The return is a behaviour of the cycle: before a cycle sends, the shelved
outgoing changes of the account go back to the queue, and the normal retry
policy takes them from there. The cycle is the trigger, so a device that comes
back online sends them on the next cycle without anyone pressing anything.

The status states are what the user reads, so they are stated as states rather
than as log lines: the summary of a cycle that set a change aside is not a
success, and the status says so.

## References

- `docs/decisions/2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself.md`
- `specs/017-reliable-calendar-sync/spec.md`
- `openspec/specs/offline-sync/spec.md`
- Pull request #3684
