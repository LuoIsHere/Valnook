package dev.valnook.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupEncryptionState
import dev.valnook.domain.encryption.EncryptionSetupMode
import dev.valnook.domain.encryption.NewRecoveryKey
import dev.valnook.domain.encryption.PassphraseIssue
import dev.valnook.domain.encryption.UnavailableBackupEncryptionService
import dev.valnook.feature.encryption.EncryptionScreen
import dev.valnook.feature.encryption.EncryptionViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class EncryptionScreenUiTest {
    @get:Rule val rule = createComposeRule()

    private val text = InstrumentationRegistry.getInstrumentation().targetContext.resources
    private fun string(id: Int) = text.getString(id)

    /** Made-up groups; the check asks for groups 3 and 9. */
    private val key = NewRecoveryKey(List(11) { "K${('A' + it)}${it}Q".padEnd(5, 'Z') }, listOf(2, 8))

    private inner class FakeService : BackupEncryptionService by UnavailableBackupEncryptionService {
        val status = MutableStateFlow<BackupEncryptionState>(BackupEncryptionState.Off)
        val enabled = mutableListOf<String>()
        override val available = true
        override fun observeState() = status
        override fun checkPassphrase(passphrase: CharArray): PassphraseIssue? = when {
            passphrase.any { it !in ' '..'~' } -> PassphraseIssue.UNSUPPORTED_CHARACTER
            passphrase.size < 10 -> PassphraseIssue.TOO_SHORT
            else -> null
        }.also { passphrase.fill('\u0000') }
        override suspend fun setupMode() = EncryptionSetupMode.NEW
        override suspend fun enable(passphrase: CharArray, replaceDisabled: Boolean): NewRecoveryKey {
            enabled += String(passphrase)
            passphrase.fill('\u0000')
            status.value = BackupEncryptionState.On(1L)
            return key
        }
    }

    private fun show(service: FakeService) {
        val vm = EncryptionViewModel(service)
        rule.setContent { ValnookTheme { EncryptionScreen(vm) } }
    }

    private fun toPassphraseStep() {
        rule.onNodeWithTag("encryption-turn-on").performClick()
        rule.onNodeWithTag("setup-continue").performScrollTo().performClick()
    }

    @Test fun turning_on_goes_through_every_step_and_a_wrong_check_cannot_finish() {
        val service = FakeService()
        show(service)
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_off)).assertIsDisplayed()
        toPassphraseStep()

        rule.onNodeWithTag("secret-passphrase").performTextInput("correct horse battery")
        rule.onNodeWithTag("secret-passphrase-again").performTextInput("correct horse battery")
        rule.onNodeWithTag("setup-turn-on").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(listOf("correct horse battery"), service.enabled)

        rule.onNodeWithTag("recovery-key").assertIsDisplayed()
        rule.onNodeWithText(key.groups[0]).assertIsDisplayed()
        rule.onNodeWithTag("setup-key-copy").performScrollTo().performClick()
        rule.onNodeWithTag("setup-key-copied").assertExists()
        rule.onNodeWithTag("setup-key-saved").performScrollTo().performClick()

        rule.onNodeWithTag("check-group-0").performTextInput(key.groups[2])
        rule.onNodeWithTag("check-group-1").performTextInput(key.groups[7])
        rule.onNodeWithTag("setup-check-done").performScrollTo().performClick()
        rule.onNodeWithTag("setup-check-failed").assertExists()
        rule.onNodeWithTag("recovery-key").assertDoesNotExist()

        rule.onNodeWithTag("check-group-1").performTextReplacement(key.groups[8].lowercase())
        rule.onNodeWithTag("setup-check-done").performScrollTo().performClick()
        rule.onNodeWithTag("encryption-notice").assertIsDisplayed()
        rule.onNodeWithTag("notice-ok").performClick()
        rule.onNodeWithTag("encryption-notice").assertDoesNotExist()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.encryption_summary_on)).assertIsDisplayed()
    }

    @Test fun different_passphrases_are_refused() {
        val service = FakeService()
        show(service)
        toPassphraseStep()
        rule.onNodeWithTag("secret-passphrase").performTextInput("correct horse battery")
        rule.onNodeWithTag("secret-passphrase-again").performTextInput("correct horse batterz")
        rule.onNodeWithTag("setup-turn-on").performScrollTo().performClick()
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.setup_passphrase_mismatch)).assertExists()
        assertTrue(service.enabled.isEmpty())
        rule.onNodeWithTag("recovery-key").assertDoesNotExist()
    }

    @Test fun chinese_characters_are_refused_as_they_are_typed() {
        val service = FakeService()
        show(service)
        toPassphraseStep()
        rule.onNodeWithTag("secret-passphrase").performTextInput("口令口令口令口令口令口令")
        rule.onNodeWithText(string(dev.valnook.feature.encryption.R.string.issue_unsupported_character)).assertExists()
        rule.onNodeWithTag("secret-passphrase-again").performTextInput("口令口令口令口令口令口令")
        rule.onNodeWithTag("setup-turn-on").assertIsNotEnabled()

        rule.onNodeWithTag("secret-passphrase").performTextReplacement("plain ascii words")
        rule.onNodeWithTag("secret-passphrase-again").performTextReplacement("plain ascii words")
        rule.onNodeWithTag("setup-turn-on").assertIsEnabled()
    }
}
