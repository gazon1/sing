package com.singularity.todo.pkl

import kotlinx.serialization.json.Json
import org.gradle.api.Action
import org.gradle.process.ExecOperations
import org.gradle.process.ExecSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The policy of the evaluation, proved.
 *
 * The policy is what keeps the touch of the outside world small: the
 * approved variables are the ones the repository declares, a value classified
 * as a secret is refused outright, a value that has the SHAPE of a secret is
 * refused whatever it is called, and a diagnostic never prints a value.
 */
class PklPolicyTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `the approved variables are read`() {
        val approved =
            PklPolicy.readAllowlist(
                "# a comment\n\nSUPABASE_URL\tpublic-identifier\tthe project url\n" +
                    "GOOGLE_CLIENT_ID\tpublic-identifier\tthe OAuth client\n",
                "allowlist.tsv",
            )

        assertEquals(
            listOf("SUPABASE_URL", "GOOGLE_CLIENT_ID"),
            approved.map { it.name },
        )
    }

    @Test
    fun `a secret is refused`() {
        val failure =
            assertThrows<PklPolicyException> {
                PklPolicy.readAllowlist("SERVICE_ROLE_KEY\tsecret\tthe server key\n", "allowlist.tsv")
            }

        assertTrue(failure.message!!.contains("SERVICE_ROLE_KEY"), failure.message)
        assertTrue(failure.message!!.contains("secret"), failure.message)
    }

    @Test
    fun `an unknown classification is refused`() {
        val failure =
            assertThrows<PklPolicyException> {
                PklPolicy.readAllowlist("SOMETHING\tprobably-fine\twho knows\n", "allowlist.tsv")
            }

        assertTrue(failure.message!!.contains("SOMETHING"), failure.message)
    }

    @Test
    fun `a variable approved twice is refused`() {
        val failure =
            assertThrows<PklPolicyException> {
                PklPolicy.readAllowlist(
                    "NAME\tpublic-identifier\tone\nNAME\tpublic-identifier\ttwo\n",
                    "allowlist.tsv",
                )
            }

        assertTrue(failure.message!!.contains("NAME"), failure.message)
    }

    @Test
    fun `a line without a classification is refused`() {
        assertThrows<PklPolicyException> {
            PklPolicy.readAllowlist("NAME\n", "allowlist.tsv")
        }
    }

    @Test
    fun `the production allowlist declares no secret`() {
        val allowlist =
            File(TestProject.repositoryFixtures().parentFile.parentFile, "app-config/approved-environment.tsv")
        val approved = PklPolicy.readAllowlist(allowlist.readText(), allowlist.path)

        assertEquals(
            emptyList<String>(),
            approved.map { it.name },
            "the environment inputs stay out of the static configuration — the ADR says so",
        )
    }

    @Test
    fun `only the approved variables are collected`() {
        val approved =
            PklPolicy.readAllowlist("APPROVED\tpublic-identifier\tthe one\n", "allowlist.tsv")

        val values = PklPolicy.collectValues(approved, mapOf("APPROVED" to "yes", "OTHER" to "no"))

        assertEquals(mapOf("APPROVED" to "yes"), values)
    }

    @Test
    fun `an approved variable that is not set is absent`() {
        val approved =
            PklPolicy.readAllowlist("APPROVED\tpublic-identifier\tthe one\n", "allowlist.tsv")

        assertEquals(emptyMap<String, String>(), PklPolicy.collectValues(approved, emptyMap()))
    }

    @Test
    fun `the flags refuse everything the policy forbids`() {
        assertTrue(PklCli.FLAGS.contains("--no-project"), PklCli.FLAGS.toString())
        assertTrue(PklCli.FLAGS.contains("--allowed-modules=file:"), PklCli.FLAGS.toString())
        assertTrue(PklCli.FLAGS.contains("--allowed-resources=env:,prop:pkl.outputFormat"), PklCli.FLAGS.toString())
        assertTrue(
            PklCli.FLAGS.none { it.contains("package:") },
            "a package module is allowed: ${PklCli.FLAGS}",
        )
    }

    @Test
    fun `a value in a diagnostic is replaced`() {
        val redacted =
            PklPolicy.redact(
                "the value https://example.supabase.co is not acceptable",
                mapOf("SUPABASE_URL" to "https://example.supabase.co"),
            )

        assertTrue(!redacted.contains("https://example.supabase.co"), redacted)
        assertTrue(redacted.contains("<redacted>"), redacted)
    }

    @Test
    fun `a diagnostic without a value is left alone`() {
        val text = "Refusing to read resource `prop:user.name`"

        assertEquals(text, PklPolicy.redact(text, mapOf("NAME" to "value")))
    }

    @Test
    fun `a property named like a secret is found`() {
        val findings = PklPolicy.findSecretDeclarations(module("apiKey: String = \"a-value-that-looks-public\"\n"))

        assertEquals(1, findings.size, findings.toString())
        assertTrue(findings[0].contains("apiKey"), findings[0])
    }

    @Test
    fun `a property holding a secret shape is found`() {
        val findings =
            PklPolicy.findSecretDeclarations(
                module("defaultModelId: String = \"sk-0123456789abcdef0123\"\n"),
            )

        assertEquals(1, findings.size, findings.toString())
        assertTrue(findings[0].contains("defaultModelId"), findings[0])
    }

    @Test
    fun `a public identifier is not a secret`() {
        val findings =
            PklPolicy.findSecretDeclarations(
                module("supabaseProjectId: String = \"abcdefghijklmnopqrst\"\n"),
            )

        assertEquals(emptyList<String>(), findings)
    }

    @Test
    fun `a commented declaration is not a declaration`() {
        val findings = PklPolicy.findSecretDeclarations(module("// apiKey: String = \"sk-0123456789abcdef0123\"\n"))

        assertEquals(emptyList<String>(), findings)
    }

    @Test
    fun `a module without a value is scanned for its name`() {
        val findings = PklPolicy.findSecretDeclarations(module("password: String\n"))

        assertEquals(1, findings.size, findings.toString())
        assertTrue(findings[0].contains("password"), findings[0])
    }

    @Test
    fun `a public identifier passes the value scan`() {
        assertEquals(
            emptyList<String>(),
            PklPolicy.findSecretValues(mapOf("SUPABASE_URL" to "https://example.supabase.co")),
        )
    }

    @Test
    fun `an OpenAI-style secret is refused`() {
        val findings = PklPolicy.findSecretValues(mapOf("PUBLIC_TOKEN" to "sk-0123456789abcdef01234567"))

        assertEquals(1, findings.size, findings.toString())
        assertTrue(findings[0].contains("PUBLIC_TOKEN"), findings[0])
        assertTrue(findings[0].contains("OpenAI-style"), findings[0])
    }

    @Test
    fun `a GitHub token is refused`() {
        val findings = PklPolicy.findSecretValues(mapOf("PUBLIC_TOKEN" to "ghp_0123456789abcdefghijklmnop"))

        assertEquals(1, findings.size, findings.toString())
        assertTrue(findings[0].contains("GitHub"), findings[0])
    }

    @Test
    fun `the value is not in the diagnostic`() {
        val secret = "sk-0123456789abcdef01234567"

        val findings = PklPolicy.findSecretValues(mapOf("PUBLIC_TOKEN" to secret))

        assertTrue(!findings.joinToString().contains(secret), findings.joinToString())
    }

    @Test
    fun `an unapproved variable never reaches the evaluator`() {
        val approved =
            PklPolicy.readAllowlist("APPROVED\tpublic-identifier\tthe one\n", "allowlist.tsv")

        val values =
            PklPolicy.collectValues(
                approved,
                mapOf("APPROVED" to "yes", "SERVICE_ROLE_KEY" to "sk-0123456789abcdef01234567"),
            )

        assertEquals(mapOf("APPROVED" to "yes"), values)
        assertEquals(emptyList<String>(), PklPolicy.findSecretValues(values))
    }

    @Test
    fun `a computed value is checked like a written one`() {
        val data = Json.parseToJsonElement("{\"llm\": {\"key\": \"sk-0123456789abcdef01234567\"}}")

        val findings = PklPolicy.findSecretValuesInData(data)

        assertEquals(1, findings.size, findings.toString())
        assertTrue(!findings[0].contains("sk-0123456789abcdef01234567"), findings[0])
    }

    @Test
    fun `a refused value never starts the evaluator`() {
        val modules = File(dir, "app-config")
        modules.mkdirs()
        File(modules, "AppConfig.pkl").writeText("module com.example.AppConfig\n")
        val allowlist = File(dir, "approved-environment.tsv")
        allowlist.writeText("PUBLIC_TOKEN\tpublic-identifier\tthe public token\n")

        val evaluation =
            PklEvaluation(
                modulesDir = modules,
                rootModule = "AppConfig.pkl",
                allowlist = allowlist,
                approvedEnvironment = mapOf("PUBLIC_TOKEN" to "sk-0123456789abcdef01234567"),
                cli = PklCli(RefusingExecOperations(), "/usr/bin/java", "/tmp/pkl-tools.jar"),
            )

        val failure = assertThrows<PklPolicyException> { evaluation.check() }

        assertTrue(failure.message!!.contains("PUBLIC_TOKEN"), failure.message)
        assertTrue(!failure.message!!.contains("sk-0123456789abcdef01234567"), failure.message)
    }

    /** A module of the test, as a file the scan reads. */
    private fun module(text: String): File {
        val file = File(dir, "Module.pkl")
        file.writeText(text)
        return file
    }

    /**
     * The process execution of a build that must not happen.
     *
     * The policy is checked BEFORE the evaluator starts, and this is how the
     * test says so: the execution fails the test if it is reached at all.
     */
    private class RefusingExecOperations : ExecOperations {
        override fun exec(action: Action<in ExecSpec>): org.gradle.process.ExecResult =
            throw AssertionError("the evaluator ran before the values were checked")

        override fun javaexec(action: Action<in org.gradle.process.JavaExecSpec>): org.gradle.process.ExecResult =
            throw AssertionError("the evaluator ran before the values were checked")
    }
}
