# Tasks - periodical-recap

## Phase 1 - the domain

- [x] **core-domain/**: the model of a recap - the period, the window it covers,
      the facts it is made of - and the rules that turn facts into a recap.
      Test: a unit test of the composer: the counts are carried over, the names
      are bounded, and the window of the period is half-open.
- [x] **shared/**: the windows of the periods in the user's own zone.
      Test: a unit test that reads a day and a week around a clock change and
      asserts the window covers the whole calendar period.

## Phase 2 - the storage

- [x] **core-database/**: the table of the recaps, and the queries that read
      what happened inside a window.
      Test: a database test that seeds completed tasks, notes and tracked time
      and asserts the queries count and name them.
- [x] **core-database/**: the schema migration that adds the table.
      Test: the round-trip migration test of the exported schema.

## Phase 3 - the use cases

- [x] **shared/**: writing the recap of a closed period, and the catch-up that
      writes the periods that closed while the application was not running.
      Test: a unit test that the catch-up is bounded, that a period with a recap
      is left alone, and that the running period is not among the written ones.
- [x] **shared/**: reading the running period without writing it.
      Test: a unit test that reading the running period writes nothing.

## Phase 4 - the screen

- [x] **shared/**: the screen, its state and its two periods.
      Test: a view-model test that the state carries the recaps of the chosen
      period, that the running period is shown, and that a failure to write is
      reported without taking the screen down.
- [x] **shared/**: the entry in the application's menu and the navigation that
      reaches the screen.
      Test: the navigation test that every destination has a content key and a
      family.

## Phase 5 - the profile

- [x] **shared/**: the recaps belong to the profile, and the profile's reset
      removes them.
      Test: the profile-reset test that seeds a recap and asserts it is gone
      after the reset.

---

**Verification command:**

```bash
./gw :shared:jvmTest
```
