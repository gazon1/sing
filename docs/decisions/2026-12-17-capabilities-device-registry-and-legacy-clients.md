---
title: "Capabilities-aware sync, the device registry, and already-released clients"
date: 2026-12-17
status: accepted
tags: [sync, profiles, protocol, server, devices]
issue: "#3662"
---

# Capabilities-aware sync, the device registry, and already-released clients

## Context

PR #3662 added `DocType.Profile`: a profile became a document in the account
scope. That makes a new kind of sync event, and devices signed into one account
do not update at the same moment. A new device must receive profile events; an
already-released device does not know what a profile event is and must keep
syncing the six types it understands without receiving an event it cannot decode.

One global `protocolVersion` is not the right answer. The event shape did not
break for the legacy types, so bumping the version would make old clients drop
events they can still apply (`PullEventHandler` refuses an event above its
protocol version). Compatibility here is a list of document types, not a single
number.

There is also no server-side answer to "which devices of this account are on an
old build, and which are just offline?" A list of devices is both the new UI
section and the data behind its update warning.

## Decision

### Capabilities

`SyncContract` declares the Kotlin capability sets once, explicitly:

- `LEGACY_CAPABILITIES` — the six types from before `Profile` (`task`, `note`,
  `project`, `tag`, `tag_group`, `time_entry`). It is deliberately **not**
  derived from `DocType.entries`, which already contains `Profile`.
- `CURRENT_CAPABILITIES` — `LEGACY_CAPABILITIES + DocType.Profile`, and the same
  set as `SYNCABLE_DOC_TYPES`.
- `wireCapabilityKeys()` serialises a set as a sorted JSON array of `DocType.key`
  strings; `capabilitiesFromWire()` ignores unknown keys.

The server has the same two sets in `sync_legacy_capabilities()` and
`sync_current_capabilities()`. `protocol_version` stays `1`: it says the event
envelope shape, while capabilities say which entity types a client can apply.

### Capabilities-aware pull

`sync_events_since` gained a trailing `p_capabilities jsonb default null`; the
old three-argument and two-argument signatures are dropped so no old overload
can be selected by a call with fewer arguments. The function has defaults for
`p_profile` and `p_capabilities`, so the old two-argument call still resolves to
the one implementation.

Two response shapes are deliberate:

- **No `capabilities` argument (old call).** The server records one aggregate
  observation of the account's legacy activity in `sync_legacy_clients`, filters
  the events to `LEGACY_CAPABILITIES`, and returns the old JSON **array**. An
  old client never needs a new handshake and never sees a profile event.
- **With `capabilities` (new call).** The server returns
  `{events, nextLsn, hasMore}`. A page window is the first `limit` events of the
  scope regardless of type; supported events are selected from that window; rows
  filtered out still advance `nextLsn`, so they cannot pin a cursor or produce an
  endless run of empty pages. `hasMore` says whether any row remains after
  `nextLsn`. The client applies the supported events and advances its stored
  cursor to `nextLsn` only when no supported event stalled. An unsupported event
  that still reaches the client (a wrong server or damaged response) is carried
  as `SyncProtocolViolation`, logged and crash-reported, and the rest of the page
  still applies; it is not silently ignored.

The pull filter keeps `owner_id = auth.uid()` and `SECURITY DEFINER`;
capabilities never widen the caller's scope.

### Profile recovery after a legacy client updates

A legacy client advancing its cursor over a later legacy event can miss a
profile create or tombstone that sits below that cursor. The filtered feed
cannot selectively replay those rows to this client without an acknowledgement
protocol, and the warning about an outdated device is not a data repair.

So the capabilities-aware client reconciles an owner-derived snapshot of the
account's profile documents (`sync_profile_snapshot()`) once per process before
reading the feed. The snapshot includes live documents and tombstones in the same
document shape the feed uses. It is applied through the ordinary profile pull
handler, so live rows upsert and tombstones remove the profile with its content;
applying it repeatedly is idempotent. A snapshot fetch/apply failure fails the
pull without advancing the stored cursor and is retried next cycle. The snapshot
runs before the feed so any newer events pulled afterwards win. This is a
profile bootstrap, not an acknowledgement protocol, and it does not change the
legacy RPC.

### Device registry

Each installation has one stable UUID, stored in the existing
`DataStoreSessionStore` key `sync_device_id`. `DeviceIdProvider.getOrInitStableDeviceId()`
returns the stored id; `getOrInitDeviceId()` keeps returning the HLC node id
(`<stable-id>:<per-process nonce>`) so two processes sharing one database still
mint distinct HLC nodes without minting a second registry identity. The
per-scope `SyncStateEntity.deviceId` is not used: it is a scope row, not an
installation. No hardware identifier is read; the display name is
`Settings.Global.DEVICE_NAME`/`Build.MODEL` on Android and the host name or
`Desktop` on the JVM.

The server stores devices in `sync_devices` keyed by `(owner_id, device_id)`
with `device_name`, `platform`, `app_version`, `protocol_version`, `capabilities`,
`last_seen_at`, `created_at`, RLS scoped to the owner, and `sync_register_device`
doing an owner-derived UPSERT. `owner_id` is always `auth.uid()`. Concurrent
registrations of one device resolve onto one row. `sync_list_devices()` returns
the account's rows with server-computed `active`, `needsUpdate` and
`missingCapabilities`. `sync_delete_device(device_id)` deletes only the caller's
registry row; it never deletes documents, tasks, sync history or local app data,
and it is neither a sign-out nor an authorization-session revocation. Session
revocation remains a separate mechanism that this registry does not implement.

The new client registers and refreshes its heartbeat inside `syncOnce()`,
throttled to once per `DEVICE_HEARTBEAT_INTERVAL_MINUTES` (5 minutes) for an
unchanged payload and retried on the next cycle after a failure. A registry
failure is logged and crash-reported as `sync.device_registration_failed`, never
stops push/pull and is never remembered as a success. An updated device sends
the same `device_id` with its new capabilities, so the server clears
`needsUpdate` on the next successful handshake. No local app-version comparison
is used as a substitute for that handshake.

### Freshness and legacy fallback

`SyncContract.DEVICE_ACTIVE_WINDOW_DAYS` (30) and the SQL
`sync_device_active_window()` declare the one freshness window; the server
computes `active` and the UI trusts the flag. An inactive device stays listed
with its compatibility flag and does not keep the update warning alive. A device
that has been offline and returns is refreshed by its next registration; if it
still sends legacy capabilities the warning returns, and if it sends current
capabilities the warning clears.

An old client has no device id; `sync_legacy_clients` holds one account-level
`last_seen_at` observation instead. It is returned separately as
`legacyObservation`, shown with its own message, never rendered as a named
device, and expires when it leaves the freshness window. Registration or a
capabilities handshake from any other installation never clears this
observation; only another legacy call can refresh it, and only the freshness
window can expire it.

### Settings UI

The existing Sync settings tab gained a Devices section driven by
`DeviceRegistryRepository`. It lists registered devices with name, platform,
version, last activity, activity status (`Inactive` or `Up to date`) and
compatibility status (`Update required`), keeping the two independent. The
warning appears while an active device is outdated or an active legacy
observation exists. A registry load failure is shown beside the section (with a
stale marker if last-known devices remain) and does not change sync status or
error state. Deleting a device goes through an explicit confirmation dialog.

### Adding a new `DocType` without breaking old clients

1. Add the enum value and its document model/handler; add it to
   `SyncContract.CURRENT_CAPABILITIES` (or the next explicit capability set),
   leaving `LEGACY_CAPABILITIES` unchanged.
2. Add the table/type mapping to `sync_table_for`, the fields to
   `sync_field_allowlist`, and the key to `sync_current_capabilities()` in a new
   server migration; keep `sync_legacy_capabilities()` unchanged.
3. Keep `CURRENT_PROTOCOL_VERSION` at the event-envelope version unless the
   envelope itself breaks. Old clients stay on the array RPC shape and receive
   only legacy types; new clients send the full capability list and receive the
   new type. Never make an old client pass a parameter it does not know.

## Rationale

Explicit capabilities describe the actual compatibility fact and allow the
server to filter before the response is built. A defaulted capability parameter
keeps old RPC calls working without maintaining a second unfiltered overload
that an old call could still select. The aggregate legacy observation avoids
inventing a device id or name for clients that never sent one.

## Consequences

- The old pull call remains an array; the new call returns an object with cursor
  metadata. `SupabaseSyncApiClient` keeps the old `getEventsSince` path and adds
  `getEventsSincePage` for the new shape.
- An old client's cursor advances over events it cannot apply; after it updates,
  the once-per-process profile snapshot restores the current live profiles and
  tombstones, including those below its saved cursor, before the feed resumes.
  Events are not replayed through the legacy array feed.
- A registry delete is bookkeeping only: documents, sync history, local data,
  sign-in state and authorization sessions are untouched, and session
  revocation is not implemented here.
- The legacy observation cannot be linked to the updated installation, so it
  disappears by expiry rather than on any other installation's handshake; a
  registered device with legacy capabilities clears on its own handshake.

## Links

- PR #3662, issues #3662 / #3627
- `docs/decisions/2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope.md`
- `infra/supabase/migrations/2026-12-16-sync_profile_documents.sql`
- `infra/supabase/migrations/2026-12-17-sync-capabilities-devices.sql`
- `infra/supabase/migrations/2026-12-18-sync-profile-snapshot.sql`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncContract.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/DeviceRegistry.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/DeviceRegistrationService.kt`
- `shared/src/commonMain/kotlin/com/singularity/todo/feature/sync/presentation/DevicesSection.kt`
- `docs/sync-server-integration-test.sql`, `infra/supabase/tests/upgrades/2026-12-16-profile-migration-regression.sql`
