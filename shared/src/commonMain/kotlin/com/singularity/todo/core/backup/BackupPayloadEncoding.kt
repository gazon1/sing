package com.singularity.todo.core.backup

/**
 * The encoding the payload bytes are written in.
 *
 * ## What the name is for
 *
 * The manifest says which encoding the payload is in, and the reader is routed
 * by that name — never by what the bytes look like. A payload that says
 * "protobuf" is read as Protobuf even if the bytes happen to be text, and a
 * payload that says nothing is a legacy JSON payload.
 *
 * ## What is written and what is read
 *
 * A new export is written in **Protobuf**: the JSON writer is gone, and the
 * bytes of a new archive are the mirror of the rows in `backup.proto`.
 *
 * JSON stays as a **reader**, and it stays for good: every archive written
 * before the rollout is JSON, and #3768 asks that every supported legacy
 * archive stays restorable. The legacy reader is not behind a switch — it is
 * the reader of the archives people already have, and it is removed only when
 * the policy of the format says so (see the ADR of 2026-12-18).
 */
enum class BackupPayloadEncoding(val wireName: String) {
    /**
     * The payload as JSON — the format every archive written before the
     * rollout is in. Read, never written.
     */
    JSON("json"),

    /** The payload as Protobuf — the mirror of the rows in backup.proto. What a new export is written in. */
    PROTOBUF("protobuf"),
}
