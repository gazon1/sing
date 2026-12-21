package com.singularity.todo.core.seed

import com.singularity.todo.core.attachments.annotation.MAX_ANNOTATION_QUOTE_CHARS
import com.singularity.todo.core.files.FileCategory
import com.singularity.todo.core.files.MimeTypes

/**
 * The rules the content keys of a seed link have to hold before anything is written.
 *
 * ## Why the rules are checked first
 *
 * The content of a task is written *after* the task: a tag, a checklist step, a
 * file and a note are rows that hang on it. A link whose content cannot be
 * written as asked - a note against a file that is not there - therefore used to
 * fail halfway through: the task and the tag were already on the device, and the
 * seed said it had failed. The profile then held half a fixture, and the next
 * run of the same flow found rows it did not write.
 *
 * So the cross-parameter rules are checked *before* the first write. A link that
 * cannot be written as asked writes nothing at all and says why.
 *
 * The rules live here, and not in the debug activity, because they are about the
 * vocabulary of the link - the keys and what they mean to each other - and the
 * vocabulary is the library's.
 */
object SeedContentRules {
    /**
     * Checks the content keys of [params] against each other.
     *
     * @throws IllegalArgumentException when the content cannot be written as asked.
     */
    fun validate(params: Map<String, String>) {
        val annotation = params[SeedLinkKeys.ANNOTATION]
        val attachment = params[SeedLinkKeys.ATTACHMENT]
        // A note that points at nothing is not a fixture: the annotation is a
        // note against a span of the file, and there is no file to point at.
        require(annotation == null || attachment != null) {
            "an annotation needs the file it is written against; name it with " +
                "'${SeedLinkKeys.ATTACHMENT}=<file name>'"
        }
        attachment?.let { fileName -> validateFileName(fileName) }
    }

    /**
     * Checks the content a caller asks to be written against each other.
     *
     * The rules are checked *before* the first write, for the reason the link
     * rules are: a fixture that cannot be written as asked writes nothing at
     * all. A note whose quote is not the text of the file is such a fixture -
     * the note would be written against a span the file does not hold, and it
     * would be stale the moment it was written.
     *
     * @throws IllegalArgumentException when the content cannot be written as asked.
     */
    fun validate(spec: SeedContentSpec) {
        val annotation = spec.annotation
        val attachment = spec.attachment
        // A note that points at nothing is not a fixture: the annotation is a
        // note against a span of the file, and there is no file to point at.
        require(annotation == null || attachment != null) {
            "an annotation needs the file it is written against"
        }
        attachment?.let { file -> validateFileName(file.fileName) }
        if (annotation == null || attachment == null) return

        val quote = annotation.quote
        require(quote.isNotEmpty()) { "an annotation needs a quote to point at" }
        require(quote.length <= MAX_ANNOTATION_QUOTE_CHARS) {
            "an annotation quotes $quote.length characters; the limit is $MAX_ANNOTATION_QUOTE_CHARS"
        }
        // The quote is a *copy* of the text the note points at: the range the
        // note is written against starts at the beginning of the file, so the
        // quote has to be the text the file holds there. A quote the file does
        // not hold is a note that resolves to nothing.
        require(attachment.content.startsWith(quote)) {
            "the quote of an annotation is the text the file holds at the start of it; " +
                "'$quote' is not the beginning of '${attachment.fileName}'"
        }
    }

    /**
     * Checks the name of a seeded file.
     *
     * The name is a file's name and not a path: the seed writes one file, under
     * the attachment directory, and a name that carries a separator names a place
     * rather than a file.
     *
     * @throws IllegalArgumentException when the name cannot be a file's name.
     */
    fun validateFileName(fileName: String) {
        require(fileName.isNotBlank()) { "an attachment needs a name" }
        require(
            !fileName.contains('/') &&
                !fileName.contains('\\') &&
                fileName != "." &&
                fileName != "..",
        ) {
            "an attachment is named by its file name, not by a path: '$fileName'"
        }
        require(isTextFileName(fileName)) {
            "a seeded file holds text: '$fileName' names a format the app reads as something else"
        }
    }

    /**
     * Whether a file of this name can hold the text the seed writes.
     *
     * The seed writes text and nothing else: the bytes of a seeded file are
     * a name and a sentence. So the name has to be one the app reads as text
     * — a file named after a picture or after a document would carry a text
     * under a type that says otherwise, and the app would hand it to a
     * viewer that cannot show it.
     *
     * The app's own table decides what a name means ([MimeTypes]): a name it
     * knows is judged by the kind it knows it for, and a name it does not know
     * is a text file here — the seed writes text, and a name the app has no
     * opinion about cannot promise anything else.
     */
    fun isTextFileName(fileName: String): Boolean {
        val extension = MimeTypes.extensionOf(fileName) ?: return true
        val knownToTheApp =
            extension in MimeTypes.supportedExtensions ||
                MimeTypes.classifyExtension(extension) != FileCategory.External
        if (!knownToTheApp) return true
        return MimeTypes.classifyExtension(extension) == FileCategory.Text
    }
}
