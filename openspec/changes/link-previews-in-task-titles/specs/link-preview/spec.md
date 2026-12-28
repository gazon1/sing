# Link previews — Observable Behavior

**capability:** `link-preview` | **status:** proposed

---

## ADDED Requirements

### Requirement: REQ-LINKPREVIEW-001

A task detail **SHALL** show up to three previews for eligible web addresses. It
**MUST** select title links in source order first, then absolute HTTP(S) anchors
in the description in document order, deduplicating by normalized address.
It **MUST** track both fields as they are edited, preserve the order regardless
of fetch completion, and discard results for removed addresses. Both fields
**MUST** preserve their content and link interactions.

#### Scenario: A title with a public link shows a card

- **Given** a task whose title is `Read https://example.com/a`
- **When** the task detail opens
- **Then** a card appears under the title with the page's title and description
- **And** the title still reads `Read https://example.com/a`

#### Scenario: A task with no address shows nothing

- **Given** a task whose title is `Buy milk` and whose description has no anchor
- **Then** no preview card is drawn

#### Scenario: The title and description share an address

- **Given** a title with one web address and a description with the same address followed by two more
- **When** the task detail opens
- **Then** the title's address appears once, followed by the other description links in order
- **When** a link is removed from both fields
- **Then** its card disappears and its pending result cannot restore it

#### Scenario: An internal link is not previewed

- **Given** a task whose title is `See task://abc`
- **Then** no preview card is drawn, and no request is made

---

### Requirement: REQ-LINKPREVIEW-002

A preview **MUST NOT** make a request to a non-public address: every address it
obtains — the typed host, every address a name resolves to, and every redirect
target — **MUST** be judged before the request, and no request **MUST** go out when
any such address is non-public.

**Rationale:** the address is untrusted input. A page that answers with a redirect
to a loopback address is the attack this rule exists for, and judging only the typed
address lets it through.

Only global unicast is reachable, and inside it the blocks the registries mark not
globally reachable are refused as well — documentation (`2001:db8::/32`, `3fff::/20`),
benchmarking (`2001:2::/48`), the discarded and deprecated prefixes, and Teredo. An
address in a form that carries an IPv4 address (mapped, compatible, NAT64, 6to4) is
judged by the address it carries, so `2002:7f00:1::` is loopback and is refused.

The connection uses a resolver that enforces the same public-address policy.
See ADR `2026-12-11-link-preview-dns-pinning-has-a-supported-seam`.

**Test coverage:** `PublicAddressesTest` (every spelling of a private address, and the
non-global blocks inside global unicast), `PublicAddressesOracleTest` (the policy
against the IANA special-purpose blocks), `PageFetcherTest` (a redirect into the local
network is refused and the target is not requested at all).

#### Scenario: A redirect into the local network is refused

- **Given** a public page that answers with a redirect to `http://127.0.0.1/`
- **When** the preview is fetched
- **Then** the redirect target is not requested
- **And** the preview is unavailable

#### Scenario: A 6to4 address that wraps a private one is refused

- **Given** a title naming `http://[2002:7f00:1::1]/`
- **When** the preview is fetched
- **Then** it is refused, because 6to4 carries 127.0.0.1 inside it

#### Scenario: A non-global block inside global unicast is refused

- **Given** a title naming `http://[3fff::1]/` or `http://[2001:2::1]/`
- **When** the preview is fetched
- **Then** it is refused, because documentation `3fff::/20` and benchmarking
  `2001:2::/48` are inside `2000::/3` but are not globally reachable

#### Scenario: A redirect to an address carrying credentials is refused

- **Given** a page that redirects to `https://user:pass@example.com/`
- **Then** the redirect target is refused before it is requested

#### Scenario: A padded IPv4 spelling is judged by the resolver, not by us

- **Given** a title naming `http://0177.0.0.1/`
- **Then** the string is not treated as an address literal, because two stacks read it
  differently, and the platform resolver's answer is what is judged
- **And** if that answer is loopback, no request is made

#### Scenario: A name that resolves to a private address is refused

- **Given** a host name that resolves to `10.0.0.1`
- **When** the preview is fetched
- **Then** no request is made, and the preview is unavailable

---

### Requirement: REQ-LINKPREVIEW-003

Preview results **MUST** be cached by the normalised address, and opening the same
task again **MUST NOT** fetch the page again while the entry is recent. Two requests
for the same address **MUST** share one fetch.

**Rationale:** the card is decoration. Paying a network request every time a task is
opened would make decoration cost more than the task, and two surfaces showing the
same task would pay it twice for one answer.

**Test coverage:** `LinkPreviewRepositoryTest` (a second refresh within the window costs
no request; two concurrent callers cost one), `LinkPreviewCacheTest` (the key is
normalised; the bound evicts the oldest).

#### Scenario: The same task opened twice fetches once

- **Given** a task whose title names a public page
- **When** the detail is opened, closed and opened again within six hours
- **Then** the page is fetched once, and the card shows the cached preview

#### Scenario: Two surfaces ask for the same address at once

- **Given** a task is open while the same address is being previewed elsewhere
- **When** both ask for the preview before either has answered
- **Then** the page is fetched once, and both receive that answer

---

### Requirement: REQ-LINKPREVIEW-004

A failed fetch **MUST NOT** prevent the title's address from being usable, and
**MUST NOT** show a broken or empty card. A picture that no longer matches the entry
**MUST NOT** be shown.

**Rationale:** a refresh may name a different picture than the previous one. A file
left over from the old entry beside the new title is a card describing two pages.

**Test coverage:** `LinkPreviewRepositoryTest` (a failed fetch is unavailable; a failed
refresh keeps the previous preview), `LinkPreviewCacheTest` (a changed image address
drops the stored file; an unchanged one keeps it), `TaskLinkPreviewSlotTest`.

#### Scenario: A page that will not load

- **Given** a task whose title names a page that cannot be reached
- **When** the detail opens
- **Then** no card is drawn, and the address in the title is still tappable

#### Scenario: An evicted entry takes its image with it

- **Given** the cache is at its bound and the oldest entry has a picture
- **When** another entry is stored
- **Then** the oldest entry and its picture are both gone, and no orphan file is shown

#### Scenario: The page names a different picture on refresh

- **Given** a preview whose page named one picture
- **When** a refresh names another
- **Then** the first picture is no longer shown or stored

---

### Requirement: REQ-LINKPREVIEW-005

The user **MUST** be able to dismiss a preview without changing the title, and the
dismissal **MUST** apply to the address rather than to the task.

**Rationale:** the card is a property of "a task whose title names this link", so the
same link in another task is what the user already dismissed. Writing the dismissal
to the task would be a second source of truth about a page nobody edited.

#### Scenario: A dismissed preview stays dismissed for the same address

- **Given** a card is showing for `https://example.com/a`
- **When** the person dismisses it
- **Then** the card is gone, the title still reads the same, and
- **When** another task names the same address
- **Then** no card is drawn there either

---

### Requirement: REQ-LINKPREVIEW-006

With link previews turned off, the app **SHALL NOT** make any request for a preview,
and an answer that arrives after the switch is turned off **MUST NOT** be shown.

**Test coverage:** `LinkPreviewRepositoryTest` (the toggle is read before the
request; the source is never asked).

#### Scenario: The switch is turned off while a page is loading

- **Given** a preview is being fetched
- **When** the person turns link previews off before it answers
- **Then** no card appears, and the answer is not shown when it lands

#### Scenario: The toggle is off

- **Given** link previews are turned off in the settings
- **And** a task's title names a public page
- **When** the task detail opens
- **Then** no card is drawn, and no request is made

---

### Requirement: REQ-LINKPREVIEW-007

The preview **MUST NOT** send page content or the address to an AI provider.

**Rationale:** #2953 makes AI summarisation opt-in and outside this change. The
preview type has no field for an inferred summary, so there is nothing to send.

#### Scenario: A preview is built without a model call

- **Given** a task whose title names a page with Open Graph metadata
- **When** the preview is produced
- **Then** the card shows only what the page said about itself, and no model is
  called

### Requirement: REQ-LINKPREVIEW-008

Previews **SHALL** select title and description from the first usable publisher
source in this order: Open Graph, Twitter, then standard HTML. Images **SHALL**
use the first usable Open Graph image group, with a paired HTTPS alternative
preferred within that group, then Twitter image and Twitter image source.
Relative images **MUST** resolve against the document base, which is the first
usable HTTP(S) base in the head or the final response address as a fallback.

#### Scenario: A redirected page declares a base and a canonical address

- **Given** the final response has an HTML base, a canonical link on another host, and a relative Open Graph image
- **When** its preview is built
- **Then** the image is resolved with the HTML base and the preview remains cached under the requested address

#### Scenario: The higher-priority publisher fields are unusable

- **Given** blank Open Graph text and a malformed Open Graph image alongside usable Twitter fields
- **When** its preview is built
- **Then** the usable text and image are selected from the Twitter fields

### Requirement: REQ-LINKPREVIEW-009

The shared preview card **SHALL** show a bounded landscape cover above its
metadata when a current local image decodes. Missing or undecodable images
**MUST** leave a compact text card. Opening the page and hiding the preview
**MUST** be distinct actions.

#### Scenario: An image becomes available after its metadata

- **Given** a preview has already shown the site's metadata
- **When** its current image is available in the local cache and decodes
- **Then** a cropped, bounded landscape cover appears above the text
- **When** the person taps the hide control
- **Then** the card is dismissed without opening the page
