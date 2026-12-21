package com.singularity.todo.core.config

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/**
 * Android: the profile the manifest of the running variant declares (#3850).
 *
 * The debug manifest declares the development profile and the release manifest
 * declares the production one, so the answer is a property of the APK: two
 * APKs built from the same checkout carry two different profiles, and neither
 * of them has to be told which is which.
 *
 * The debuggability of the application is the fallback, and it is a fallback
 * and not the rule: a manifest that lost the attribute still resolves to the
 * profile the build actually is.
 */
class AndroidBuildProfile(private val context: Context) : BuildProfilePort {
    override fun profile(): BuildProfile {
        val info =
            context.packageManager.getApplicationInfo(
                context.packageName,
                PackageManager.GET_META_DATA,
            )
        val declared = info.metaData?.getString(BuildProfile.META_DATA_NAME)
        val debuggable = info.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        return resolveBuildProfile(declared = declared, debuggable = debuggable)
    }
}
