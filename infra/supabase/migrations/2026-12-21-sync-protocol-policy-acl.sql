-- The protocol policy is not a public entry point.
--
-- ## What was wrong
--
-- `2026-12-18-sync-protocol-compatibility.sql` created `sync_protocol_policy()`
-- and never revoked it. A function is executable by `PUBLIC` unless it says
-- otherwise, and `PUBLIC` includes `anon` -- so the compatibility gate was
-- readable by an unauthenticated caller, and every other `sync_*` function in the
-- schema has been revoked from `PUBLIC`, `anon` and `authenticated` on purpose.
--
-- The client never calls it: the policy is the server's own statement of which
-- protocol versions it accepts, and `sync_batch_apply` reads it. Nothing in the
-- client or in the ingress calls it either. So it is not an entry point, and the
-- invariant the integration test states -- the entry points are the only `sync_*`
-- functions a caller may run, and `anon` may run none of them -- held everywhere
-- except here.
--
-- ## What this file does
--
-- Revokes the function from `PUBLIC`, `anon` and `authenticated`, and grants it to
-- `service_role`. The server's own functions run as their definer, so
-- `sync_batch_apply` still reads the policy; only a caller that used to read it
-- directly loses the ability.
--
-- See ADR `2026-12-21-the-server-refuses-to-resurrect-a-deleted-profile.md`.

revoke all on function public.sync_protocol_policy() from public, anon, authenticated;
grant execute on function public.sync_protocol_policy() to service_role;
