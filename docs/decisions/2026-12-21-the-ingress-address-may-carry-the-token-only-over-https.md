---
title: "The ingress address may carry the caller's token only over HTTPS"
date: 2026-12-21
status: accepted
tags: ["sync", "protobuf", "ingress", "security", "configuration"]
issue: 3782
---

# The ingress address may carry the caller's token only over HTTPS

## Context

The binary wire sends the caller's own `Authorization` header to the ingress,
and the ingress forwards it to PostgREST verbatim. That forwarding is the
point of the ingress: `auth.uid()` stays the caller, the grants stay the
caller's, and the row-level policies keep their meaning.

The address the token is sent to, however, was whatever the project's
configuration said. `ingressUrl` was accepted as free text, and the transport
sent `Bearer <access token>` to it. A project configured with
`http://ingress.example.com` therefore handed the user's session to whoever
was on the wire - and there is no second copy of the token to fall back to:
the bearer token IS the session.

The JSON transport never had this problem: PostgREST's address comes from the
Supabase project URL, which is HTTPS by construction. The address of the
binary ingress is the one address in the sync path that a person types.

## Idea

- An address that may carry a bearer token has to speak HTTPS, unless it
  names the machine itself.
- The rule is enforced where the address is accepted AND immediately before
  the request goes out.
- An address that fails the rule is refused. It does not fall back to the JSON
  wire.

## Decision

**`SyncIngressAddress` is the rule, and it is a rule about the address, not
about a list of hosts.**

- **HTTPS anywhere.** The address may carry the token over TLS to any host.
- **Plain HTTP only on a loopback address** - `localhost`, an address in
  `127.0.0.0/8`, or `::1`. A request to a loopback address never leaves the
  machine, which is the only reason plain HTTP is allowed at all: it is what a
  developer's own ingress is.
- **Everything else is refused**: an address without a scheme, one with a
  scheme nobody speaks, one with a space or a control character in it, and one
  that hides its host behind a name (`http://localhost@example.com`).
- **The address is a BASE address.** The transport appends the path of an
  operation to it, so the address names where the ingress LIVES. An address
  that already carries a query or a fragment is refused: the path would be
  swallowed by the query (`/sync/v1/push?token=x`), and every request would
  go to a URL that is not an endpoint. A path prefix is not a query and is
  allowed - the prefix is part of where the ingress lives.

The rule is asked twice, and both questions matter:

1. **At the configuration boundary.** `SupabaseConfigResolver.store` refuses
   to write an address that fails the rule, so a bad address never becomes the
   project's configuration - and the project itself is not half-written
   either, because the address is judged before the first key is written.
2. **Immediately before the request.** `KtorSyncBinaryTransport` checks the
   address again, before it reads the token and before a byte leaves the
   device. The address in the store may be older than this build, and an app
   that stored an address under an older version must not start sending
   tokens to it now.

An address that fails the rule stops the exchange with an error. It does not
fall back to the JSON wire: a silent downgrade would hide a broken
configuration behind a wire that happens to work, and the user's edits would
keep going out over a different transport than the one that was configured.

The scheme is read case-insensitively - a scheme is case-insensitive, and
`HTTPS://host` is the same address as `https://host` - and the address is
parsed by Ktor's own URL parser, so there is no second parser in the project
that can disagree with it about where the host ends.

## Rationale

**The token is the session, so the transport of the token is an authorisation
decision.** The bearer token is not a copy of the session that could be
revoked and replaced; it IS the session's credential, and anyone who reads it
off the wire is the user. A rule about the address is therefore not a
hardening measure - it is the difference between sending the session to the
service that is supposed to receive it and sending it to whoever answers.

**The rule is about the scheme and the host, because those are what the
transport is.** A list of good hostnames would have to be kept up to date,
and would miss the interesting spellings: `127.1`, an IPv4 address written in
IPv6 form, a name that resolves to a loopback. The scheme and the host are
what decide whether the bytes travel in the open.

**Two checks, because the two are about different failures.** The
configuration check is about the person who typed the address: it tells them
that the address cannot be used, at the moment they enter it, instead of at
the moment the first sync fails with a network error that points at the wrong
thing. The transport check is about the address that is ALREADY stored: it is
the only check that can protect a project configured by an older build.

**No fallback.** The JSON wire is not a safer version of the binary wire; it
is a different wire. Choosing it silently would mean that a misconfigured
project keeps syncing - over a transport nobody chose, with arguments nobody
inspected - and the configuration error surfaces as nothing at all.

**A base address, not a request URL.** The transport builds the URL of an
operation by appending the path to the address. An address with a query or a
fragment in it would therefore send every request to a URL where the path is
part of the query - a request that reaches nothing, and an address the app
would keep believing in. Refusing such an address at the same boundary that
refuses an unsafe scheme keeps one rule in one place: the address either
names a place the transport may send a token to, or it is refused.

## Consequences

- A project may point at an ingress over plain HTTP only when that ingress
  is on the same machine.
- A stored address that fails the rule makes the binary wire refuse the
  request with an error, and the error names the reason. It is not a silent
  downgrade and not a crash.
- An address with a query or a fragment in it is refused as well, and so is
  never stored and never sent to.
- The JSON transport is untouched: its address comes from the Supabase
  project URL, and its behaviour on this path did not change by a byte.

## Links

- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncIngressAddress.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/KtorSyncBinaryTransport.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/auth/SupabaseConfig.kt`
- ADR `2026-12-18-the-binary-sync-ingress-is-a-kotlin-service.md`
- ADR `2026-12-19-the-ingress-bounds-the-request-and-the-upstream.md`
