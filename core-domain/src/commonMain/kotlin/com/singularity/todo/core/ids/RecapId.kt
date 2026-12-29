package com.singularity.todo.core.ids

import kotlinx.serialization.Serializable

/**
 * Identity for a [com.singularity.todo.feature.recap.domain.model.Recap].
 */
@Serializable
@JvmInline
value class RecapId(val value: String) {
    companion object {
        fun generate() = RecapId(nextId())

        fun fromString(value: String) = RecapId(value)
    }
}
