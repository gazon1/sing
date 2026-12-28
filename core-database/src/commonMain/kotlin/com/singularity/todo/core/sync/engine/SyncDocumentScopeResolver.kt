package com.singularity.todo.core.sync.engine

import io.github.gazon1.syncengine.contract.SyncScope

/**
 * Resolves the scope a document's confirmed state belongs to.
 *
 * ## Why the adapter asks
 *
 * A confirmation carries no scope: the contract says so, because the scope of a
 * document is the scope the document belongs to, and that is a fact about the document
 * rather than about the pull that happened to deliver it. An account-scoped document —
 * the profile list of an account — belongs to the account even when the pull runs in
 * another profile, and a document that belongs to a profile belongs to it whatever the
 * active profile is.
 *
 * The adapter therefore does not derive the scope from the pull, and it certainly does
 * not derive it from the UI's notion of the active profile: the mapping from a document
 * type to its scope is the application's, and the adapter is handed it.
 *
 * The default is the pull's own scope, which is right for a consumer whose documents
 * all live in the profile the pull works in.
 */
fun interface SyncDocumentScopeResolver {
    /**
     * The scope the confirmed state of a document of [documentType] belongs to.
     *
     * @param pullScope the scope the pull runs in.
     * @param documentType the stable document-type key of the document.
     */
    fun resolve(
        pullScope: SyncScope,
        documentType: String,
    ): SyncScope

    companion object {
        /**
         * The resolver of a consumer whose documents all live in the pull's scope.
         *
         * The default of the adapter's constructor, and the honest answer for a
         * consumer with no account-scoped documents: the document belongs to the scope
         * the pull is about.
         */
        val PullScope: SyncDocumentScopeResolver = SyncDocumentScopeResolver { pullScope, _ -> pullScope }
    }
}
