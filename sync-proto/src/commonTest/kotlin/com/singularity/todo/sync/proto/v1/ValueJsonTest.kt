package com.singularity.todo.sync.proto.v1

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The contract's value type, and JSON — the format the documents are stored in.
 *
 * The tests here are the evidence for the claim the schema makes in its own
 * comments: a document's JSON survives the round trip through the contract
 * unchanged, and the three states of a value — absent, null, and a value —
 * stay three.
 *
 * They live in `commonTest`, so they run on BOTH targets: the JVM and the
 * Android host test. A behaviour that only holds on one of them is a
 * behaviour the contract cannot claim.
 */
@Tag("fast")
class ValueJsonTest {
    @Test
    fun `an absent value is not a null one`() {
        val absent = Value()
        val nullValue = Value(null_value = NullValue())

        assertNull(absent.toJsonOrNull(), "a value with no case is absent, and JSON has no absent")
        assertEquals(JsonNull, nullValue.toJsonOrNull(), "a value whose kind is null is JSON's null")
    }

    @Test
    fun `an explicit null is not an absent one`() {
        val fromJson = JsonNull.toValueOrNull()

        assertEquals(NullValue(), fromJson?.null_value)
        assertNull(fromJson?.string_value)
        assertNull(fromJson?.int_value)
    }

    @Test
    fun `a document survives the round trip`() {
        val document =
            JsonObject(
                mapOf(
                    "id" to JsonPrimitive("task-1"),
                    "title" to JsonPrimitive("Buy milk"),
                    "done" to JsonPrimitive(false),
                    "position" to JsonPrimitive(42),
                    "estimateMinutes" to JsonPrimitive(90),
                    "dueAt" to JsonNull,
                    "tags" to JsonArray(listOf(JsonPrimitive("home"), JsonPrimitive("errand"))),
                    "reminder" to JsonObject(mapOf("offsetMinutes" to JsonPrimitive(15))),
                    "subtasks" to JsonArray(emptyList()),
                ),
            )

        val value = document.toValueOrNull()
        assertEquals(document, value?.toJsonOrNull())
    }

    @Test
    fun `a number that JSON cannot carry exactly survives as an integer`() {
        // 2^53 + 1 is the first integer a JSON number cannot carry exactly, and
        // the reason the contract's LSN is an int64 rather than a double.
        val exact = 9_007_199_254_740_993L

        val value = JsonPrimitive(exact).toValueOrNull()

        assertEquals(exact, value?.int_value)
        assertEquals(JsonPrimitive(exact), value?.toJsonOrNull())
    }

    @Test
    fun `the ends of the integer range survive exactly`() {
        // The integer field is a signed 64-bit integer, and the contract's
        // claim is that a whole number inside that range is carried exactly -
        // the ends of the range included.
        listOf(Long.MIN_VALUE, Long.MAX_VALUE).forEach { bound ->
            val value = JsonPrimitive(bound).toValueOrNull()

            assertEquals(bound, value?.int_value, "the bound $bound is not an integer")
            assertEquals(JsonPrimitive(bound), value?.toJsonOrNull(), "the bound $bound did not survive")
        }
    }

    @Test
    fun `a negative number is an integer and a fraction is not`() {
        val negative = JsonPrimitive(-42).toValueOrNull()

        assertEquals(-42L, negative?.int_value)
        assertNull(negative?.double_value, "a whole number is not a number with a fraction")

        val fraction = JsonPrimitive(1.5).toValueOrNull()

        assertNull(fraction?.int_value, "a number with a fraction is not an integer")
        assertEquals(1.5, fraction?.double_value)
        assertEquals(JsonPrimitive(1.5), fraction?.toJsonOrNull())
    }

    @Test
    fun `a whole number too large for the integer field becomes a number with a fraction`() {
        // Documented in the schema: the storage format has no place to keep it
        // either, and the contract says so rather than letting a peer discover
        // it as a changed number.
        val huge = JsonUnquotedLiteral("123456789012345678901234567890")

        val value = huge.toValueOrNull()

        assertNull(value?.int_value)
        assertEquals(1.2345678901234568e29, value?.double_value)
    }

    @Test
    fun `a string that reads like a number stays a string`() {
        val value = JsonPrimitive("42").toValueOrNull()

        assertEquals("42", value?.string_value)
        assertNull(value?.int_value)
    }

    @Test
    fun `an object survives the round trip`() {
        val document = JsonObject(mapOf("a" to JsonPrimitive(1), "b" to JsonNull))

        val valueObject = document.toValueObjectOrNull()

        assertEquals(document, valueObject?.toJsonOrNull())
    }
}
