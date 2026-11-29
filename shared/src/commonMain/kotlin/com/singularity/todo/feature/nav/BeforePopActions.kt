package com.singularity.todo.feature.nav

/**
 * The side effects that ride along with a pop — scoped to the entry that is popped.
 *
 * A screen whose back press *is* the navigation's back press must not register a
 * back handler of its own: the handler would shadow the navigation's, and the
 * platform's predictive back would have nothing to preview (issue #3292).
 *
 * What the screen still owes the pop — a draft that has to be written before its
 * entry leaves the stack — is registered here instead, and runs with the pop.
 *
 * The actions belong to the *entry* they were registered for, not to the
 * navigation as a whole. The app keeps several back stacks in use at the same
 * time, and a pop in one of them must not write another stack's draft: a task
 * detail in one stack and a note in another are two independent screens with two
 * independent drafts. So an action is registered under the key of the entry it
 * belongs to, and a pop runs the actions of the entry it is leaving — and only
 * those.
 *
 * The keys are compared by identity, not by value: two stacks can hold two equal
 * routes (the same task, opened from two places), and each of them is its own
 * entry with its own draft.
 */
class BeforePopActions {
    private val actions = mutableListOf<Registration>()

    private class Registration(val owner: AppNavKey, val action: () -> Unit)

    /** Registers [action] to run before the entry [owner] is popped. */
    fun register(
        owner: AppNavKey,
        action: () -> Unit,
    ) {
        actions += Registration(owner, action)
    }

    /** Forgets the action [owner] registered — the screen that registered it has left. */
    fun unregister(
        owner: AppNavKey,
        action: () -> Unit,
    ) {
        actions.removeAll { it.owner === owner && it.action === action }
    }

    /**
     * Runs the actions registered for the entry [owner] — the entry that is being popped.
     *
     * They run in the order the screens registered them, and they stay registered:
     * a screen that is still on the screen owes the next pop its side effect too.
     */
    fun run(owner: AppNavKey) {
        actions.filter { it.owner === owner }.forEach { it.action() }
    }
}
