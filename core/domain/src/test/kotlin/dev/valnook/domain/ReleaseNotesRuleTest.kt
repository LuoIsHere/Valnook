package dev.valnook.domain

import dev.valnook.domain.update.ReleaseNotesRule
import dev.valnook.domain.update.ReleaseNotesStep
import dev.valnook.domain.update.ReleaseVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseNotesRuleTest {
    @Test fun versions_parse_with_or_without_the_tag_prefix() {
        assertEquals(ReleaseVersion(0, 0, 21), ReleaseVersion.parse("0.0.21"))
        assertEquals(ReleaseVersion(0, 0, 21), ReleaseVersion.parse("v0.0.21"))
        assertEquals("1.2.3", ReleaseVersion.parse("v1.2.3").toString())
        listOf("", "0.0", "0.0.21.1", "0.0.21-beta", "v", "V0.0.21", "0..21", "a.b.c", " 0.0.21", "0.0.1234567890")
            .forEach { assertNull(it, ReleaseVersion.parse(it)) }
    }

    @Test fun versions_compare_number_by_number() {
        fun v(text: String) = ReleaseVersion.parse(text)!!
        assertTrue(v("0.0.10") > v("0.0.9"))
        assertTrue(v("1.0.0") > v("0.99.99"))
        assertTrue(v("0.1.0") > v("0.0.99"))
        assertEquals(0, v("v0.0.21").compareTo(v("0.0.21")))
    }

    @Test fun notes_show_once_for_each_version() {
        // Updated from a version that recorded what it showed.
        assertEquals(ReleaseNotesStep.SHOW, ReleaseNotesRule.step("0.0.20", "0.0.21", "0.0.21"))
        // Updated from a version before the notes existed: onboarding was done there, since new installs record.
        assertEquals(ReleaseNotesStep.SHOW, ReleaseNotesRule.step(null, "0.0.21", "0.0.21"))
        // Another build of the version already seen, and an older app after a downgrade.
        assertEquals(ReleaseNotesStep.NONE, ReleaseNotesRule.step("0.0.21", "0.0.21", "0.0.21"))
        assertEquals(ReleaseNotesStep.NONE, ReleaseNotesRule.step("0.0.22", "0.0.21", "0.0.21"))
        // A record that cannot be read shows the notes rather than never.
        assertEquals(ReleaseNotesStep.SHOW, ReleaseNotesRule.step("broken", "0.0.21", "0.0.21"))
    }

    @Test fun a_version_without_its_notes_records_itself() {
        assertEquals(ReleaseNotesStep.RECORD, ReleaseNotesRule.step("0.0.21", "0.0.22", "0.0.21"))
        assertEquals(ReleaseNotesStep.RECORD, ReleaseNotesRule.step(null, "0.0.22", "0.0.21"))
        // Once recorded, the notes written later in that version do not show on this device.
        assertEquals(ReleaseNotesStep.NONE, ReleaseNotesRule.step("0.0.22", "0.0.22", "0.0.22"))
        // A running version name that cannot be read never shows anything.
        assertEquals(ReleaseNotesStep.NONE, ReleaseNotesRule.step(null, "dev", "0.0.21"))
    }
}
