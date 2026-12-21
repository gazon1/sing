package com.singularity.todo.feature.tasks.domain.model

/**
 * Every draft key the task editor restores from — declared once.
 *
 * ## Why the declaration lives here
 *
 * The draft is the only channel between the screen that starts a task and the
 * editor that finishes it. Two screens write into it — the agenda and the
 * calendar — and each of them used to build its own key string, in two places
 * each: once when writing the draft and once when naming the key to read it
 * back. A key that is built twice is a key that can drift, and the failure is
 * silent: the editor opens with an empty draft and the user has no idea why.
 *
 * The keys are built here, once, and the screens pass the finished key to the
 * editor as [com.singularity.todo.feature.tasks.presentation.nav.TasksRoute.Create.draftKey].
 *
 * ## Why this is an enum and not a list of constants
 *
 * A list of constants and a list of prefixes to clear are two lists, and two
 * lists drift: a key that is written enters one of them and not the other, and
 * the draft of a profile that was reset comes back. The enum is the one
 * declaration — the key and the decision about it stand together, so a key
 * cannot be declared without saying what a profile reset does with it.
 *
 * The decision has no default on purpose: a key that does not say is a key
 * nobody decided about, and the compiler says so rather than the person.
 *
 * @see com.singularity.todo.feature.tasks.presentation.viewmodel.TaskCreateDeps.DRAFT_KEY
 */
enum class EditorDraftKey(
    /** The key the draft is written under. */
    val key: String,
    /**
     * Whether a profile reset clears the drafts under this key.
     *
     * Every draft the editor writes belongs to the profile it was written in, so
     * a reset of that profile has to take it with it: a draft that survives the
     * reset is restored by the next editor, and the user believes the profile is
     * empty. A key that is *not* profile-owned — a draft that belongs to the app
     * rather than to a profile — says so here, and only here.
     */
    val clearedOnProfileReset: Boolean,
) {
    /**
     * The generic create-editor draft.
     *
     * The autosave writes here, and the editor reads here when no other key was
     * given. A draft restored from elsewhere is still autosaved here — the
     * autosave has one key because it has one draft.
     */
    TaskCreate("task_create_draft", true),

    /**
     * The prefix every agenda-section draft key starts with.
     *
     * The section id is the tail of the key, so the prefix is what a caller
     * needs to clear *every* section draft at once — and what a caller needs to
     * name the namespace without knowing which sections exist.
     */
    AgendaSectionPrefix("section_create_draft_", true),

    /**
     * The draft the calendar writes when the user starts a task on several dates.
     *
     * One key, not one per combination of dates: the calendar writes the dates
     * it selected into the draft, and the draft is read back once.
     */
    CalendarMultiDate("calendar_create_draft", true),

    /**
     * The draft the agenda writes when the user starts a task on several dates
     * from the date picker in the top bar.
     *
     * A key of its own, not the calendar's: the two screens write different
     * drafts, and a shared key would let one screen's draft be restored in the
     * other.
     */
    AgendaMultiDate("agenda_multi_date_draft", true),
}

/**
 * The draft keys the create editor reads and writes.
 *
 * The keys themselves are declared in [EditorDraftKey] — this is the name the
 * app's own code uses for them. Two names for one thing would be one more place
 * to drift, so the names here are the declaration read out.
 */
object TaskDraftKeys {
    /** The generic create-editor draft. */
    val TASK_CREATE: String = EditorDraftKey.TaskCreate.key

    /** The prefix every agenda-section draft key starts with. */
    val AGENDA_SECTION_PREFIX: String = EditorDraftKey.AgendaSectionPrefix.key

    /** The draft the calendar writes when the user starts a task on several dates. */
    val CALENDAR_MULTI_DATE: String = EditorDraftKey.CalendarMultiDate.key

    /** The draft the agenda writes when the user starts a task on several dates. */
    val AGENDA_MULTI_DATE: String = EditorDraftKey.AgendaMultiDate.key

    /**
     * The draft the agenda writes when the user starts a task inside a section.
     *
     * @param sectionId the section the task is started in.
     */
    fun agendaSection(sectionId: String): String = AGENDA_SECTION_PREFIX + sectionId

    /**
     * Every draft key the task editor restores from — the app's draft namespace.
     *
     * ## Why the list is derived
     *
     * The editor reads a draft from one of the declared keys, and a caller that
     * has to empty that namespace — the instrumented harness that opens the editor
     * on an empty draft, the profile reset that erases the profile's content -
     * must clear exactly those keys and nothing else. A caller that keeps its own
     * list is a list that drifts: a new prefill key reaches the app and not the
     * caller, and the caller then clears a namespace the editor no longer reads
     * while the editor restores a draft the caller believed it had removed.
     *
     * The list is therefore not written out: it is read off the declaration, and
     * a key that the declaration does not clear on a profile reset is not in it.
     */
    val EDITOR_RESTORE_PREFIXES: List<String> = restorePrefixes(EditorDraftKey.entries)

    /**
     * The prefixes to clear, read off a list of declared keys.
     *
     * The rule and the declaration are apart on purpose: the rule can be asked
     * about a list of its own, so the case a key that is *not* cleared on a
     * profile reset can be asked about without a key like that existing in the
     * app today.
     */
    internal fun restorePrefixes(keys: List<EditorDraftKey>): List<String> =
        keys.filter { it.clearedOnProfileReset }.map { it.key }
}
