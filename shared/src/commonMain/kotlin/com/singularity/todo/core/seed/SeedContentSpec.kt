package com.singularity.todo.core.seed

/**
 * The content a seeded task carries around its own fields, written down as one
 * description.
 *
 * ## Why the content is one description and not four calls
 *
 * The content of a task is written in a fixed order - the tags, the steps of
 * the checklist, the file, the note against the file - and the order matters:
 * the note is anchored at a span of the file, so the file has to be there
 * first. The four writes are one thing the seed does, though, and a failure in
 * the last of them has to take back the first three: a profile that holds a
 * tag, a step and a file without the note is half a fixture, and the next run
 * of the same flow finds rows it did not write.
 *
 * So the content is described as a whole - this class - and written by one
 * call, and that call owns the take-back of everything it made. The four
 * writers behind it still take back their own failures; what this class adds
 * is the take-back of the writes that *did* land when a later one did not.
 *
 * It is a description and not a request format: it is what the library writes,
 * not what a link carries. The link's vocabulary is [SeedLinkKeys].
 */
data class SeedContentSpec(
    /** The names of the tags the task is filed under. */
    val tags: List<String> = emptyList(),
    /** The titles of the steps of the task's checklist. */
    val checklist: List<String> = emptyList(),
    /** The file the task carries, and the bytes it holds. */
    val attachment: SeedAttachmentSpec? = null,
    /** The note written against the file. */
    val annotation: SeedAnnotationSpec? = null,
)

/**
 * The file a seeded task carries.
 *
 * The bytes are given, not generated: the seed writes text and a restore has
 * to be able to check the bytes it brings back against the bytes the fixture
 * knows.
 */
data class SeedAttachmentSpec(
    /** The name of the file - a name and not a path. */
    val fileName: String,
    /** The bytes of the file. */
    val content: String,
)

/**
 * The note written against the seeded task's file.
 *
 * The quote is the span of the file the note points at: the note is written
 * against a place in the document, and a note without a place is a note that
 * points at nothing.
 */
data class SeedAnnotationSpec(
    /** The text of the span the note is written against. */
    val quote: String,
    /** The text of the note. */
    val note: String,
)
