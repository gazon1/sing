# core/rich-text Specification

## Purpose

The rich-text engine's boundary: one adapter owns the editor implementation,
the editing session's rules are stated once and hold for every feature that
edits a document, and each feature keeps its own document, save, draft and
navigation.

## ADDED Requirements

### Requirement: REQ-RT-001 The adapter names the editor implementation, and nothing else does

Production code outside the shared rich-text adapter SHALL NOT name the editor
implementation, and the adapter SHALL be the only production place that names
it. No production code outside the adapter SHALL obtain, inspect or replace a
document's editor state: the editing session SHALL NOT offer any member that
hands that state out.

The rule SHALL be executable. A production source file outside the adapter
that names the editor implementation SHALL fail the build, and the failure
SHALL name the file that broke it.

A test MAY name the editor implementation: a test of the adapter's behaviour
has to reach the document the way a keystroke does.

The rule SHALL hold over every production source set that can name the
implementation, and a change to any of those source sets SHALL run the rule
again — a rule that did not run answers with yesterday's verdict.

#### Scenario: A feature reaches for the editor implementation

- **Given** a production source file outside the shared rich-text adapter
- **When** the file names the editor implementation
- **Then** the build fails
- **And** the failure names the file that broke the rule

#### Scenario: The rule fires over nothing

- **Given** the shared rich-text adapter
- **When** the rule runs
- **Then** it finds files in the adapter that name the editor implementation
- **And** the rule is not vacuously true

#### Scenario: The session hands out the editor's state

- **Given** the editing session
- **When** its members are read
- **Then** none of them returns the document's editor state

#### Scenario: A scanned source set changes

- **Given** a production source set that the rule reads
- **When** a file in it changes
- **Then** the rule runs again and reports on the change

### Requirement: REQ-RT-001a The domain does not depend on the rich-text UI

A production file in a domain package or a data package SHALL NOT reach the
rich-text UI adapter. The model SHALL NOT depend on the screens: a conversion
that a domain needs SHALL be asked of the engine's own package, which is not a
UI package.

"Reach" SHALL mean both doors into the package: an import, and a fully
qualified use that needs no import at all. A rule that watched only the import
list SHALL NOT be considered sufficient.

The rule SHALL be executable. A production file in a domain or a data package
that reaches the rich-text UI SHALL fail the build, and the failure SHALL name
the file that broke it.

#### Scenario: A domain asks for a conversion

- **Given** a production file in a domain package
- **When** the file imports the rich-text UI
- **Then** the build fails
- **And** the failure names the file that broke the rule

#### Scenario: A domain reaches the rich-text UI without an import

- **Given** a production file in a domain package
- **When** the file names the rich-text UI in full
- **Then** the build fails
- **And** the failure names the file that broke the rule

#### Scenario: A screen asks for a session

- **Given** a production file in a presentation package
- **When** the file imports the rich-text UI
- **Then** the build does not fail

### Requirement: REQ-RT-001b The engine does not depend on the rich-text UI

A production file in the rich-text engine's package SHALL NOT reach the
rich-text UI adapter. The engine is BELOW the UI: it holds the conversions, and
the UI holds the session, the surfaces and the toolbar. The two packages SHALL
NOT form a cycle.

The rule SHALL be executable, and it SHALL watch both doors into the package —
an import and a fully qualified use.

#### Scenario: The engine reaches for the UI

- **Given** a production file in the engine's package
- **When** the file reaches the rich-text UI
- **Then** the build fails
- **And** the failure names the file that broke the rule

#### Scenario: The engine holds a conversion

- **Given** a production file in the engine's package
- **When** the file converts between HTML and Markdown
- **Then** the build does not fail

### Requirement: REQ-RT-002 The editing session belongs to one document

An editing session SHALL be bound to the identity of the document it edits. A
session opened for another document SHALL start with a fresh document and an
empty undo history; the previous document's text and its history SHALL NOT be
visible through it.

Handing a session a new callback SHALL NOT create a new session: the selection
and the history SHALL survive the handover.

#### Scenario: The user opens another document

- **Given** an editing session over a document
- **When** a session is opened for a different document
- **Then** the new session holds the new document
- **And** it has nothing to undo

#### Scenario: The caller hands over a new callback

- **Given** an editing session over a document
- **When** the caller hands the session a new callback
- **Then** the session is the same session
- **And** the document's selection and history are untouched

### Requirement: REQ-RT-003 The loaded content is not an edit

The content a document starts from SHALL NOT be reported to the owner as a user
edit. The loaded content SHALL be the baseline that the later changes are
compared against.

#### Scenario: The editor opens a document

- **Given** a document with content
- **When** the editor shows it
- **Then** the owner is told nothing about a change
- **And** the content is the baseline the next change is compared against

### Requirement: REQ-RT-004 Every kind of change is noticed

A change to the document SHALL be reported to the owner, including a change
that leaves the characters of the document unchanged — an alignment, a list, a
heading or a link.

The decision that the document changed SHALL be made from the document's own
state — its text and styles, the paragraph style, the heading, the list flags
and the link flag — and not from its serialised form alone. A document that
changes without its characters changing SHALL be reported, and the report
SHALL carry the document's serialised form.

#### Scenario: The user types

- **Given** an editing session over a document
- **When** the user types
- **Then** the owner is told the document's new content
- **And** the report happens once

#### Scenario: The user aligns the paragraph

- **Given** an editing session over a document
- **When** the user changes the alignment
- **Then** the owner is told the document's new content
- **And** the content's characters did not change

#### Scenario: The user puts a link in the document

- **Given** an editing session over a document
- **When** the user puts a link in the document
- **Then** the owner is told the document's new content

### Requirement: REQ-RT-005 A rewrite from outside is not an edit

Content that arrives from outside the editor SHALL replace the content the
editor shows, and SHALL NOT be reported back to the owner as a user edit. The
replaced content SHALL become the baseline, so that the next change is
reported against it and not against the content that was there before.

A replacement SHALL start a new undo history. Undoing back to the content that
was replaced would put a document in front of the user that nobody asked for,
and the next change would report that document as the user's own.

#### Scenario: A change is applied from outside

- **Given** an editing session over a document with content
- **When** the content is replaced from outside
- **Then** the editor shows the new content
- **And** the owner is told nothing about a change

#### Scenario: The user edits after the replacement

- **Given** an editing session whose content was replaced from outside
- **When** the user types
- **Then** the owner is told the new content
- **And** the content is not the one that was there before the replacement

#### Scenario: The user undoes after the replacement

- **Given** an editing session whose content was replaced from outside
- **When** the user asks to undo
- **Then** the replaced content is not restored

### Requirement: REQ-RT-006 A synchronous report writes what the user sees

The editing session SHALL offer a way to report the current content at once. It
SHALL report exactly the content the editor shows, exactly once, and only when
that content differs from what was last reported. A report that finds no
difference SHALL report nothing.

#### Scenario: A save in the same frame as the last keystroke

- **Given** an editing session whose last change was not reported yet
- **When** the owner asks for a synchronous report before saving
- **Then** the owner is told the content the editor shows
- **And** the content is reported once

#### Scenario: A save after the change was already reported

- **Given** an editing session whose last change was already reported
- **When** the owner asks for a synchronous report
- **Then** the owner is told nothing

### Requirement: REQ-RT-007 A link is put into the document

Inserting a link SHALL work for a selected range and for a collapsed caret,
including in an empty document. Inserting a link over an existing link SHALL
change the target and SHALL NOT lose the visible text. Removing the link
formatting SHALL keep the visible text.

#### Scenario: The user links the selected text

- **Given** an editing session with a selected range
- **When** a link is inserted
- **Then** the selected text is the link's text
- **And** the text is still visible

#### Scenario: The user links at the caret

- **Given** an editing session with a collapsed caret
- **When** a link is inserted
- **Then** the document holds the link
- **And** the link's text is visible

#### Scenario: The user links a link that is already there

- **Given** an editing session whose selection sits on a link
- **When** a link is inserted over it
- **Then** the link points at the new target
- **And** the visible text is unchanged

### Requirement: REQ-RT-008 Where a link leads belongs to the caller

A link in a read-only rendering SHALL be opened through the handler the caller
installed. The shared adapter SHALL NOT decide where a link leads: it SHALL NOT
navigate, and it SHALL NOT depend on a feature's routes, its graph or its
identifiers.

#### Scenario: A note links to another note

- **Given** a note whose body links to another note
- **When** the reader taps the link in the preview
- **Then** the screen that shows the note opens the linked note

### Requirement: REQ-RT-009 The conversion boundary

The document's serialised form at the editor boundary SHALL be HTML. A
conversion that needs the editor's serialiser SHALL live behind the shared
adapter, and a feature's domain and persistence code SHALL NOT name the
editor's types to convert content.

The conversion SHALL live in a package that is not a UI package, so that a
domain may ask for a projection without depending on the screens. The UI
adapter SHALL ask the same package for the conversions it needs and SHALL NOT
hold a second one.

Markdown SHALL be a projection of the HTML and not a second persisted source
of truth: importing a Markdown document SHALL produce the same document the
import produced before, and the note's persisted body SHALL stay HTML.

The plain-text projection SHALL be lossy and SHALL be computed without the
editor. It SHALL NOT reconstruct the HTML, and the shared adapter SHALL NOT
offer it.

No second parser and no second serialiser SHALL be introduced. The outgoing
links of a document SHALL be read from the form the editor writes,
deduplicated, validated by the app's own link rules and stored as the app's
own link targets.

#### Scenario: A Markdown document is imported

- **Given** a Markdown document with headings, lists, inline formatting and links
- **When** it is imported into a note
- **Then** the note's body holds the same HTML the import produced before
- **And** the note's persisted body is HTML

#### Scenario: A domain converts a body

- **Given** a domain package
- **When** the domain converts a body between Markdown and HTML
- **Then** it asks the engine's package for the conversion
- **And** it imports no UI package

#### Scenario: The body is projected to plain text

- **Given** a note whose body holds formatting
- **When** the body is projected to plain text
- **Then** the projection is the body's text without its formatting
- **And** the projection does not reconstruct the body's HTML

#### Scenario: The body links to another note

- **Given** a note whose body links to another note and to a task
- **When** the body's outgoing links are read
- **Then** each link appears once
- **And** the links are the app's own link targets

### Requirement: REQ-RT-010 The adapter owns no persistence

The shared adapter SHALL NOT save a document, SHALL NOT write a draft, SHALL
NOT navigate and SHALL NOT carry the identity of the document's owner beyond
the key that binds a session to a document.

Two features SHALL keep their own save, draft, report-on-close, discard and
close behaviour, and the behaviour of one SHALL NOT change the behaviour of the
other.

#### Scenario: The task editor throws a draft away

- **Given** a task editor whose description was changed
- **When** the user discards the draft
- **Then** the description the store holds is not changed by the editor leaving

#### Scenario: The note editor closes

- **Given** a note editor whose body was changed
- **When** the user closes the editor
- **Then** the note is written with the content the editor shows

### Requirement: REQ-RT-011 The formatting bar owns no feature's action

The shared formatting bar SHALL offer the formatting vocabulary and the link
actions. It SHALL NOT carry an action that belongs to one feature: a feature
that has an action of its own SHALL compose it into the bar, and that action
SHALL be disabled while the editor is closed.

#### Scenario: The notes editor's own action

- **Given** the note editor's formatting bar
- **When** the bar is drawn
- **Then** the assisted action is the note editor's own
- **And** it is disabled while the editor is closed
