package com.singularity.todo.sync.proto.v1

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The contract's value type, and JSON — the format the documents are stored in.
 *
 * The tests here are the evidence for the claim the schema makes in its own
 * comments: a document's JSON survives the round trip through the contract
 * unchanged, the three states of a value — absent, null, and a value — stay
 * three, and a number keeps the digits it was written with.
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
        assertNull(negative?.decimal_value, "a whole number is not a decimal")

        val fraction = JsonUnquotedLiteral("1.5").toValueOrNull()

        assertNull(fraction?.int_value, "a number with a fraction is not an integer")
        assertEquals("1.5", fraction?.decimal_value)
        assertEquals(JsonUnquotedLiteral("1.5"), fraction?.toJsonOrNull())
    }

    @Test
    fun `a whole number too large for the integer field keeps every digit`() {
        // 2^63 is one past the integer field, and its last digits are the
        // ones a double loses: 9223372036854775808 becomes 9223372036854775808.0
        // and then 9.223372036854776E18. The contract carries the number's own
        // text, so the digits that went in are the digits that come out.
        val huge = JsonUnquotedLiteral("9223372036854775808")

        val value = huge.toValueOrNull()

        assertNull(value?.int_value, "the number does not fit the integer field")
        assertEquals("9223372036854775808", value?.decimal_value)
        assertEquals(huge, value?.toJsonOrNull())
    }

    @Test
    fun `a negative number past the integer field keeps every digit too`() {
        val huge = JsonUnquotedLiteral("-9223372036854775809")

        val value = huge.toValueOrNull()

        assertNull(value?.int_value)
        assertEquals("-9223372036854775809", value?.decimal_value)
        assertEquals(huge, value?.toJsonOrNull())
    }

    @Test
    fun `a number with many significant digits keeps them`() {
        // 0.1 + 0.2 is not 0.3, and a fraction that says so has to arrive as it
        // was written: a double would have rounded it to 0.30000000000000004
        // on the way out and to 0.3 on the way back, and the document would
        // have changed twice.
        val fraction = JsonUnquotedLiteral("0.10000000000000001")

        val value = fraction.toValueOrNull()

        assertEquals("0.10000000000000001", value?.decimal_value)
        assertEquals(fraction, value?.toJsonOrNull())
    }

    @Test
    fun `a whole number with many digits keeps them`() {
        val huge = JsonUnquotedLiteral("123456789012345678901234567890")

        val value = huge.toValueOrNull()

        assertEquals("123456789012345678901234567890", value?.decimal_value)
        assertEquals(huge, value?.toJsonOrNull())
    }

    @Test
    fun `a number written in an exponent keeps its text`() {
        // The text is the number's own form, and JSON lets a number be written
        // in more than one way. The contract does not pick one for the peer:
        // it carries what the document said.
        val exponent = JsonUnquotedLiteral("1e2")

        val value = exponent.toValueOrNull()

        assertEquals("1e2", value?.decimal_value)
        assertEquals(exponent, value?.toJsonOrNull())
    }

    @Test
    fun `a negative zero keeps its text`() {
        // "-0" and "0" are the same number and two different texts, and the
        // text is what the document said. The integer field cannot say which
        // of the two was written, so the text goes where the text fits.
        val negativeZero = JsonUnquotedLiteral("-0")

        val value = negativeZero.toValueOrNull()

        assertNull(value?.int_value)
        assertEquals("-0", value?.decimal_value)
        assertEquals(negativeZero, value?.toJsonOrNull())
    }

    @Test
    fun `numbers read out of a document keep the digits the document had`() {
        // The numbers of a real document arrive through the JSON parser, not
        // as values somebody built by hand, so this is the path that matters:
        // the parser keeps the text of a number, and the contract keeps it too.
        val document =
            Json.parseToJsonElement(
                """{"big": 9223372036854775808, "precise": 0.10000000000000001, "exp": 1e2, "small": -42}""",
            )

        val value = document.toValueOrNull()

        assertEquals(document, value?.toJsonOrNull())
    }

    @Test
    fun `a string that reads like a number stays a string`() {
        val value = JsonPrimitive("42").toValueOrNull()

        assertEquals("42", value?.string_value)
        assertNull(value?.int_value)
        assertNull(value?.decimal_value)
    }

    @Test
    fun `a boolean stays a boolean`() {
        val value = JsonPrimitive(true).toValueOrNull()

        assertEquals(true, value?.bool_value)
        assertNull(value?.int_value)
        assertNull(value?.decimal_value)
    }

    @Test
    fun `an absent field of an object stays absent`() {
        // The object says what it says: a field that is not there is not a
        // field that is null, and writing a null there would change the
        // document on the way through.
        val objectValue =
            ValueObject(
                fields =
                    mapOf(
                        "title" to Value(string_value = "Buy milk"),
                        "priority" to Value(),
                    ),
            )

        val json = objectValue.toJsonOrNull()

        assertEquals(setOf("title"), json?.keys, "the absent field must not become a null field")
        assertEquals(JsonPrimitive("Buy milk"), json?.get("title"))
    }

    @Test
    fun `an absent element of an array is refused`() {
        // JSON has no way to say "this element is not there": an array either
        // has an element or it does not. A null in its place would say
        // something the document never said, so the mapping refuses it.
        val listValue =
            Value(
                list_value =
                    ValueList(
                        values = listOf(Value(string_value = "home"), Value()),
                    ),
            )

        assertFailsWith<MalformedValueException> {
            listValue.toJsonOrNull()
        }
    }

    @Test
    fun `a number that is not a number is refused`() {
        // The peer chose the number's case, and the text in it has to be a
        // number: otherwise the text would be written into the document as
        // JSON, and the document would stop being JSON.
        val broken = Value(decimal_value = "not-a-number")

        assertFailsWith<MalformedValueException> {
            broken.toJsonOrNull()
        }
    }

    @Test
    fun `nested structures keep their shape`() {
        val document =
            JsonObject(
                mapOf(
                    "numbers" to JsonArray(listOf(JsonUnquotedLiteral("1e400"), JsonPrimitive(7))),
                    "nested" to
                        JsonObject(
                            mapOf(
                                "deep" to
                                    JsonArray(
                                        listOf(
                                            JsonObject(mapOf("x" to JsonUnquotedLiteral("0.10000000000000001"))),
                                        ),
                                    ),
                            ),
                        ),
                ),
            )

        val value = document.toValueOrNull()

        assertEquals(document, value?.toJsonOrNull())
    }

    @Test
    fun `an object survives the round trip`() {
        val document = JsonObject(mapOf("a" to JsonPrimitive(1), "b" to JsonNull))

        val valueObject = document.toValueObjectOrNull()

        assertEquals(document, valueObject?.toJsonOrNull())
    }
}
