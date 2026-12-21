package com.singularity.todo.importer

fun main(args: Array<String>) {
    val seed = args.getOrElse(0) { "42" }.toLong()
    val mode = args.getOrElse(1) { "checksum" }
    val params = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed)
    val dataset = SyntheticBackupGenerator.generate(params)
    val prepared = SyntheticBackupPreparator().prepare(dataset)
    when (mode) {
        "checksum" -> {
            println(prepared.payloadChecksum)
        }

        "dependencies" -> {
            println(
                dataset.payload.taskDependencies.joinToString("|") {
                    "${it.taskId}->${it.dependsOnTaskId}"
                },
            )
        }

        else -> {
            error("unknown mode: $mode")
        }
    }
}
