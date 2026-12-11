---
title: "Link-preview DNS rebinding is closable with a supported Ktor seam"
date: 2026-12-11
status: accepted
tags: ["link-preview", "security", "ssrf", "dns", "ktor"]
---

> **Supersedes in part (2026-12-11):** only the "Known limit: DNS rebinding"
> section of [2026-11-14-link-preview-is-fetched-and-cached-by-address.md](2026-11-14-link-preview-is-fetched-and-cached-by-address.md).
> Every other decision in that record still holds.

# Context

#3458 asks whether the documented DNS-rebinding / TOCTOU gap in `PageFetcher`
can be closed with a maintained transport seam on the two shipped platforms
(Android and JVM Desktop), without writing an HTTP/TLS stack. The old record
accepted the gap because "Ktor's engines do not expose that".

That premise is false for the Ktor this project ships. Checked against the jars
in the Gradle cache (Ktor **3.6.1**, `javap`):

- **JVM Desktop, CIO engine** (`ktor-client-cio`, `jvmMain`):
  `CIOEngineConfig.dnsResolver: suspend (String) -> List<String>` is a public
  property. `Endpoint.connect` calls it for the request host, takes
  `first()` of the answer, and builds `InetSocketAddress(resolved, port)` from
  it. The TLS handshake is separate: `connect$lambda$0$1` sets
  `TLSConfigBuilder.serverName` from the URL host unless
  `https.serverName` was set explicitly. So the socket connects to the resolved
  address while SNI (and the JVM's default certificate hostname check) use the
  original name.
- **Android, OkHttp engine** (`ktor-client-okhttp`, `androidMain`):
  `OkHttpConfig.dns: okhttp3.Dns` is a public property, copied onto the
  `OkHttpClient.Builder` in `createOkHttpClient`. OkHttp's `RouteSelector`
  calls `Address.dns().lookup(host)` only to get socket addresses;
  `RealConnection` derives Host header, SNI and the
  `OkHostnameVerifier` target from `Address.url().host`.

Both are supported, documented engine configuration points, not adapters or
unmaintained libraries. Both keep redirects under Ktor's client, where
`PageFetcher` already forces `followRedirects = false` and judges each hop.

# Idea

- **Do nothing:** keep the accepted risk. Cheapest, but the gap is now closable
  with a few lines of supported configuration, so accepting it is a choice, not
  a constraint.
- **Pin only the preflight resolver, leave connect to the platform:** what the
  code does today. The second resolution is the gap.
- **Install a DNS that returns the preflight answer** on the shared client:
  closes TOCTOU on both engines, but the shared client is process-wide (calendar
  sync, Koog, Coil), so a link-preview-specific answer would pin every other
  caller to one address. Wrong scope.
- **A dedicated client for `PageFetcher`** whose engine DNS is a per-request
  pinned resolver: correct scope, costs one extra connection pool for a
  decorative, rate-limited fetch.

# Decision

The gap is **closable with a supported seam on both platforms**; no custom
HTTP/TLS is needed. The shape is a `PageFetcher`-owned client whose engine DNS
**re-validates the address at connect time**:

1. `PageFetcher` resolves the host through `HostAddressResolver` and judges
   **every** address (unchanged), so a bad address is refused before a request.
2. The engine resolves the name again to open the socket, and its DNS hook
   judges **that** answer with the same `PublicAddresses` policy. The address the
   connection uses is therefore the address that was just judged — the check and
   the use are the same event, which is what closes the TOCTOU. It is *not*
   pinning the preflight answer: the engine's answer is a fresh one, judged
   again.
3. Host / SNI / certificate validation stay the engine's own, keyed on the
   original name (verified above for both engines).
4. Redirect handling stays in `PageFetcher`; each hop re-resolves, re-validates
   and re-checks at connect. `followRedirects = false`, the all-address
   rejection, the no-credentials policy and the size/type bounds are unchanged.

This issue asked for a reassessment, not a transport. The reassessment is above;
what was then wired is the next section, and it is engine configuration only.

# Decision, as implemented

The seam is now wired: `createLinkPreviewHttpClient()` (in
`core/linkpreview/LinkPreviewHttpClient.{kt,jvm.kt,android.kt}`) builds a
dedicated client whose engine DNS hook re-judges the address **at connect time**
through `PublicAddresses`. CIO's `dnsResolver` and OkHttp's `dns` both return the
answer only when every address is fetchable, and an empty list otherwise, so a
name that changed to a private address after preflight has no address to connect
to. `PageFetcher` takes this client through `LinkPreviewHttpClientQualifier`;
the process-wide client keeps the platform resolver. No custom HTTP/TLS is
written, and Host, SNI and certificate verification are untouched.

# Rationale

- **The blocking premise is gone.** The old record declined the fix because the
  engines did not expose the seam; in 3.6.1 both do. Leaving the reasoning
  unchanged would have the next reader trust a false statement.
- **Host/SNI/cert are not the hard part here.** Both engines already separate
  "which address to connect to" (DNS) from "which name to present and verify"
  (URL host). That is exactly the split the old record thought required a
  hand-written transport.
- **Scope is the real cost, not correctness.** The shared Ktor client is
  process-wide, so pinning must be per-fetch, which argues for a dedicated
  client rather than reconfiguring the shared one.

The investigation checklist, answered:

| Question | Answer |
|---|---|
| Ktor version and engines | 3.6.1; OkHttp on Android, CIO on JVM Desktop (`HttpClientFactory.{android,jvm}.kt`). |
| Supported pinning seam | `CIOEngineConfig.dnsResolver` (JVM), `OkHttpConfig.dns` (Android) — public, documented, no adapter. |
| Redirects stay under `PageFetcher` | Yes: `followRedirects = false` is set on the fetcher's client; every hop goes through `refusalReason` again, so each hop re-resolves and re-validates. |
| Connection pooling | A dedicated client keeps its own pool. Reconfiguring the shared client would be wrong-scoped. |
| IPv4 / IPv6 | Both flow through the same resolver answer; `PublicAddresses` already judges both families. |
| Multiple DNS answers | The existing policy refuses a name if **any** answer is non-public; the connect-time hook applies the same rule to the engine's answer. |
| Cancellation | The fetch coroutine owns the request; a cancelled fetch cancels the OkHttp call, as today. |
| Proxy | Both platforms run the preview client on OkHttp and set `NO_PROXY` on it, so a system proxy cannot resolve the target itself; the shared clients keep their proxy behaviour. CIO was rejected for the preview client because 3.6.1 has no per-client opt-out (see Context). |
| Certificate validation | Default JVM/OkHttp hostname verifier, keyed on the URL host, not the resolved address (see Context). |
| Prefer a maintained solution | Yes: engine configuration only; no library, no raw sockets/TLS. |

**What is proven, and where.** `LinkPreviewHttpClientTest` (JVM; the client is
the same OkHttp one the phone runs) drives the production mechanism:

- a name that resolves to loopback is refused before a real loopback server
  receives any connection;
- **DNS rebinding end to end**: `PageFetcher`'s preflight resolver answers a
  public address, so the request is allowed to go, while the engine's connect-time
  resolver answers loopback. The fetch fails and the loopback server records
  **zero** connections. The two resolvers are separate seams, so the answer can
  change between them deterministically, offline;
- a mixed public+private answer is refused whole, an empty answer is refused, and
  a public answer passes unchanged;
- the system `ProxySelector` is never consulted, and the local origin is never
  reached.

`LinkPreviewDnsHookTest` (Android host, Robolectric) runs the same policy and the
same proxy assertion against the Android artifacts.

None of these assert TLS directly: SNI and certificate verification read the same
URL host as the `Host` header (OkHttp uses `Address.url().host`), so the header is
the observable half of the same fact, and asserting it over TLS would need a
certificate issued for the test name.

**What is not tested here.** The end-to-end property ("a DNS answer that changes
between preflight and connect cannot reach an unvetted address") needs the
pinned client wired into `PageFetcher`, which this issue forbids shipping. It
belongs to the implementation issue, where the pinned resolver exists to assert
against.

# Consequences

- The "engines do not expose that" justification is retired; the DNS-rebinding
  gap is a **choice**, not a limit.
- Closable on both platforms with supported engine config (`OkHttpConfig.dns`).
- The preview client runs on OkHttp on both platforms, because it is the only
  engine that can opt a single client out of the system proxy; the shared JVM
  client stays on CIO.
- Keeping the policy off the shared client is required: the shared one serves
  calendar sync, Koog and Coil too.
- Host header, SNI and certificate verification keep using the original
  hostname; only the socket address is judged.
- Redirects stay in `PageFetcher`; every hop re-resolves and re-validates.
  `followRedirects = false`, all-address rejection, no credentials, and response
  size/type bounds remain mandatory.
- No custom HTTP/TLS transport is written; no unmaintained library is added.

# Links

- Issue: #3458 (this investigation), parent epic #3471.
- Superseded in part: [2026-11-14-link-preview-is-fetched-and-cached-by-address.md](2026-11-14-link-preview-is-fetched-and-cached-by-address.md).
- Related: #2969 (IPv6 classification), #2953 (link previews).
- Code: `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/PageFetcher.kt`,
  `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewHttpClient.kt`.
- Tests: `shared/src/jvmTest/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewHttpClientTest.kt`,
  `shared/src/androidHostTest/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewDnsHookTest.kt`.
