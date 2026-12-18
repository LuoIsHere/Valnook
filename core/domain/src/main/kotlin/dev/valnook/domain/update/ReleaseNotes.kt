package dev.valnook.domain.update

/** What the main screen does about the release notes when it first shows. */
enum class ReleaseNotesStep {
    /** Show them; closing them records the current version as seen. */
    SHOW,

    /** Record the current version as seen and show nothing: no notes were written for it. */
    RECORD,

    /** Nothing to do. */
    NONE
}

/**
 * When the release notes show: once for each version name after an update, so the several builds of one version show
 * them once. A new install records its version when onboarding completes and shows nothing, so a missing record means
 * an update from a version before the notes existed.
 *
 * Notes are written for one version at a time ([notesVersion]). A version whose notes are not written yet shows
 * nothing and records itself, so its builds never show the notes of the version before.
 */
object ReleaseNotesRule {
    /** [lastSeen]: the version recorded on this device, null when none was; [current]: the running app's. */
    fun step(lastSeen: String?, current: String, notesVersion: String): ReleaseNotesStep {
        val now = ReleaseVersion.parse(current) ?: return ReleaseNotesStep.NONE
        // A record that cannot be read counts as older, so the notes show rather than never.
        val seen = lastSeen?.let(ReleaseVersion::parse)
        if (seen != null && seen >= now) return ReleaseNotesStep.NONE
        return if (notesVersion == current) ReleaseNotesStep.SHOW else ReleaseNotesStep.RECORD
    }
}
