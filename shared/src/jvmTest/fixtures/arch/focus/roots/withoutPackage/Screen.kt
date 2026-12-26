package com.singularity.todo.fixture.root

/**
 * A file in a root that has no package directory under it.
 *
 * The root the gate walks is the package directory under the source set, and a root without
 * one is a root the gate cannot read — the control that says the resolution refuses it
 * instead of scanning less code and reporting green.
 *
 * The file exists so the gate has something to catch, and it never compiles — see the desktop
 * shell fixture's note.
 */
@Suppress("unused")
class Screen
