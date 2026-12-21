package com.singularity.todo.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

private const val TAG = "PackageInstallSource"

/**
 * The install source, as the package manager reports it.
 *
 * The package manager is the only thing that knows who installed this build.
 * The configuration says where a new offer goes, and the presence of a
 * sideload fallback URL says what this build does when Play has nothing to
 * offer — neither of them says whether Play installed the app, and a build
 * that was installed by Play can carry a fallback URL all the same.
 */
class PackageInstallSource(private val context: Context) : InstallSourcePort {
    override fun installedByPlay(): Boolean = installerPackage() == PLAY_INSTALLER

    /**
     * The package that installed this build, or null when nobody says.
     *
     * `getInstallSourceInfo` is the API 30 answer; below it the deprecated
     * `getInstallerPackageName` is the only one there is.
     */
    private fun installerPackage(): String? =
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(context.packageName)
            }
        } catch (e: PackageManager.NameNotFoundException) {
            // The package manager does not know this package, and so it does
            // not know who installed it either. That is an answer of "not
            // Play" — but it is worth a line, because it is the one case
            // where the question could not be asked.
            Log.d(TAG, "The package manager does not know how this build was installed", e)
            null
        }

    private companion object {
        const val PLAY_INSTALLER = "com.android.vending"
    }
}
