package com.singularity.todo.importer

fun main(args: Array<String>) {
    val seed = args.getOrElse(0) { "42" }.toLong()
    val params = SyntheticBackupGenerator.defaultParams(GenerateProfile.TASKS_1K, seed)
    val dataset = SyntheticBackupGenerator.generate(params)
    val prepared = SyntheticBackupPreparator().prepare(dataset)
    println(prepared.payloadChecksum)
}
