package com.singularity.todo.core.coroutines

import kotlinx.coroutines.CoroutineScope

/**
 * The scope that owns the writes which must outlive the screen that started them.
 *
 * ## The failure it exists for
 *
 * A draft is flushed by the pop that leaves the screen it belongs to: the pop runs
 * the screen's side effect, and then the entry — and with it the ViewModel that owns
 * the draft — is destroyed. If the write rode on that ViewModel's scope, the write
 * would be a child of a job the pop cancels, and the edit the user made would be
 * thrown away by the very gesture that was supposed to keep it (#3292).
 *
 * So the write does not belong to the screen. It belongs to the application: this
 * scope is created once by the composition root and is not cancelled while the
 * process lives, and a write started on it finishes whatever happens to the screen
 * that started it.
 *
 * It is for the writes a *navigation* owes — the one the pop asks for. A write that
 * belongs to a screen (the debounced write of an ordinary edit) stays on that
 * screen's scope and is cancelled with it; giving every write this much life would
 * blur the difference between the two.
 *
 * ## Why it is a wrapper and not a bare [CoroutineScope]
 *
 * A scope injected as a plain `CoroutineScope` says nothing about *why* it is
 * long-lived, and the next caller picks one up by type and hands a ViewModel's scope
 * to a write that has to survive the ViewModel. The wrapper carries the intent with
 * the value, so the mistake has to be made on purpose.
 *
 * ## What it is not
 *
 * It is not a place to hang long-running work: a write that belongs to a screen is
 * the screen's, and it goes to the screen's scope. This scope is for the writes that
 * are *owed to a navigation* — the ones whose completion is the navigation's
 * contract, not the screen's.
 */
class PersistenceScope(val scope: CoroutineScope)
