package com.singularity.todo.arch.fixture.decorator

import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator as createStoreDecorator

/**
 * A file that calls another function behind the same alias.
 *
 * The alias says nothing about which function is reached for: this one is the
 * saveable-state holder, and a gate that resolves aliases has to tell the two
 * apart.
 */
@Suppress("unused")
class AliasedOtherFunctionFixture {
    /** The holder this file creates, under another name. */
    val decorator = createStoreDecorator<Any>()
}
