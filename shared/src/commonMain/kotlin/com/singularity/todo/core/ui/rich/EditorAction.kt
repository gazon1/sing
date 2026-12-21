package com.singularity.todo.core.ui.rich

import androidx.compose.runtime.Stable

/**
 * Formatting action for the rich-text toolbar.
 *
 * Sealed hierarchy so `when` over [EditorAction] can be exhaustive without
 * falling back to string keys.
 */
@Stable
sealed interface EditorAction {
    /**
     * Where an action's effect lands.
     *
     * The link actions are the caller's business: an external address and an
     * internal target are not the toolbar's to decide, and the toolbar only offers
     * them when the caller has said it can handle them. Everything else lands on
     * the document, and the toolbar applies it there.
     */
    enum class Target {
        /** The document: the action is applied to it. */
        DOCUMENT,

        /** The caller: the action asks it for an external address. */
        EXTERNAL_LINK,

        /** The caller: the action asks it for an internal target. */
        INTERNAL_LINK,

        /** The document: the link formatting of the selection is removed. */
        REMOVE_LINK,

        /** The caller: the action asks it which language a code block is written in. */
        CODE_BLOCK,
    }

    /**
     * Where this action's effect lands. The default is the document.
     *
     * The classification is on the action, not in the toolbar, so that a new
     * action has to say what it needs — the toolbar reads it instead of guessing
     * from the action's name.
     */
    val target: Target get() = Target.DOCUMENT

    // ─── Inline spans ──────────────────────────────────────────────────────
    data object Bold : EditorAction

    data object Italic : EditorAction

    data object Underline : EditorAction

    data object Strike : EditorAction

    data object Code : EditorAction

    /**
     * Inserts a block of code — a block of its own, not a span over the text.
     *
     * The language of the block is the caller's business, the way the address of
     * a link is: the toolbar offers the action, and the screen that owns the note
     * asks which language the block is written in.
     */
    data object CodeBlock : EditorAction {
        override val target: Target = Target.CODE_BLOCK
    }

    // ─── Headings ──────────────────────────────────────────────────────────
    data object H1 : EditorAction

    data object H2 : EditorAction

    data object H3 : EditorAction

    // ─── Block elements ─────────────────────────────────────────────────────
    data object Bullet : EditorAction

    data object Ordered : EditorAction

    // ─── Alignment ────────────────────────────────────────────────────────
    data object AlignLeft : EditorAction

    data object AlignCenter : EditorAction

    data object AlignRight : EditorAction

    // ─── Links ────────────────────────────────────────────────────────────

    /** Opens a URL input dialog; inserts an external http(s) link. */
    data object ExternalLink : EditorAction {
        override val target: Target = Target.EXTERNAL_LINK
    }

    /** Opens the internal link picker (Obsidian-style [[Note]] / [[Task]] linking). */
    data object InternalLink : EditorAction {
        override val target: Target = Target.INTERNAL_LINK
    }

    /** Removes the link from the selection, keeping the visible text. */
    data object RemoveLink : EditorAction {
        override val target: Target = Target.REMOVE_LINK
    }

    companion object {
        /**
         * The formatting actions that sit on the bar itself.
         *
         * Three, not seven: the bar also holds Undo, Redo, the overflow trigger and
         * the AI action, and seven 48 dp targets are 336 dp — the width of a 360 dp
         * phone with nothing to spare. Everything else lives in [overflow], and the
         * bar scrolls, so a narrower window still reaches all of it.
         *
         * The list is **computed**, not stored, and that is not a style choice.
         * A stored list would be a static field of this companion, and the
         * companion is created while the interface is being initialised — which
         * happens *while* one of the data objects above is being initialised too,
         * when that object is the first one the process touches. The stored field
         * would then read the object before its `INSTANCE` was assigned, and the
         * list would hold a null where an action belongs. The order of the first
         * touch decides whether the toolbar works, which is not a property anyone
         * should have to know. A computed list has no static field, so there is no
         * back edge to the objects it names — see the ADR
         * `2026-12-12-the-editor-actions-are-computed-not-stored.md`.
         */
        val primary: List<EditorAction>
            get() =
                listOf(
                    Bold,
                    Italic,
                    Underline,
                )

        /**
         * The families of actions behind the overflow menu, in the order they are
         * drawn.
         *
         * The menu is one flat list of a dozen rows: three heading levels, the
         * inline formats, two list styles, three alignments and the link actions.
         * Nothing separated the families, so a row of the menu said nothing about
         * the row above it, and the link actions — the only way to insert a link —
         * were the last two rows of a list that scrolls on a phone.
         *
         * The families are declared here, next to the split between the bar's own
         * row and the menu, and the menu draws a divider between them. One
         * declaration: an action that is in a group is drawn in that group, and a
         * group that is declared is drawn as a group — a test pins that an action
         * cannot be added without a home (see `EditorActionGroupsTest`).
         *
         * Computed for the same reason as [primary]: a stored list would be read
         * before the objects it names are initialised, when the first object the
         * process touches happens to be one of them.
         */
        val overflowGroups: List<List<EditorAction>>
            get() =
                listOf(
                    // Headings
                    listOf(H1, H2, H3),
                    // Inline formatting
                    listOf(Strike, Code),
                    // Lists
                    listOf(Bullet, Ordered),
                    // Code blocks
                    listOf(CodeBlock),
                    // Alignment
                    listOf(AlignLeft, AlignCenter, AlignRight),
                    // Links
                    listOf(ExternalLink, InternalLink, RemoveLink),
                )

        /**
         * The actions behind the overflow menu, in the order they are drawn.
         *
         * The flat list is the groups, flattened: the grouping is declared once,
         * and this is the view of it that has no dividers in it.
         */
        val overflow: List<EditorAction>
            get() = overflowGroups.flatten()
    }
}
