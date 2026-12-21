package com.singularity.todo.feature.notes.fixture

import com.mohamedrejeb.richeditor.model.RichTextState

/**
 * A file that names the editor library outside the adapter package.
 *
 * This file exists so the gate has something to catch. The gate's positive
 * control has to run the *real* extraction over a *real* file: a control that
 * only calls the predicate with a made-up package name proves that the predicate
 * says what it says, and not that the scan finds the file that breaks the rule.
 *
 * ## Two constraints on this file
 *
 * **It must never compile.** It sits in `src/jvmTest/fixtures/`, which is not a
 * Kotlin source path, so the compiler, detekt and the coverage gates never see it.
 * A tree that exists to be broken must stay out of the build, or the positive
 * control becomes a real failing test.
 *
 * **Its path must not mirror its package.** The package says
 * `com.singularity.todo.feature.notes.fixture`, and the path says
 * `fixtures/arch/rich-text/`. The gate reads the *declared* package, so this
 * file lands outside the adapter. A gate that read the path would have called
 * this file an adapter file and let it pass — which is exactly the mistake the
 * rule is written to survive.
 */
@Suppress("unused")
class VendorImportOutsideAdapterFixture {
    /** The library's state, built by a file that is not allowed to build one. */
    val state: RichTextState = RichTextState()
}
