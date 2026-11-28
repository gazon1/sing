package com.singularity.todo.core.ui.components

/**
 * The name of a sheet's class, as the platform reports it.
 *
 * The two functions are a pair: the name one writes is the name the other
 * reads. They live behind a seam because the name that can be read back is
 * platform-specific — on the JVM it is the binary name of the class, which is
 * what `Class.forName` resolves.
 */
internal expect fun sheetClassName(sheet: Any): String

/**
 * Resolves a sheet that was saved by the name of its class back to the sheet it
 * names.
 *
 * The sheets the holders show are sealed hierarchies of `data object`s — the
 * task editor's `TaskEditorSheet` is the largest one — so the name of a
 * sheet's class is enough to name the sheet, and the class carries the sheet
 * as a static field of its own type.
 *
 * The restore is total, not hopeful: a name this build cannot resolve — a sheet
 * that carries a payload, a class that no longer exists — comes back as `null`,
 * and the holder shows no sheet. That is the way `navKeySaver` does it
 * (`feature/nav/Nav3SavedState.kt`).
 */
internal expect fun <T : Any> sheetByClassName(className: String): T?
