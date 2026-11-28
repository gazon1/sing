package com.singularity.todo.core.ui.components

import java.lang.reflect.Modifier

/**
 * The binary name of the sheet's class — the name `Class.forName` resolves.
 *
 * It is the binary name and not the canonical one because a nested class is
 * `Outer$Inner` to the class loader and `Outer.Inner` to `getCanonicalName`,
 * and only the first one can be read back.
 */
internal actual fun sheetClassName(sheet: Any): String = sheet.javaClass.name

/**
 * Resolves a sheet by the binary name of its class.
 *
 * A Kotlin `object` — a `data object` included — holds itself in a static field
 * of its own type. The field is found by that type and not by its name: R8
 * renames the field, and the name `INSTANCE` is a convention, not a contract.
 *
 * A class that is not an object (a sheet that carries a payload, for one) has
 * no such field, and comes back as `null`: the holder shows no sheet rather
 * than a sheet with a payload nobody can reconstruct.
 */
internal actual fun <T : Any> sheetByClassName(className: String): T? {
    val sheetClass = runCatching { Class.forName(className) }.getOrNull() ?: return null
    val instance =
        runCatching {
            sheetClass.declaredFields
                .firstOrNull { it.type == sheetClass && Modifier.isStatic(it.modifiers) }
                ?.apply { isAccessible = true }
                ?.get(null)
        }.getOrNull() ?: return null
    // The name resolves exactly one class, so the cast is safe by construction:
    // the class was a sheet when it was saved.
    @Suppress("UNCHECKED_CAST")
    return instance as? T
}
