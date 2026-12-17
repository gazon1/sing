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
 */
const val DEFAULT_PROFILE_ID = "default"
