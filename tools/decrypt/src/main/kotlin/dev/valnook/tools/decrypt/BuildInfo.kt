package dev.valnook.tools.decrypt

import java.util.Properties

/**
 * The tool's version and build time, written by the build next to these classes. The build time is only in the jar,
 * so it reads "unknown" when the classes run straight from the build folders, as in unit tests.
 */
internal class BuildInfo(val version: String, val builtAt: String) {
    companion object {
        const val UNKNOWN = "unknown"

        fun load(): BuildInfo = BuildInfo(
            read("version.properties")?.getProperty("version") ?: UNKNOWN,
            read("build-time.properties")?.getProperty("builtAt") ?: UNKNOWN,
        )

        private fun read(name: String): Properties? =
            BuildInfo::class.java.getResourceAsStream(name)?.use { stream -> Properties().apply { load(stream) } }
    }
}
