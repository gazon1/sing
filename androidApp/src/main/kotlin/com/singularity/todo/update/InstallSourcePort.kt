package com.singularity.todo.update

/**
 * Where this build was installed from.
 *
 * A fact about the build, and not about the configuration: the configuration
 * says where a *new* offer goes, and it says nothing about what the package
 * manager can be asked. The update path asks this one question when a Play
 * check fails, because the answer decides whether the failure is worth a
 * warning or is the sideload channel's ordinary state.
 */
interface InstallSourcePort {
    /**
     * Whether Google Play installed this build.
     *
     * False for a build that was sideloaded, installed by another store, or
     * installed by a package manager that does not say who installed it.
     */
    fun installedByPlay(): Boolean
}
