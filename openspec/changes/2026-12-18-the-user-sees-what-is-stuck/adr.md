# ADR Review Manifest — the user sees what is stuck, and it returns by itself

The sequence numbers below are the ordinal of the ADR inside this change; the
corpus in `docs/decisions/` is not numbered.

## ADRs Created

| Sequence | Slug | Title | Status | Notes |
|----------|------|-------|--------|-------|
| 1 | the-user-sees-what-is-stuck-and-it-returns-itself | The user sees what is stuck, and it returns by itself | accepted | The marker sits on the item, the two silences are told apart, and a set-aside change returns to the queue by itself — no button. |
| 2 | a-terminally-rejected-change-is-kept-and-never-resent | A change the server refused for good is kept, and never sent again by itself | accepted | The exhausted budget and the terminal refusal are two different reasons: the first returns by itself, the second waits for the user — kept with its payload, owner, profile and reason, and never offered to the server again. |
