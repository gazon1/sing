package com.singularity.todo.core.sync

/**
 * The id of the profile every account has.
 *
 * The default profile is the account's own namespace: the rows of an account that
 * has no profile of its own live under it, and the repository refuses to delete it
 * (deleting it would empty the account itself).
 *
 * The sync layer needs the id for one reason: a scope that names the default
 * profile is always alive. The profile's row is the truth about a profile's life —
 * the delete removes the row — but the default profile is the one profile that
 * cannot be deleted, and its row may not even exist yet on a fresh install, before
 * the bootstrapper has created it. A guard that refused the default profile would
 * then refuse the very first pull of every account.
 *
 * The repository's own guard says the same thing in the other direction: see
 * `ProfileAwareCurrentUser.isScopeAlive`, which answers `true` for this id without
 * asking the database.
 *
 * ## Why the liveness guard asks only whether the row is there
 *
 * Every pull-side write carries a guard, and the guard answers one question: does
 * the profile's row still exist? The delete removes that row, so the row is the
 * truth about a profile's life, and a write that finds it missing is refused.
 *
 * The question it does not ask is whose the profile is, and that is deliberate:
 *
 * - **The profile's owner column cannot answer it.** `profiles.user_id` is
 *   nullable, and it is null for an ordinary profile: a profile created before an
 *   account signed in carries no owner, and so does a profile created while one was
 *   signed in — `ProfileRepositoryImpl.create` and `ensureDefaults` do not set it.
 *   Only a claim gives those rows an owner (`ProfileDao.claimUnowned`, called by
 *   the account claim). A guard that required the owner to match the scope's owner
 *   would refuse the pull of every account whose profiles were never claimed, and
 *   it would refuse it silently: the pull would simply stop.
 * - **The profile's id is unique.** `profiles.id` is the primary key of the table,
 *   so one id is one profile row and there is nothing for the check to confuse. The
 *   ids are ULIDs (`ProfileId.generate`), and the one reserved id is
 *   [DEFAULT_PROFILE_ID].
 * - **Ownership is answered where it belongs.** The rows the pull writes are keyed
 *   by the scope's own owner, so a scope that names another account's profile
 *   writes into its own namespace and reads nobody else's rows. The profile id is
 *   a namespace in that key, not a claim on it.
 *
 * So the guard stays as it is: the row, and nothing else. Making it owner-aware
 * would be a change of contract rather than a fix, and it would break the ordinary
 * case — see the test `a profile is alive whoever its row says it belongs to` in
 * `SyncProfileLivenessGuardTest`.
 */
const val DEFAULT_PROFILE_ID = "default"
