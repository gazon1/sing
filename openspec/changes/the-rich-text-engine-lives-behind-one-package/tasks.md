# Tasks — the rich-text engine lives behind one package

## Phase 1 — the shared adapter

- [x] **shared/core/ui/**: one editing session over one document — the state
  private to the session, the loaded content as the baseline, the observation
  of changes, the dispatch, the external replacement and the synchronous
  report.
  Test: `shared/src/commonTest/.../core/ui/rich/EditorSessionTest.kt`,
  `shared/src/jvmTest/.../core/ui/rich/EditorObservationTest.kt`.
- [x] **shared/core/ui/**: the formatting vocabulary computed on every read, so
  that a static initialiser cannot read an action that is still being
  initialised.
  Test: `shared/src/jvmTest/.../core/ui/rich/EditorActionsInitializationTest.kt`.
- [x] **shared/core/ui/**: the editable surfaces, the read-only surface and the
  link surfaces, so that a feature holds a session and never the editor's
  state.
  Test: `desktopApp/src/jvmTest/.../core/ui/rich/RichTextSessionUiTest.kt`,
  `desktopApp/src/jvmTest/.../core/ui/rich/RichTextContentLinkTapTest.kt`,
  `shared/src/commonTest/.../core/ui/rich/EditorSessionLinkTest.kt`.
- [x] **shared/core/ui/**: the codec for the two conversions that need the
  editor's serialiser; the plain-text projection stays outside it.
  Test: `shared/src/commonTest/.../core/ui/rich/RichTextCodecTest.kt`.

## Phase 2 — the features call the adapter

- [x] **shared/feature/notes/**: the note editor's session over the shared one,
  keeping the note's own reconciliation of a rewrite from outside.
  Test: `shared/src/commonTest/.../feature/notes/NoteEditorClosingInputTest.kt`,
  `NoteEditorClosingProposalTest.kt`,
  `NoteEditorPickerRestorationUiTest.kt`.
- [x] **shared/feature/notes/**: the note body and the content mapper ask the
  codec; the file that held the editor's import is gone.
  Test: `shared/src/commonTest/.../feature/notes/domain/model/NoteBodyTest.kt`.
- [x] **shared/feature/notes/**: the outgoing links read from the form the
  editor writes, deduplicated and validated by the app's own link rules.
  Test: `shared/src/commonTest/.../feature/notes/domain/logic/OutgoingLinksExtractorTest.kt`.
- [x] **shared/feature/tasks/**: the task description over the shared session,
  keeping the task's own save, draft and flush-on-leave behaviour.
  Test: `desktopApp/src/jvmTest/.../feature/tasks/.../RichTextLinkTapTest.kt`,
  `TaskDescriptionFieldRestoreTest.kt`.

## Phase 3 — the boundary is a gate

- [x] **shared/arch/**: the boundary gate over the production source sets that
  can name the editor implementation, with the positive control over real
  files and the anti-vacuity check.
  Test: `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt`.
- [x] **shared/arch/**: a scanner that tells code from prose — comments, string
  literals, raw strings, character literals and the code inside a template —
  so that a name behind a comment or a nested string is still found.
  Test: `shared/src/jvmTest/.../arch/KotlinSourceScannerTest.kt`.
- [x] **shared/build.gradle.kts**: the scanned roots declared once and used
  twice — as the roots the gate reads and as the task's inputs — so that a root
  that is not an input cannot leave the gate UP-TO-DATE.
  Test: `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt` (the check
  that every scanned root contributes a file).
- [x] **desktopApp/build.gradle.kts**: the editor library becomes a test
  dependency; its production sources name nothing of it and are scanned all
  the same.
  Test: `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt`.

## Phase 4 — the guidance says what the code holds

- [x] **.agents/skills/**: the rich-editor skill rewritten to the code that
  exists — the shared package, the shared API, the session's rules, and the
  split between what the adapter owns and what each feature owns. The removed
  link-map mechanism is gone from it.
  Test: `scripts/tests/test_check_documentation.py` (the documentation gate).
- [x] **docs/decisions/**: the decision for the boundary, and the decision for
  the computed action lists.
  Test: `scripts/tests/test_adr_corpus.py` (the decision corpus gate).
- [x] **docs/decisions/**: the note body decision amended — the allowlisted
  import is gone, and the rule that survives is that the Notes domain does not
  know the editor library.
  Test: `scripts/tests/test_adr_corpus.py`.
- [x] **docs/decisions/**: the Task↔Project editor decision reconciled with this
  boundary, which does not make the Project Editor a rich-text consumer.
  Test: `scripts/tests/test_adr_corpus.py`.

## Phase 5 — the specs

- [x] **openspec/**: the capability spec for the shared adapter — the
  boundary, the session's rules, the codec's boundary and the split of
  ownership between the adapter and the features.
  Test: `npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict`.
- [x] **openspec/**: the notes capability's link requirement corrected — the
  links are read from the document's own form, not from a table the session
  carries.
  Test: `npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict`.
- [x] **openspec/specs/**: the coverage index records the new capability.
  Test: `npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict`.

## Out of scope, and still open

- [ ] **shared/**: the IME and the clipboard. The Desktop harness types into the
  editor's own text field; the platform's composition and the platform's paste
  are not exercised, and a device test would be needed to say anything about
  them. Recorded in the decision, not closed here.

## Verification

```bash
./gw :shared:archTest --tests '*RichTextVendorBoundaryTest*'
./gw :shared:jvmTest --tests '*RichText*' --tests '*EditorSession*' \
    --tests '*OutgoingLinks*' --tests '*NoteBody*'
./gw :desktopApp:test --tests '*RichTextSessionUiTest*'
python3 -m unittest scripts.tests.test_adr_corpus
npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict
```
