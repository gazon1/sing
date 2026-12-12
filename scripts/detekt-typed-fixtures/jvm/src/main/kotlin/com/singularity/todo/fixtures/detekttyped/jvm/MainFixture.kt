package com.singularity.todo.fixtures.detekttyped.jvm

/** The production source of the JVM fixture. */
fun mainFixture(): String = "jvm"

/**
 * A finding the TYPED analysis reports and the light one does not.
 *
 * An unused private function needs a resolved symbol, so it is reported by
 * the analysis with a classpath and skipped by the analysis without one. The
 * baseline workflow of the fixture needs a finding to work with, and this is
 * the cheapest one that only the typed run produces.
 */
private fun unusedFixture(): String = "jvm"
