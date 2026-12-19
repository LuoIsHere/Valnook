package dev.valnook.domain.update

/**
 * The daily check for updates, made only while the app is open: at most once a local day, the first time the main
 * screen shows that day. Turning it on counts as that day's check, so the first one comes the next day; checking by
 * hand is there for the same day. Days are local epoch days (days since 1970-01-01 in the device's zone), which the
 * caller counts.
 */
object AutoUpdateCheck {
    /** Whether to check now: [on], and no check finished on [today]. A day before [lastDay] (the clock or zone moved back) is another day too. */
    fun due(on: Boolean, today: Long, lastDay: Long?): Boolean = on && lastDay != today

    /** A newer release asks with a dialog the first time it is found, then only with a notice, so it does not ask each day. */
    fun asksFirst(release: ReleaseVersion, announced: String?): Boolean = announced != release.toString()
}
