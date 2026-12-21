package com.singularity.todo.core.config

/**
 * JVM/Desktop: the development profile (#3850).
 *
 * The desktop application is a developer's tool: it talks to the development
 * project, and a developer who wants another one points it at that one with
 * the system properties the desktop override reads. There is no release build
 * of the desktop application, so there is no production profile to declare.
 */
class JvmBuildProfile : BuildProfilePort {
    override fun profile(): BuildProfile = BuildProfile.DEVELOPMENT
}
