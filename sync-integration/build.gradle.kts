// Keep existing task invocations working. One Test task owns all three live suites.
listOf("integrationTest", "postgrestIntegrationTest").forEach { taskName ->
    tasks.register(taskName) {
        group = "verification"
        description = "Runs the shared Supabase sync database suite."
        dependsOn(":integration-tests:syncDatabaseTest")
    }
}
