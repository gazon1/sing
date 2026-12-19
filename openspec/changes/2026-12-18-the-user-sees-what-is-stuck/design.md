# Design — the user sees what is stuck

**ADR:** `2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself`

The decision owns the rationale. This document says where the three behaviours
live and what they cost.

## Where the truth comes from

The marker needs to know whether a document has an unsent change, and it needs
to know it after a restart. The send queue and the shelf are that truth:

- the queue holds a change that is still waiting to be sent;
- the shelf holds a change whose retry budget ran out;
- both name the document the change belongs to, so the question "does this task
  have an unsent change?" is answered by looking at the rows of one document.

A separate flag would be a second source of truth that drifts: it would have to
be cleared on every path that accepts a change, and one missed path would leave
a marker on a document that is already on the server.

## The return

The return belongs to the cycle, not to a button and not to the UI:

1. Before a cycle sends, the set-aside outgoing changes of the account go back
   to the queue.
2. The ordinary retry policy takes them from there - the same budget, the same
   backoff, the same claim protocol.
3. A change that is accepted leaves the queue for good; a change that is not
   accepted goes back to the shelf when the budget runs out again.

Doing this inside the cycle means a device that comes back online sends the
change on the next cycle without anyone pressing anything, and a device that
stays offline keeps the change exactly where it was.

The unreadable incoming event is not part of this path. It cannot be replayed,
and putting it on the queue would send the server's change as the device's own
work.

## The status states

The status the user reads is a state, not a log line. Two states have to exist
that do not exist today:

- **no connection** - the device cannot reach the server;
- **a change was not accepted** - the server was reached and did not take the
  change.

And the success state has a condition it does not have today: a sync is not a
success while a change of the user is unsent.

## Cost and risk

- **Cost.** One observable Room query groups the owner's queued and outbound
  shelf rows by profile and document identity. The application projects the
  current profile and the account's profile documents into a set shared by
  the lists. Each item performs a set lookup.
- **Risk of duplication.** The return puts a change back on the queue; a change
  that is already queued must not be put there twice. The identity of a change
  is the key the queue already uses, so this is a uniqueness question and not a
  new one.
- **Rollback risk: low.** Nothing in the data model changes, no protocol changes,
  and the retry budget is untouched. Reverting the change leaves the machinery
  exactly as it was; the only loss is that the user stops being told.
- **Risk of a false marker.** A marker that survives after the server accepted
  the change is worse than no marker, because the user would chase a problem that
  does not exist. The marker therefore reads the queue and the shelf, never a
  remembered flag.

## Tests

The behaviours are verified on the production path: a real database for the
queue and the shelf, and the assembled sync cycle rather than a double. The
three scenarios that matter are the ones a user would notice - the marker on a
task, the two statuses apart, and a set-aside change sent without anyone
pressing anything.
