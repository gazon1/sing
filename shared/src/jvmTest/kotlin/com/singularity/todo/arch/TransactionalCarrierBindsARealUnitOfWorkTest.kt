package com.singularity.todo.arch

import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A carrier that claims a transaction must bind one.
 *
 * ## What the fake is
 *
 * `FakeUnitOfWork` runs the block and returns. It opens no transaction, so it
 * undoes nothing and isolates nothing: a repository that dropped its
 * `unitOfWork.write { ... }` wrapper would keep every repository test that binds
 * it green. That limit is deliberate - the guarantee is carried once, by
 * `UnitOfWorkIsAtomicTest`, against a real database.
 *
 * ## What this rule catches
 *
 * A carrier whose **test names** claim a transactional guarantee - a rollback, an
 * atomic write, two rows that land together - while it constructs the
 * pass-through. Such a carrier says something its own binding cannot deliver: it
 * passes today for a reason that has nothing to do with the claim in its name.
 *
 * The claim is read from the **name**, not from the prose around it. A comment
 * that explains that production writes the rule and the plan in one transaction
 * is not a claim the carrier makes: the assertions are what a reader relies on,
 * and an assertion that only needs both writes to have happened is satisfied by
 * the fake. A name is the promise the carrier makes to whoever reads the report
 * of a failure - and a promise of a rollback that the binding cannot deliver is
 * the defect this rule is about.
 *
 * ## The desktop module
 *
 * `:desktopApp`'s test platform module binds the fake for every test that
 * resolves `UnitOfWork`, and it cannot bind the real one: its `AppDatabase` is
 * `FakeAppDatabase`, which extends the generated database but was never opened
 * by Room, so Room's own transaction machinery is not there to be used. The
 * carriers that need a real transaction - the two-instance harness - build their
 * own. This rule does not report that module: it constructs no `FakeUnitOfWork`
 * next to a claim of its own, and the module is a binding rather than a carrier.
 *
 * ## The controls
 *
 * A rule that reads nothing reports green, and a green that means nothing is
 * worse than a red. So this file also asserts that the scan **finds** the
 * carriers it is about, and it walks a synthetic source whose answer is known
 * before it is asked for.
 */
@Tag("fast")
class TransactionalCarrierBindsARealUnitOfWorkTest {
    @Test
    fun `no carrier claims a transaction while binding the pass-through unit of work`() {
        val offenders =
            carrierFiles().flatMap { file ->
                claimsIn(file.readText()).map { claim ->
                    "${file.name}: ${claim.claim}"
                }
            }

        if (offenders.isNotEmpty()) {
            fail(
                "A carrier claims a transactional guarantee while it constructs the " +
                    "pass-through unit of work, which has no transaction behind it:\n" +
                    offenders.joinToString("\n") { "  $it" } +
                    "\n\nBind `RoomUnitOfWork` over a real database. The pass-through is " +
                    "fine for a carrier that only needs a block to run - but a carrier " +
                    "whose name promises a rollback has to be able to roll back.",
            )
        }
    }

    @Test
    fun `the scan reads the carriers it is about`() {
        // The control against a rule that reads nothing. A scan whose roots moved,
        // or whose pattern stopped matching, would find no carrier at all and report
        // a clean tree - the same shape as a gate that passes on a sabotaged input.
        val carriers = carrierFiles()
        assertTrue(
            carriers.isNotEmpty(),
            "no carrier constructs the pass-through unit of work - the scan is " +
                "reading nothing, so the rule above is green for the wrong reason",
        )
        assertTrue(
            scannedFiles().any { it.readText().contains("RoomUnitOfWork(") },
            "no file in the scanned trees binds the real unit of work - the tree the " +
                "rule reads has no real binding in it, so the rule cannot tell one " +
                "from the pass-through",
        )
    }

    @Test
    fun `the walk tells a claimed transaction from a passing mention`() {
        // The answer is known before it is asked for, so the rule is checked
        // against a source whose outcome is not in doubt.
        val offender =
            """
            class CarrierTest {
                @Test
                fun `a rollback leaves the rows and the files in step`() = runTest {
                    val unitOfWork = FakeUnitOfWork()
                }
            }
            """.trimIndent()

        assertEquals(
            listOf("a rollback leaves the rows and the files in step"),
            claimsIn(offender).map { it.claim },
            "the claim was not read out of the name",
        )

        val innocent =
            """
            class CarrierTest {
                @Test
                fun `the write and the enqueue both happened`() = runTest {
                    val unitOfWork = FakeUnitOfWork()
                }

                // The comment below talks about a transaction, and the comment is
                // not the claim.
                // Production writes the rule and the plan in one transaction.
            }
            """.trimIndent()

        assertTrue(
            claimsIn(innocent).isEmpty(),
            "a carrier that does not claim a transaction was reported: " +
                claimsIn(innocent).map { it.claim },
        )
    }

    // ── the walk ──────────────────────────────────────────────────────────────

    /**
     * Every test file that constructs the pass-through unit of work.
     *
     * The roots come from the build: a root that moves must move the rule with
     * it, and a root that disappears must not leave the rule reading a tree that
     * is no longer there.
     */
    private fun carrierFiles(): List<File> =
        scannedFiles().filter { file ->
            // The rule's own file is skipped: it quotes the fake in its synthetic
            // sources and its own test names talk about transactions, so it would
            // report itself. A rule that reports itself teaches everyone to ignore
            // it.
            file.name != RULE_FILE_NAME && file.readText().contains("FakeUnitOfWork(")
        }

    /** Every test file the rule reads. */
    private fun scannedFiles(): List<File> =
        listOf("commonTest.root", "jvmTest.root", "desktopAppJvmTest.root")
            .map { property ->
                val root =
                    System.getProperty(property)
                        ?: error("$property is not set - see the jvmTest config in shared/build.gradle.kts")
                File(root)
            }.flatMap { root ->
                root
                    .walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".kt") }
                    .toList()
            }

    /**
     * The transactional claims of one file.
     *
     * A claim is a **test name** that says the guarantee is transactional. The
     * vocabulary is deliberately narrow: every phrase in it is about the
     * transaction and not about a commit of something else (a draft that
     * committed, a coroutine that committed) - a carrier that only needs "a
     * commit happened" is not making a transactional claim, and reporting it
     * would train everyone to ignore the report.
     */
    private fun claimsIn(source: String): List<Claim> =
        TEST_NAME
            .findAll(source)
            .map { it.groupValues[1] }
            .filter { name -> CLAIM_WORDS.any { word -> name.contains(word, ignoreCase = true) } }
            .map { name -> Claim(name) }
            .toList()

    /** One claim: the name that makes it. */
    private data class Claim(val claim: String)

    private companion object {
        /** This file: the rule's own source is not a carrier. */
        const val RULE_FILE_NAME = "TransactionalCarrierBindsARealUnitOfWorkTest.kt"

        /** The name of a test function - the claim a reader of the report sees. */
        val TEST_NAME = Regex("""fun\s+`([^`]+)`""")

        /**
         * The phrases that make a name a transactional claim.
         *
         * `committed together` is here because "the row and the patch are
         * committed together" is a claim about one transaction, and
         * `commit together` is its other spelling.
         */
        val CLAIM_WORDS =
            listOf(
                "atomic",
                "rollback",
                "rolled back",
                "transaction",
                "committed together",
                "commit together",
            )
    }
}
