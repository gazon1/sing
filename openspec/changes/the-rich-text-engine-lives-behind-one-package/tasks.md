# Tasks — the rich-text engine lives behind one package

## Phase 1 — the shared adapter

- [x] **shared/core/ui/**: one editing session over one document — the state
  private to the session, the loaded content as the baseline, the observation
  of changes, the dispatch, the external replacement and the synchronous
  report.
  Test: `shared/src/commonTest/.../core/ui/rich/EditorSessionTest.kt`,
  `desktopApp/src/jvmTest/.../core/ui/rich/RichTextSessionUiTest.kt`.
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
  Test: `shared/src/commonTest/.../core/richtext/RichTextCodecTest.kt`.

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
- [x] **shared/arch/**: the names are read from the compiler's own syntax tree
  (`KotlinPsi`, already on the test classpath) — imports, qualified names and
  identifiers — so that a name behind a comment, a nested string or a URL is
  still found, and the gate needs no scanner of its own.
  Test: `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt` (the
  fixtures are the doors: the URL, the nested string, the template).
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

## Phase 6 — the dependency runs the other way (2026-12-13)

- [x] **shared/core/richtext/**: the codec moves out of the UI package, into one
  that is not a UI package. A conversion is not a screen's business, and a
  domain may ask this package for a projection.
  Test: `shared/src/commonTest/.../core/richtext/RichTextCodecTest.kt`.
- [x] **shared/feature/notes/**: the note body and the content mapper ask
  `core/richtext`; the domain names neither the editor's types nor the editor's
  UI.
  Test: `shared/src/commonTest/.../feature/notes/domain/model/NoteBodyTest.kt`,
  `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt` (the rule that a
  domain does not import the rich-text UI).
- [x] **shared/arch/**: the gate holds the third rule — a production file in a
  `domain` or a `data` package may not import the rich-text UI — with a positive
  control over a real file.
  Test: `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt`,
  `shared/src/jvmTest/fixtures/arch/rich-text/RichTextUiImportedByDomainFixture.kt`.
- [x] **shared/arch/**: the gate holds the fourth rule — the engine does not
  depend on the UI — and both layer rules watch the fully qualified use as well
  as the import, so a package has no second door into it.
  Test: `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt`,
  `shared/src/jvmTest/fixtures/arch/rich-text/RichTextUiImportedByEngineFixture.kt`,
  `shared/src/jvmTest/fixtures/arch/rich-text/RichTextUiUsedByQualifiedNameInDomainFixture.kt`.
- [x] **shared/arch/**: the scanned roots are derived from the build files and the
  checkout, so a root that is dropped and a source set that appears both fail
  the gate instead of quietly narrowing it.
  Test: `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt` (the roots
  the gate reads are the roots that can name the library).
- [x] **shared/core/ui/rich/**: every formatting action is dispatched even when
  it leaves the characters alone, and an undo and a redo reach the owner.
  Test: `shared/src/commonTest/.../core/ui/rich/EditorSessionTest.kt`,
  `desktopApp/src/jvmTest/.../core/ui/rich/RichTextSessionUiTest.kt`.
- [x] **docs/decisions/**: the decision for the direction of the dependency, and
  the amendments of the two decisions that described the old shape.
  Test: `scripts/tests/test_adr_corpus.py` (the decision corpus gate).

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
./gw :desktopApp:test -Ptest.tags=slow:compose
python3 -m unittest scripts.tests.test_adr_corpus
npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict
```
