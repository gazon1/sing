package com.singularity.todo.pkl

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.io.File

/**
 * The JSON of the evaluated configuration, read.
 *
 * The evaluated module is JSON — that is the format the official evaluator
 * writes — and two things read it: the policy, which looks for a secret in
 * every value of it, and the value channel, which turns it into Kotlin.
 */
internal object PklJson {
    private val json = Json { ignoreUnknownKeys = true }

    /** The evaluated module, as a tree. */
    fun parse(file: File): JsonElement =
        try {
            json.parseToJsonElement(file.readText())
        } catch (error: Exception) {
            throw PklPolicyException("${file.path}: the evaluated configuration cannot be read — ${error.message}")
        }

    /** A JSON text, as a tree. */
    fun parseText(text: String): JsonElement =
        try {
            json.parseToJsonElement(text)
        } catch (error: Exception) {
            throw PklPolicyException("the JSON cannot be read — ${error.message}")
        }

    /** The evaluated module, as the values the channel carries. */
    fun readObject(file: File): Map<String, Any?> {
        val element = parse(file)
        if (element !is JsonObject) {
            throw PklPolicyException("the evaluated module is not an object")
        }
        @Suppress("UNCHECKED_CAST")
        return toKotlin(element) as Map<String, Any?>
    }

    /** A JSON tree, as the values the channel carries. */
    fun toKotlin(element: JsonElement): Any? =
        when (element) {
            is JsonObject -> element.entries.associate { (key, value) -> key to toKotlin(value) }
            is JsonArray -> element.map { toKotlin(it) }
            is JsonPrimitive -> primitive(element)
        }

    private fun primitive(element: JsonPrimitive): Any? {
        // A JSON null is a VALUE of the configuration, and the channel
        // carries it as the absence of a value — the property it belongs to
        // decides what an absent value means.
        if (element === JsonNull) {
            return null
        }
        if (element.isString) {
            return element.content
        }
        element.booleanOrNull?.let { return it }
        val content = element.content
        val number = content.toLongOrNull()
        if (number != null) {
            return number
        }
        throw PklPolicyException("the evaluated value '$content' is not a value the channel can carry")
    }
}
