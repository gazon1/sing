package com.singularity.todo.core.llm.contract

/**
 * Explicit schema metadata for app-owned tool parameters. Replaces Koog ToolParameterType
 * in the application contract layer.
 */
sealed interface SchemaMetadata {
    data class Primitive(val kind: Kind) : SchemaMetadata {
        enum class Kind { STRING, NUMBER, INTEGER, BOOLEAN, NULL }
    }

    data class ArrayOf(val items: SchemaMetadata) : SchemaMetadata

    data class ObjectOf(val properties: Map<String, SchemaMetadata>, val required: Set<String>) : SchemaMetadata

    data class EnumOf(val values: List<String>) : SchemaMetadata

    data object Unknown : SchemaMetadata
}
