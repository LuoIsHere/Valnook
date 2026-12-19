package dev.valnook.domain

import dev.valnook.domain.update.AutoUpdateCheck
import dev.valnook.domain.update.ReleaseVersion
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoUpdateCheckTest {
    @Test fun the_check_is_due_once_a_day_and_only_when_on() {
        assertFalse(AutoUpdateCheck.due(on = false, today = 20_000, lastDay = null))
        assertFalse(AutoUpdateCheck.due(on = false, today = 20_000, lastDay = 19_000))
        // Turning it on records the day, so the first check is the next day.
        assertFalse(AutoUpdateCheck.due(on = true, today = 20_000, lastDay = 20_000))
        assertTrue(AutoUpdateCheck.due(on = true, today = 20_001, lastDay = 20_000))
        assertTrue(AutoUpdateCheck.due(on = true, today = 20_000, lastDay = null))
        // A clock or zone moved back is another day as well.
        assertTrue(AutoUpdateCheck.due(on = true, today = 19_999, lastDay = 20_000))
    }

    @Test fun a_release_asks_with_a_dialog_only_the_first_time() {
        val release = ReleaseVersion(0, 0, 22)
        assertTrue(AutoUpdateCheck.asksFirst(release, announced = null))
        assertTrue(AutoUpdateCheck.asksFirst(release, announced = "0.0.21"))
        assertFalse(AutoUpdateCheck.asksFirst(release, announced = "0.0.22"))
        assertTrue(AutoUpdateCheck.asksFirst(ReleaseVersion(0, 0, 23), announced = "0.0.22"))
    }
}
