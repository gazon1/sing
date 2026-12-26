package com.singularity.todo.fixture.root

/**
 * A file under the package directory of a production root.
 *
 * The root the gate walks is the package directory under the source set, and a root without
 * one is a root the gate cannot read. The fixture is that root, with the package below it —
 * the control that says the resolution accepts a root that is there.
 *
 * The file exists so the gate has something to catch, and it never compiles — see the desktop
 * shell fixture's note.
 */
@Suppress("unused")
class Screen
