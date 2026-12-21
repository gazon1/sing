package com.singularity.todo.sync.proto.v1

/**
 * The value is not something this contract can carry.
 *
 * A peer sent a value the mapping cannot turn into JSON without changing what
 * it says - a number whose text is not a number, or an element of an array that
 * is not there at all. The refusal is loud on purpose: a value that is quietly
 * turned into a `null` is a document that changed without anybody asking.
 */
class MalformedValueException(message: String) : IllegalArgumentException(message)
