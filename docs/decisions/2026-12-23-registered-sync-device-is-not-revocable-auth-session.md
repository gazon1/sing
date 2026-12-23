---
title: "A registered sync device is not a revocable Auth session"
date: 2026-12-23
status: accepted
tags: [auth, sync, security, devices]
issue: "#3706"
---

# A registered sync device is not a revocable Auth session

## Context

The device registry added by #3662 is deliberately bookkeeping. `sync_devices` is keyed by `(owner_id, device_id)`; `owner_id` is derived from `auth.uid()`, but `device_id` is an app-generated identifier supplied by the client. `sync_register_device` does not bind that identifier to the Supabase JWT's `session_id`. `sync_delete_device` deletes the registry row only. The sync RPCs currently authenticate the account and enforce owner scoping; they do not maintain a per-session deny-list.

The application does not have one immutable deployed Supabase Auth instance. It can use a build-provided development/production project, but `SupabaseConfigResolver` gives precedence to a project URL and anon key stored by the user, including a self-hosted or private project. The repository pins the Kotlin Supabase client to 3.9.0; it does not pin the remote GoTrue/Auth server version or the selected project's Auth settings. No deployed project's GoTrue version, JWT expiry, session timeouts, or single-session setting can therefore be asserted from this repository. Those values must be inspected in the actual project's deployment/dashboard before making a deployment-specific claim.

## Decision

**Do not offer remote “sign out this installation” or “revoke this installation's Supabase session” as a capability of the current device registry.** Do not implement account-wide sign-out as a substitute. Keep registry deletion a separate operation and describe it only as removal of a registry entry.

Supabase Auth documents three sign-out scopes:

- `local` terminates the session represented by the supplied/current JWT and leaves other sessions alone;
- `global` terminates all sessions for the user;
- `others` terminates all sessions except the supplied/current one.

The Kotlin client defaults to `local`. The current app calls the local KMPAuth/Supabase sign-out path and has no Auth Admin integration or service-role credential in the client. A global operation would affect the account's other devices and is not an acceptable interpretation of a per-installation action.

The Auth Admin sign-out operation is addressed with the target user's access JWT, not with this application's `device_id`. The registry has neither that JWT nor a trusted mapping from `device_id` to `session_id`; it therefore cannot target an offline installation through the supported integration. Persisting another installation's bearer token to manufacture that mapping is rejected: it would turn the registry into a credential store and increase the impact of a database leak.

Revoking a refresh token is not the same as invalidating an already-issued access JWT. Supabase documents that revoked-session access JWTs remain valid until their `exp` time. The token is stateless and can continue to authenticate requests that only verify its signature and expiry. A server can close this gap for selected operations by checking the JWT's `session_id` against server-side session state, but the current sync RPCs do not perform such a check. Requests already executing when a revocation is recorded are not retroactively cancelled.

**A narrower follow-up is accepted:** implement *sync-only per-installation revocation* in #3909. The server will bind session IDs from verified JWT claims to registered devices, maintain revocation state independently of the registry row, and reject subsequent sync RPC calls for revoked sessions. This is an application-level sync authorization rule, not Supabase Auth sign-out: it will not revoke refresh tokens, invalidate JWTs at unrelated Supabase APIs, or guarantee that the installation is signed out. Both JSON/PostgREST and Protobuf ingress must receive the same decision because they reach the same guarded SQL functions.

## Threat model and guarantees

- `device_id` is an identifier, not hardware attestation or a cryptographic credential. A client holding the account's valid session can submit arbitrary device metadata/IDs. Any future binding must derive `owner_id` and `session_id` on the server from the verified request, never trust caller-supplied identity claims.
- A remote installation may be offline. A server-side sync deny rule can take effect when it next calls a guarded RPC; it cannot notify it while disconnected. Local data remains available offline.
- A sync-only deny rule does not stop that session from calling unrelated Supabase endpoints that do not apply the same check. It must not be labelled “sign out”, “revoke Auth session”, or “remove account access”.
- Registry deletion must not clear revocation state. Otherwise a still-valid JWT could restore sync by registering again.
- Neither registry deletion nor sync-only revocation deletes local Room data, queued outbox operations, backups, or account data. Any future local wipe is a separate destructive action requiring explicit user confirmation and its own tests.
- Legacy clients without a server-recorded session/device binding cannot be individually targeted by this protocol; they retain existing behavior until they register through a compatible client.
- No service-role key or other privileged Supabase credential may be shipped in Android or JVM Desktop builds.

## Consequences

The Devices UI must continue to state that registry removal does not sign out an installation or revoke authorization. If #3909 is implemented, its wording must say that sync is disabled for the registered installation and must state the limits above. A true remote Auth-session revocation remains unsupported unless a future design introduces a safe, supported way for a trusted server to address the target session without storing or accepting an untrusted bearer token.

## Evidence

- Supabase, [Signing out](https://supabase.com/docs/guides/auth/signout): scopes and the fact that revoked access JWTs remain valid until `exp`.
- Supabase, [User sessions](https://supabase.com/docs/guides/auth/sessions): the `session_id` JWT claim and server-side session checks.
- Supabase, [Kotlin sign-out reference](https://supabase.com/docs/reference/kotlin/v2/auth-signout): Kotlin sign-out scopes.
- Repository: `gradle/libs.versions.toml` (Supabase Kotlin 3.9.0); `SupabaseConfig.kt`; `SupabaseClientProvider.kt`; `SupabaseAuthGateway.kt`; `2026-12-17-sync-capabilities-devices.sql`; `2026-12-17-capabilities-device-registry-and-legacy-clients.md`.
- Follow-up: #3909.
