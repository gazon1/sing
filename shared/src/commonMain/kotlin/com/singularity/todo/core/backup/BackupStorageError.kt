package com.singularity.todo.core.backup

/**
 * The device's own files are not where they should be.
 *
 * ## What this family is about
 *
 * Everything else in the backup layer is about the *contents* of an archive. This
 * is about the container the contents live in on the device: a backup that was
 * asked for and is not on the disk, a destination that was written and could not
 * be measured afterwards.
 *
 * It is its own family because it is the only failure here that the person can
 * fix by looking at their own device rather than at their password.
 */
sealed class BackupStorageError(message: String, cause: Throwable? = null) : BackupError(message, cause) {
    /** The file is not on the device. */
    class FileNotFound(val path: String) : BackupStorageError("file not found: $path")

    /**
     * The destination already holds bytes, and it is not this export's to write into.
     *
     * A document in a provider is written once: a document that already holds
     * an archive is somebody's file, and the export publishes into a new
     * document rather than over one that is there.
     */
    class DestinationNotEmpty(val path: String) :
        BackupStorageError("the destination already holds bytes: $path")

    /**
     * The device may not do this on its own.
     *
     * A scheduled run that was never authorized has no key to seal with, and
     * an archive nobody can open is not a backup — so the run refuses rather
     * than writing something useless.
     */
    class DeviceNotAuthorized(val what: String) : BackupStorageError("this device is not authorized to $what")
}
