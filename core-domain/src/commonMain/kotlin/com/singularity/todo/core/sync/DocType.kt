package com.singularity.todo.core.sync

/**
 * Document types that can be synchronized.
 * Matches the Flutter sync_core DocType.keys.
 */
enum class DocType(val key: String) {
    Task("task"),
    Note("note"),
    Project("project"),
    Tag("tag"),
    TagGroup("tag_group"),
    TimeEntry("time_entry"),
    Profile("profile"),
    ;

    /**
     * Whether a document of this type belongs to the **account** rather than to
     * one of the account's profiles.
     *
     * A profile is a namespace of the account, and the list of namespaces is one
     * list per account: a device working in `work` still has to learn that `home`
     * was deleted. So a profile document is stored in the account scope — the scope
     * whose profile id is empty — and the server hands it to every profile's feed.
     *
     * See ADR `2026-12-16-the-profile-deletion-travels-as-a-document-at-account-scope`.
     */
    val isAccountScoped: Boolean get() = this == Profile

    companion object {
        fun fromKey(key: String): DocType = entries.first { it.key == key }
    }
}
