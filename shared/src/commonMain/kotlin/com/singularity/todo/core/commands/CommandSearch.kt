package com.singularity.todo.core.commands

/**
 * How the palette finds a command.
 *
 * The matcher is deliberately small and predictable: the words of the title
 * and the keywords of the command, matched in order, with the obvious
 * matches ranked first. A person typing "comp" wants the command that is
 * called "Complete task" to be the first row, and a person typing "done"
 * wants to find it too — which is what the keywords are for.
 *
 * There is no third-party matcher here. A fuzzy matcher is a dependency, a
 * dependency is a thing to keep up to date, and the one job this matcher has
 * to do is small enough to be written down: the rules below are the rules the
 * palette obeys, and a test can hold them to that.
 *
 * The ranking is total and stable: two commands with the same score are
 * ordered by their titles and then by their ids, so the same query always
 * draws the same list in the same order.
 */
object CommandSearch {
    /** An exact match of the whole title. */
    private const val EXACT_TITLE = 1000

    /** The title starts with the query. */
    private const val TITLE_PREFIX = 800

    /** A word of the title starts with the query. */
    private const val WORD_PREFIX = 700

    /** The query's letters appear in the title in order, but not at the start. */
    private const val SUBSEQUENCE = 400

    /**
     * A keyword match is worth less than a title match.
     *
     * The keywords exist so that a command can be found by a word the title
     * does not carry; they are not a second title, and a command whose title
     * starts with the query is the one the person meant.
     */
    private const val KEYWORD_WEIGHT = 3

    private const val KEYWORD_DIVISOR = 4

    /**
     * The commands that match [query], best first.
     *
     * An empty query matches everything, in the order it was given — the
     * palette opens on the list of the commands of the current context, and
     * that order is the order the screen meant them in.
     */
    fun rank(
        actions: List<CommandAction>,
        query: String,
    ): List<CommandAction> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return actions
        val scored =
            actions.mapNotNull { action ->
                score(action, needle)?.let { action to it }
            }
        return scored
            .sortedWith(
                compareByDescending<Pair<CommandAction, Int>> { it.second }
                    .thenBy {
                        it.first.command.title
                            .lowercase()
                    }.thenBy { it.first.id.value },
            ).map { it.first }
    }

    /**
     * The score of one command against the query, or null when it does not match.
     */
    private fun score(
        action: CommandAction,
        needle: String,
    ): Int? {
        val title = scoreText(needle, action.command.title)
        val keyword =
            action.command.keywords
                .mapNotNull { scoreText(needle, it) }
                .maxOrNull()
                ?.let { it * KEYWORD_WEIGHT / KEYWORD_DIVISOR }
        return when {
            title == null && keyword == null -> null
            title == null -> keyword
            keyword == null -> title
            else -> maxOf(title, keyword)
        }
    }

    /**
     * The score of one piece of text against the query.
     *
     * The text is matched as a whole and, failing that, as the sequence of
     * its letters: "cpt" finds "Complete task" because the letters are there
     * in that order.
     */
    private fun scoreText(
        needle: String,
        text: String,
    ): Int? {
        val haystack = text.trim().lowercase()
        if (haystack == needle) return EXACT_TITLE
        if (haystack.startsWith(needle)) return TITLE_PREFIX - (haystack.length - needle.length)
        val words = haystack.split(' ', '-', '_')
        val wordIndex = words.indexOfFirst { it.startsWith(needle) }
        if (wordIndex >= 0) return WORD_PREFIX - wordIndex
        return subsequenceScore(needle, haystack)
    }

    /**
     * The score of a match that is not at the start: the letters of the query
     * are there, in order, and the closer they are the better the match.
     */
    private fun subsequenceScore(
        needle: String,
        haystack: String,
    ): Int? {
        var at = 0
        var previous = -2
        var score = SUBSEQUENCE
        for (letter in needle) {
            val found = haystack.indexOf(letter, at)
            if (found < 0) return null
            if (found == previous + 1) {
                score += CONSECUTIVE_BONUS
            } else {
                score -= GAP_PENALTY
            }
            if (found == 0 || haystack[found - 1] == ' ' || haystack[found - 1] == '-') {
                score += WORD_START_BONUS
            }
            previous = found
            at = found + 1
        }
        return (score - (haystack.length - needle.length)).coerceAtLeast(SUBSEQUENCE - 100)
    }

    /** Two letters next to each other are a better match than two apart. */
    private const val CONSECUTIVE_BONUS = 10

    /** A letter found further along is a worse match than one found at once. */
    private const val GAP_PENALTY = 5

    /** A letter at the start of a word is a better match than one inside it. */
    private const val WORD_START_BONUS = 15
}
