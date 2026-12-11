package com.singularity.todo.core.seed

/**
 * The query-key vocabulary of the `todo-debug://seed` deep link.
 *
 * One owner for the keys the debug activity reads and the keys a flow may write.
 * An unknown key is a typo or a retired capability; the activity reports it by
 * name instead of ignoring it.
 */
object SeedLinkKeys {
    const val TASK = "task"
    const val DESC = "desc"
    const val DUE = "due"
    const val UPDATED_AT = "updatedAt"
    const val BLOCKED_BY = "blockedBy"
    const val ID = "id"
    const val COUNT = "count"
    const val NOTE = "note"
    const val LINK_TO = "linkTo"
    const val PROJECT = "project"

    /**
     * The tags a seeded task is filed under, by name.
     *
     * The name, not the id: the link cannot know the id the app gave the tag,
     * exactly as `inProject=` cannot. A name that is not there yet is created
     * — a tag is a word the profile learns, not a row the profile must have.
     */
    const val TAG = "tag"

    /**
     * The steps of the seeded task's checklist, by title.
     *
     * A checklist is a list, and a list in a query string is a list of titles
     * separated by `;` — a comma would have been a title of its own.
     */
    const val CHECKLIST = "checklist"

    /**
     * The file attached to the seeded task, by name.
     *
     * The name is the file's name and its content is a known text: a fixture
     * whose bytes cannot be written down cannot be checked after a restore.
     */
    const val ATTACHMENT = "attachment"

    /**
     * The note written against the seeded task's attachment.
     *
     * An annotation is a note against a *span* of a text file, so it needs the
     * file the `attachment=` key names. Without that file there is nothing to
     * write against, and the seed fails rather than leaving a note that
     * points at nothing.
     */
    const val ANNOTATION = "annotation"

    /**
     * The priority of a seeded task: `none`, `low`, `medium`, `high` or `urgent`.
     *
     * A task's priority is one of the properties a screenshot shows, and a seed
     * that cannot write it can only produce a task that looks like every other
     * task.
     */
    const val PRIORITY = "priority"

    /**
     * The project a seeded task belongs to, by the project's name.
     *
     * The name, not the id: the link that seeds the task cannot know the id the
     * app gave the project, exactly as `parent=` cannot — and a project that is
     * not there fails the seed instead of leaving the task in no project at all.
     */
    const val IN_PROJECT = "inProject"

    /**
     * The parent of a seeded project, by the parent's id.
     *
     * A project below another one is what makes the menu's hierarchy a
     * hierarchy: the Android menu lists the root projects only, so a child is
     * only reachable through its parent, and a fixture that cannot write a
     * child cannot reach one either.
     */
    const val PARENT = "parent"

    /**
     * How many projects to seed at once.
     *
     * A profile with a hundred projects is a fixture — the menu's folded
     * section exists for it — and a hundred deep links are not a way to make
     * one.
     */
    const val PROJECTS = "projects"
    const val PROFILE = "profile"
    const val SESSION = "session"
    const val RESET = "reset"
    const val CLEANUP = "cleanup"

    /**
     * How long the seed waits before it writes anything, in milliseconds.
     *
     * A link that names a hold is a link that is *running* for a while: the
     * next link that arrives finds the seed still in progress and waits in
     * the queue behind it. It is the way to put two links in the queue
     * together on purpose — the order the queue keeps is only observable
     * when there is something to wait for.
     */
    const val WAIT = "wait"

    /** What the key does to the profile. */
    enum class Kind {
        /** Creates or updates one entity. */
        Seed,

        /** Changes the session instead of the content. */
        Session,

        /** Deletes instead of seeding. */
        Delete,

        /** Changes how the seed is written. */
        Modifier,
    }

    val kinds: Map<String, Kind> =
        mapOf(
            TASK to Kind.Seed,
            NOTE to Kind.Seed,
            PROJECT to Kind.Seed,
            PROJECTS to Kind.Seed,
            PROFILE to Kind.Seed,
            TAG to Kind.Modifier,
            CHECKLIST to Kind.Modifier,
            ATTACHMENT to Kind.Modifier,
            ANNOTATION to Kind.Modifier,
            DESC to Kind.Modifier,
            DUE to Kind.Modifier,
            UPDATED_AT to Kind.Modifier,
            BLOCKED_BY to Kind.Modifier,
            ID to Kind.Modifier,
            PARENT to Kind.Modifier,
            COUNT to Kind.Modifier,
            LINK_TO to Kind.Modifier,
            PRIORITY to Kind.Modifier,
            IN_PROJECT to Kind.Modifier,
            SESSION to Kind.Session,
            RESET to Kind.Delete,
            CLEANUP to Kind.Delete,
            WAIT to Kind.Modifier,
        )

    val all: Set<String> = kinds.keys

    val deleteKeys: Set<String> = kinds.filterValues { it == Kind.Delete }.keys

    /** The keys in [keys] that this vocabulary does not know, in input order. */
    fun unknown(keys: Iterable<String>): List<String> = keys.filterNot { it in all }
}

/**
 * The vocabulary of the `reset=` value.
 *
 * The key says *that* something is deleted; the value says *what*. The two
 * targets are different kinds of thing: `content` is the profile's rows, and
 * `backupKey` is the device key the archives are sealed under — a secret that
 * lives in the platform keystore, not in the database, and that no row of the
 * profile carries.
 *
 * The second target exists because the device key is asked for **once per
 * device**: a flow that drives the password dialog can reach it on a fresh
 * install and never again on the same device, so the flow that covers it
 * cannot be run twice against one device without forgetting the key first.
 * That is what `reset=backupKey` is for — the same role `reset=content` plays
 * for the rows.
 */
object SeedResetTargets {
    /** The active profile's content: tasks, notes, projects and the rest. */
    const val CONTENT = "content"

    /** The device key the archives are sealed under, and its wrapped block. */
    const val BACKUP_KEY = "backupKey"

    /** Every target the vocabulary knows. */
    val all: Set<String> = setOf(CONTENT, BACKUP_KEY)

    /**
     * The target a `reset=` value names, or null when it names none.
     *
     * An absent or empty value names the content reset: `reset=content` is
     * what the suite has always sent, and a link that says `reset=` alone has
     * always meant the same thing.
     */
    fun parse(raw: String?): String? =
        when (raw) {
            null, "", CONTENT -> CONTENT
            BACKUP_KEY -> BACKUP_KEY
            else -> null
        }
}

/**
 * The `count=` fixture size: one task per seed unless the link asks for more.
 *
 * Bounded so a malformed debug link cannot ask the device to write an unbounded
 * number of rows. Absent means one; anything outside `1..MAX` is invalid, and the
 * seed refuses it rather than silently coercing.
 */
object SeedCount {
    /** The largest fixture a single debug link may seed. */
    const val MAX = 10_000

    /** The count a `count=` value means, or null when the value is not valid. */
    fun parse(raw: String?): Int? =
        if (raw == null) {
            1
        } else {
            raw.toIntOrNull()?.takeIf { it in 1..MAX }
        }
}
