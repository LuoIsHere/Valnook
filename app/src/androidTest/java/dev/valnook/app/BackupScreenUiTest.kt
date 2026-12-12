package dev.valnook.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.valnook.designsystem.ValnookTheme
import dev.valnook.domain.cloud.CloudBackupDescriptor
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.UnavailableCloudBackupService
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.portability.*
import dev.valnook.domain.repository.SettingsRepository
import dev.valnook.feature.backup.BackupScreen
import dev.valnook.feature.backup.BackupViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.junit.Rule
import org.junit.Test

class BackupScreenUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun connected_name_and_email_wrap_within_a_compact_screen() {
        val display = "Alex · long.synthetic.email.address.for.layout@example.com"
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = flowOf(CloudBackupRuntimeState(connected = true, accountDisplay = display))
        }
        val settings = object : SettingsRepository { override fun observeSettings() = flowOf(AppSettings()) }
        val vm = BackupViewModel(UnavailableDataPortability, settings, false, cloud)
        rule.setContent { ValnookTheme {
            Box(Modifier.width(280.dp)) { BackupScreen(vm, false) }
        } }
        val node = rule.scrollToTag("cloud-account-display").assertTextEquals(display)
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        node.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        org.junit.Assert.assertEquals(2, layouts.single().lineCount)
        org.junit.Assert.assertFalse(layouts.single().didOverflowWidth)
    }

    @Test fun microsoft_connect_disconnect_and_reconnect_are_locally_simulated() {
        val cloudState = MutableStateFlow(CloudBackupRuntimeState())
        var connections = 0
        var signOuts = 0
        val auth = object : dev.valnook.feature.backup.CloudAuthorization {
            override suspend fun connect(activity: android.app.Activity): dev.valnook.feature.backup.CloudAuthorizationOutcome {
                connections++
                return dev.valnook.feature.backup.CloudAuthorizationOutcome.Granted(
                    dev.valnook.domain.cloud.CloudAuthorizationGrant("synthetic", dev.valnook.domain.cloud.CloudProvider.ONEDRIVE))
            }
            override suspend fun disconnect(): Boolean { signOuts++; return true }
            override suspend fun managementUrl() = "https://account.live.com/consent/Manage"
        }
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = cloudState
            override suspend fun connect(grant: dev.valnook.domain.cloud.CloudAuthorizationGrant) {
                org.junit.Assert.assertEquals(dev.valnook.domain.cloud.CloudProvider.ONEDRIVE, grant.provider)
                cloudState.value = CloudBackupRuntimeState(connected = true, accountDisplay = "Synthetic account")
            }
            override suspend fun disconnect() { cloudState.value = CloudBackupRuntimeState() }
        }
        val settings = object : SettingsRepository { override fun observeSettings() = flowOf(AppSettings()) }
        val vm = BackupViewModel(UnavailableDataPortability, settings, false, cloud, auth)
        rule.setContent { ValnookTheme { BackupScreen(vm, false) } }
        // The notice comes first; turning it down does not connect.
        rule.scrollToTag("cloud-connect").performClick()
        rule.onNodeWithTag("cloud-notice").assertExists()
        rule.onNodeWithTag("cloud-notice-cancel").performClick()
        rule.waitForIdle()
        org.junit.Assert.assertEquals(0, connections)
        rule.scrollToTag("cloud-connect").performClick()
        rule.onNodeWithTag("cloud-notice-accept").performClick()
        rule.scrollToTag("cloud-disconnect").performClick()
        rule.scrollToTag("cloud-connect").performClick()
        rule.onNodeWithTag("cloud-notice-accept").performClick()
        rule.waitForIdle()
        org.junit.Assert.assertEquals(2, connections)
        org.junit.Assert.assertEquals(1, signOuts)
        rule.onAllNodesWithText("Google", substring = true).assertCountEquals(0)
    }

    @Test fun cloud_list_tells_not_fetched_from_really_empty() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val cloudState = MutableStateFlow(CloudBackupRuntimeState(connected = true, accountDisplay = "Synthetic account"))
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = cloudState
        }
        val settings = object : SettingsRepository { override fun observeSettings() = flowOf(AppSettings()) }
        val vm = BackupViewModel(UnavailableDataPortability, settings, false, cloud)
        rule.setContent { ValnookTheme { BackupScreen(vm, false) } }
        rule.scrollToTag("cloud-backups-empty")
        rule.onNodeWithText(context.getString(dev.valnook.feature.backup.R.string.cloud_backups_not_fetched)).assertExists()
        rule.onNodeWithTag("cloud-backups-refreshed").assertDoesNotExist()
        cloudState.value = cloudState.value.copy(backupsRefreshedAtUtc = "2026-11-05T01:02:03Z")
        rule.waitForIdle()
        rule.scrollToTag("cloud-backups-empty")
        rule.onNodeWithText(context.getString(dev.valnook.feature.backup.R.string.cloud_no_backups)).assertExists()
        rule.onNodeWithTag("cloud-backups-refreshed").assertExists()
    }

    @Test fun demo_has_only_spreadsheet_export_and_no_cloud_authorization() {
        val settings = object : SettingsRepository { override fun observeSettings() = flowOf(AppSettings()) }
        val vm = BackupViewModel(UnavailableDataPortability, settings, true)
        rule.setContent { ValnookTheme { BackupScreen(vm, true) } }
        rule.onNodeWithTag("backup-export-excel").assertExists()
        rule.onNodeWithTag("backup-create").assertDoesNotExist()
        rule.onNodeWithTag("backup-restore").assertDoesNotExist()
        rule.onNodeWithTag("cloud-connect").assertDoesNotExist()
        rule.onNodeWithTag("cloud-title-icon").assertDoesNotExist()
    }

    @Test fun cloud_detail_expands_for_the_selected_backup_and_collapses_again() {
        val first = descriptor("first", "first.val_backup", "2026-10-01T08:00:00Z")
        val cloudState = MutableStateFlow(CloudBackupRuntimeState(
            connected = true,
            accountDisplay = "Test account",
            folderName = "Valnook_backup",
            backups = listOf(first)
        ))
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = cloudState
        }
        val settings = object : SettingsRepository {
            override fun observeSettings() = flowOf(AppSettings())
        }
        val vm = BackupViewModel(UnavailableDataPortability, settings, demo = false, cloudBackup = cloud)

        rule.setContent { ValnookTheme { BackupScreen(vm, demoMode = false) } }
        rule.onNodeWithTag("cloud-title-icon", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("cloud-backup-detail-first").assertDoesNotExist()
        rule.scrollToTag("cloud-backup-first").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("cloud-backup-detail-first").assertExists()

        rule.scrollToTag("cloud-backup-first").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("cloud-backup-detail-first").assertDoesNotExist()
        // A lazy list only composes what is near the screen, so scroll the list rather than the node.
        rule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("cloud-microsoft-attribution"))
        rule.onNodeWithTag("cloud-microsoft-attribution").assertExists()
    }

    @Test fun local_failure_and_saved_result_show_above_the_onedrive_section() {
        val vm = BackupViewModel(FakePortability(prepareFailure = PortabilityErrorCode.INVALID_ARCHIVE),
            emptySettings, demo = false, cloudBackup = connectedCloud())
        rule.setContent { ValnookTheme { BackupScreen(vm, demoMode = false) } }
        rule.runOnIdle { vm.prepareRestore("broken.val_backup") { java.io.ByteArrayInputStream(ByteArray(0)) } }
        val error = rule.onNodeWithTag("backup-error").assertIsDisplayed().getUnclippedBoundsInRoot()
        val title = rule.onNodeWithTag("cloud-title-icon", useUnmergedTree = true).getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(error.bottom < title.top)
        rule.onNodeWithTag("backup-restore").assertIsDisplayed()

        rule.runOnIdle { vm.createBackup(vm.backupRequest(), { java.io.ByteArrayOutputStream() }) }
        val saved = rule.onNodeWithTag("backup-completed").assertIsDisplayed().getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(saved.bottom < rule.onNodeWithTag("cloud-title-icon", useUnmergedTree = true)
            .getUnclippedBoundsInRoot().top)
        rule.onNodeWithTag("backup-error").assertDoesNotExist()
    }

    @Test fun restore_preview_scrolls_into_view_and_its_error_sits_below_the_confirm_button() {
        val vm = BackupViewModel(FakePortability(commitFailure = PortabilityErrorCode.CONFIRMATION_MISMATCH),
            emptySettings, demo = false, cloudBackup = connectedCloud())
        rule.setContent { ValnookTheme { BackupScreen(vm, demoMode = false) } }
        rule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("cloud-microsoft-attribution"))
        rule.onNodeWithTag("backup-restore").assertIsNotDisplayed()
        rule.runOnIdle { vm.prepareRestore("ok.val_backup") { java.io.ByteArrayInputStream(ByteArray(0)) } }
        rule.waitForIdle()
        rule.onNodeWithTag("backup-restore-preview").assertIsDisplayed()
        // The automatic exchange rate switch is device-local and stays as it is.
        rule.scrollToTag("backup-preview-fx").assertIsDisplayed()

        rule.scrollToTag("backup-continue").performClick()
        rule.runOnIdle { vm.updateConfirmation("123456") }
        rule.scrollToTag("backup-confirm-restore").performClick()
        rule.waitForIdle()
        val confirm = rule.onNodeWithTag("backup-confirm-restore").assertIsDisplayed().getUnclippedBoundsInRoot()
        val error = rule.onNodeWithTag("backup-error").assertIsDisplayed().getUnclippedBoundsInRoot()
        org.junit.Assert.assertTrue(error.top >= confirm.bottom)
    }

    @Test fun failed_attempt_shows_its_reason_under_the_latest_result() {
        val cloudState = MutableStateFlow(CloudBackupRuntimeState(connected = true, accountDisplay = "Test account",
            attemptState = dev.valnook.domain.cloud.BackupAttemptState.FAILED,
            latestError = dev.valnook.domain.cloud.CloudBackupError.UPLOAD_FAILED))
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = cloudState
        }
        val vm = BackupViewModel(UnavailableDataPortability, emptySettings, demo = false, cloudBackup = cloud)
        rule.setContent { ValnookTheme { BackupScreen(vm, demoMode = false) } }
        val resources = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.resources
        rule.scrollToTag("cloud-latest-reason")
            .assertTextEquals(resources.getString(dev.valnook.feature.backup.R.string.cloud_reason_upload))

        cloudState.value = cloudState.value.copy(latestError = dev.valnook.domain.cloud.CloudBackupError.DRIVE_PERMISSION)
        rule.onNodeWithTag("cloud-latest-reason")
            .assertTextEquals(resources.getString(dev.valnook.feature.backup.R.string.cloud_error_drive_permission))

        cloudState.value = cloudState.value.copy(attemptState = dev.valnook.domain.cloud.BackupAttemptState.SUCCEEDED,
            latestError = null)
        rule.onNodeWithTag("cloud-latest-reason").assertDoesNotExist()
        cloudState.value = cloudState.value.copy(attemptState = dev.valnook.domain.cloud.BackupAttemptState.WAITING_NETWORK,
            latestError = dev.valnook.domain.cloud.CloudBackupError.NO_NETWORK)
        rule.onNodeWithTag("cloud-latest-reason").assertDoesNotExist()
    }

    @Test fun a_running_backup_shows_its_step_under_the_button_which_waits_for_it() {
        val running = dev.valnook.domain.cloud.BackupAttemptState.CONNECTING
        val cloudState = MutableStateFlow(CloudBackupRuntimeState(connected = true, accountDisplay = "Test account",
            attemptState = dev.valnook.domain.cloud.BackupAttemptState.SUCCEEDED))
        val images = MutableStateFlow(dev.valnook.domain.cloud.CloudImageStatus())
        var backups = 0
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = cloudState
            override fun observeImages() = images
            override suspend fun manualBackup() {
                backups++
                cloudState.value = cloudState.value.copy(attemptState = running)
            }
        }
        val vm = BackupViewModel(UnavailableDataPortability, emptySettings, demo = false, cloudBackup = cloud)
        rule.setContent { ValnookTheme { BackupScreen(vm, demoMode = false) } }
        rule.onNodeWithTag("cloud-backup-progress").assertDoesNotExist()
        rule.scrollToTag("cloud-backup-now").performClick()
        rule.waitUntil(5_000) { backups == 1 }
        // Shown as soon as the tap hands the backup over, and the button waits for it.
        rule.onNodeWithTag("cloud-backup-step")
            .assertTextEquals(text.getString(dev.valnook.feature.backup.R.string.cloud_status_connecting))
        rule.onNodeWithTag("cloud-backup-now").assertIsNotEnabled()
        cloudState.value = cloudState.value.copy(attemptState = dev.valnook.domain.cloud.BackupAttemptState.UPLOADING)
        rule.onNodeWithTag("cloud-backup-step")
            .assertTextEquals(text.getString(dev.valnook.feature.backup.R.string.cloud_status_uploading))

        // The data is backed up; its pictures are checked next, and the button still waits.
        cloudState.value = cloudState.value.copy(attemptState = dev.valnook.domain.cloud.BackupAttemptState.SUCCEEDED)
        images.value = dev.valnook.domain.cloud.CloudImageStatus(checking = true)
        rule.onNodeWithTag("cloud-backup-step")
            .assertTextEquals(text.getString(dev.valnook.feature.backup.R.string.cloud_status_checking_pictures))
        rule.onNodeWithTag("cloud-backup-now").assertIsNotEnabled()
        // Pictures going up show their own count with the pictures instead.
        images.value = dev.valnook.domain.cloud.CloudImageStatus(checking = true, uploading = 1 to 4)
        rule.onNodeWithTag("cloud-backup-progress").assertDoesNotExist()
        rule.scrollToTag("cloud-images-progress").assertIsDisplayed()
        rule.onNodeWithTag("cloud-backup-now").assertIsNotEnabled()
        images.value = dev.valnook.domain.cloud.CloudImageStatus()
        rule.onNodeWithTag("cloud-backup-now").assertIsEnabled()
    }

    @Test fun pictures_on_the_backup_page_wait_for_the_notice_and_ask_before_moving_many() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("valnook_backup_prompts", 0).edit().clear().commit()
        val images = MutableStateFlow(dev.valnook.domain.cloud.CloudImageStatus(noticeNeeded = true, onDevice = 3, notUploaded = 3))
        var read = 0; var backups = 0; var fetched = 0; var stopped = 0; var disconnected = 0
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = flowOf(CloudBackupRuntimeState(connected = true, accountDisplay = "Test account",
                folderName = "Valnook_backup"))
            override fun observeImages() = images
            override fun acknowledgeImageNotice() { read++; images.value = images.value.copy(noticeNeeded = false) }
            override suspend fun manualBackup() { backups++ }
            override suspend fun fetchMissingImages(attachedSinceMs: Long?): Int { fetched++; return 0 }
            override fun stopImageTransfer() { stopped++ }
            override suspend fun disconnect() { disconnected++ }
        }
        val vm = BackupViewModel(FakePortability(), emptySettings, demo = false, cloudBackup = cloud)
        rule.setContent { ValnookTheme { BackupScreen(vm, demoMode = false) } }
        // Pictures wait for the notice, which can be read from the line saying so.
        rule.scrollToTag("cloud-images-notice-needed").assertIsDisplayed()
        rule.onNodeWithTag("cloud-images-read-notice").performClick()
        rule.onNodeWithTag("cloud-notice-accept").performClick()
        rule.waitUntil(5_000) { read == 1 }
        rule.scrollToTag("cloud-images-pending").assertIsDisplayed()

        // Many pictures to send: first a reminder to keep the screen on; cancelling sends nothing.
        images.value = images.value.copy(onDevice = 30, notUploaded = 30)
        rule.scrollToTag("cloud-backup-now").performClick()
        rule.onNodeWithTag("cloud-foreground-reminder").assertExists()
        rule.onNodeWithTag("cloud-foreground-cancel").performClick()
        rule.waitForIdle()
        org.junit.Assert.assertEquals(0, backups)
        rule.scrollToTag("cloud-backup-now").performClick()
        rule.onNodeWithTag("cloud-foreground-skip").performClick()
        rule.onNodeWithTag("cloud-foreground-continue").performClick()
        rule.waitUntil(5_000) { backups == 1 }
        // Not reminded again.
        rule.scrollToTag("cloud-backup-now").performClick()
        rule.waitUntil(5_000) { backups == 2 }
        rule.onNodeWithTag("cloud-foreground-reminder").assertDoesNotExist()

        images.value = images.value.copy(uploading = 3 to 30)
        rule.scrollToTag("cloud-images-uploading").assertIsDisplayed()
        rule.onNodeWithTag("cloud-images-stop").performClick()
        org.junit.Assert.assertEquals(1, stopped)
        images.value = dev.valnook.domain.cloud.CloudImageStatus(problem = dev.valnook.domain.cloud.CloudImageProblem.FOLDER_CONFLICT,
            onDevice = 30, notUploaded = 30)
        rule.scrollToTag("cloud-images-conflict").assertIsDisplayed()
        rule.onNodeWithTag("cloud-images-pending").assertDoesNotExist()

        images.value = dev.valnook.domain.cloud.CloudImageStatus(onlyInCloud = 40, missing = 2)
        rule.scrollToTag("cloud-images-missing").assertIsDisplayed()
        rule.scrollToTag("cloud-images-fetch-all").performClick()
        rule.waitUntil(5_000) { fetched == 1 }
        // Disconnecting with pictures only in OneDrive asks first; with some still there after a fetch, it does not
        // disconnect and says how many.
        rule.scrollToTag("cloud-disconnect").performClick()
        rule.onNodeWithTag("cloud-disconnect-fetch").performClick()
        rule.waitUntil(5_000) { fetched == 2 }
        rule.scrollToTag("cloud-disconnect-held").assert(hasAnyDescendant(hasText("40", substring = true)))
        org.junit.Assert.assertEquals(0, disconnected)
        rule.scrollToTag("cloud-disconnect").performClick()
        rule.onNodeWithTag("cloud-disconnect-pictures").assertExists()
        rule.onNodeWithTag("cloud-disconnect-anyway").performClick()
        rule.waitUntil(5_000) { disconnected == 1 }

        // A data backup saved to a file says it holds no pictures; its restore preview says what happens to them.
        images.value = dev.valnook.domain.cloud.CloudImageStatus(onDevice = 5)
        rule.runOnIdle { vm.createBackup(vm.backupRequest(), { java.io.ByteArrayOutputStream() }) }
        rule.scrollToTag("backup-no-pictures").assertTextContains("5", substring = true)
        rule.runOnIdle { vm.prepareRestore("ok.val_backup") { java.io.ByteArrayInputStream(ByteArray(0)) } }
        rule.scrollToTag("backup-preview-pictures").assertIsDisplayed()
        // No encrypted backup in the folder: its pictures need no key.
        rule.onNodeWithTag("backup-preview-pictures-encrypted").assertDoesNotExist()
    }

    @Test fun picture_moves_show_their_progress_and_what_is_left_while_the_setting_still_matches() {
        val images = MutableStateFlow(dev.valnook.domain.cloud.CloudImageStatus(moving = 2 to 5, toMove = 3,
            move = dev.valnook.domain.cloud.CloudImageMove.ENCRYPT))
        val setting = MutableStateFlow<dev.valnook.domain.encryption.BackupEncryptionState>(
            dev.valnook.domain.encryption.BackupEncryptionState.On(1L))
        var stopped = 0
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() =
                flowOf(CloudBackupRuntimeState(connected = true, accountDisplay = "Synthetic"))
            override fun observeImages() = images
            override fun stopImageTransfer() { stopped++ }
        }
        val encryption = object : dev.valnook.domain.encryption.BackupEncryptionService by
            dev.valnook.domain.encryption.UnavailableBackupEncryptionService {
            override val available = true
            override fun observeState() = setting
        }
        val vm = BackupViewModel(UnavailableDataPortability, emptySettings, false, cloud, encryption = encryption)
        rule.setContent { ValnookTheme { BackupScreen(vm, false) } }
        rule.scrollToTag("cloud-images-moving")
            .assertTextEquals(text.getString(dev.valnook.feature.backup.R.string.cloud_images_encrypting, 2, 5))
        rule.onNodeWithTag("cloud-images-to-move").assertDoesNotExist()
        rule.onNodeWithTag("cloud-images-stop").performClick()
        rule.waitUntil(5_000) { stopped == 1 }

        images.value = dev.valnook.domain.cloud.CloudImageStatus(toMove = 3,
            move = dev.valnook.domain.cloud.CloudImageMove.ENCRYPT)
        rule.scrollToTag("cloud-images-to-move")
            .assertTextEquals(text.getString(dev.valnook.feature.backup.R.string.cloud_images_to_encrypt, 3))
        // Turned off since: the count is the old setting's until the next backup counts the other way.
        setting.value = dev.valnook.domain.encryption.BackupEncryptionState.Off
        rule.onNodeWithTag("cloud-images-to-move").assertDoesNotExist()

        images.value = dev.valnook.domain.cloud.CloudImageStatus(moving = 0 to 3, toMove = 3,
            move = dev.valnook.domain.cloud.CloudImageMove.DECRYPT)
        rule.scrollToTag("cloud-images-moving")
            .assertTextEquals(text.getString(dev.valnook.feature.backup.R.string.cloud_images_decrypting, 0, 3))
        images.value = dev.valnook.domain.cloud.CloudImageStatus(toMove = 1,
            move = dev.valnook.domain.cloud.CloudImageMove.DECRYPT)
        rule.scrollToTag("cloud-images-to-move")
            .assertTextEquals(text.getString(dev.valnook.feature.backup.R.string.cloud_images_to_decrypt, 1))
    }

    @Test fun a_plain_backup_from_a_folder_encrypted_since_says_its_pictures_need_the_key() {
        val plain = descriptor("plain", "plain.val_backup", "2026-01-01T03:04:05Z")
        val encrypted = descriptor("enc", "enc.val_backup", "2026-01-02T03:04:05Z")
            .copy(formatVersion = 2, encrypted = true, verificationState = "verified")
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = flowOf(CloudBackupRuntimeState(connected = true, accountDisplay = "Synthetic",
                backups = listOf(encrypted, plain)))
        }
        val vm = BackupViewModel(FakePortability(), emptySettings, demo = false, cloudBackup = cloud)
        rule.setContent { ValnookTheme { BackupScreen(vm, demoMode = false) } }
        rule.runOnIdle { vm.prepareRestore("plain.val_backup") { java.io.ByteArrayInputStream(ByteArray(0)) } }
        rule.scrollToTag("backup-preview-pictures-encrypted").assertIsDisplayed()
    }

    private val emptySettings = object : SettingsRepository { override fun observeSettings() = flowOf(AppSettings()) }

    private fun connectedCloud() = object : CloudBackupService by UnavailableCloudBackupService {
        override val cloudAllowed = true
        override fun observeState() = flowOf(CloudBackupRuntimeState(connected = true, accountDisplay = "Test account",
            folderName = "Valnook_backup",
            backups = (1..12).map { descriptor("b$it", "b$it.val_backup", "2026-10-${10 + it}T08:00:00Z") }))
    }

    private class FakePortability(
        val prepareFailure: PortabilityErrorCode? = null,
        val commitFailure: PortabilityErrorCode? = null
    ) : DataPortability {
        override val backupAndRestoreAllowed = true
        override suspend fun createBackup(backupId: String, output: java.io.OutputStream,
            progress: (PortabilityProgress) -> Unit) =
            PortableFileResult("saved.val_backup", 1, "00", 1, "2026-10-14T08:00:00Z", outputVerified = false)
        override suspend fun prepareRestore(input: java.io.InputStream, sourceName: String,
            progress: (PortabilityProgress) -> Unit): RestorePreview {
            prepareFailure?.let { throw PortabilityException(it) }
            return RestorePreview("candidate", sourceName, "00", "backup", "2026-10-14T08:00:00Z", "0.0.17", 17,
                "test", 19, 1, 7, 1, 1, 1, 3, 0, null, true, emptyList())
        }
        override suspend fun issueRestoreChallenge(candidateId: String) = RestoreChallenge(candidateId, "123456")
        override suspend fun commitRestore(candidateId: String, challenge: String, confirmation: String,
            progress: (PortabilityProgress) -> Unit): RestoreResult {
            commitFailure?.let { throw PortabilityException(it) }
            return RestoreResult("attempt", 1, "2026-10-14T08:00:00Z")
        }
        override suspend fun cancelRestore(candidateId: String) = Unit
        override suspend fun exportWorkbook(reportId: String, language: dev.valnook.domain.model.AppLanguage,
            demo: Boolean, output: java.io.OutputStream, progress: (PortabilityProgress) -> Unit) =
            throw PortabilityException(PortabilityErrorCode.INTERNAL)
    }
    private fun encryptionOn() = object : dev.valnook.domain.encryption.BackupEncryptionService by
        dev.valnook.domain.encryption.UnavailableBackupEncryptionService {
        override val available = true
        override fun observeState() = flowOf<dev.valnook.domain.encryption.BackupEncryptionState>(
            dev.valnook.domain.encryption.BackupEncryptionState.On(1L))
    }

    private val text = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.resources

    @Test fun the_encryption_row_opens_the_encryption_page() {
        val settings = object : SettingsRepository { override fun observeSettings() = flowOf(AppSettings()) }
        val vm = BackupViewModel(UnavailableDataPortability, settings, false, encryption = encryptionOn())
        var opened = 0
        rule.setContent { ValnookTheme { BackupScreen(vm, false, onEncryption = { opened++ }) } }
        rule.onNodeWithTag("backup-encryption-row").assertExists()
        rule.onNodeWithText(text.getString(dev.valnook.feature.backup.R.string.backup_encryption_on)).assertExists()
        rule.onNodeWithTag("backup-encryption-row").performClick()
        rule.runOnIdle { org.junit.Assert.assertEquals(1, opened) }
    }

    @Test fun the_plain_backups_hint_waits_for_a_verified_encrypted_backup() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences("valnook_backup_prompts", android.content.Context.MODE_PRIVATE)
            .edit().remove("plain_backups_hint_off").commit()
        val plain = descriptor("plain", "plain.val_backup", "2026-01-01T03:04:05Z")
        val encrypted = descriptor("enc", "enc.val_backup", "2026-01-02T03:04:05Z")
            .copy(formatVersion = 2, encrypted = true, verificationState = "unverified")
        val backups = MutableStateFlow(listOf(encrypted, plain))
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = backups.map { CloudBackupRuntimeState(connected = true,
                accountDisplay = "Synthetic", backups = it) }
        }
        val vm = BackupViewModel(UnavailableDataPortability, emptySettings, false, cloud, encryption = encryptionOn())
        rule.setContent { ValnookTheme { BackupScreen(vm, false) } }
        rule.onNodeWithTag("cloud-backup-now").assertExists()
        rule.onNodeWithTag("cloud-plain-backups-left").assertDoesNotExist()
        backups.value = listOf(encrypted.copy(verificationState = "verified"), plain)
        rule.scrollToTag("cloud-plain-backups-left").assertIsDisplayed()
    }

    @Test fun restoring_an_encrypted_cloud_backup_asks_for_the_passphrase() {
        val backup = descriptor("first", "Valnook_cloud.val_backup", "2026-01-02T03:04:05Z").copy(formatVersion = 2,
            encrypted = true)
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = flowOf(CloudBackupRuntimeState(connected = true, accountDisplay = "Synthetic",
                backups = listOf(backup)))
            override suspend fun stageForRestore(fileId: String) =
                dev.valnook.domain.cloud.CloudRestoreDownload("local", backup.fileName, byteArrayOf(1))
            override fun openStagedRestore(localId: String): java.io.InputStream = java.io.ByteArrayInputStream(byteArrayOf(1))
            override fun releaseStagedRestore(localId: String) = Unit
        }
        val tried = mutableListOf<String>()
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun prepareRestore(input: java.io.InputStream, sourceName: String,
                unlock: dev.valnook.domain.encryption.BackupUnlock?, cloudKeyFile: ByteArray?,
                progress: (PortabilityProgress) -> Unit): RestorePreview {
                val chars = (unlock as? dev.valnook.domain.encryption.BackupUnlock.Passphrase)?.chars
                    ?: throw PortabilityException(PortabilityErrorCode.SECRET_REQUIRED)
                tried += String(chars)
                if (String(chars) != "the passphrase") throw PortabilityException(PortabilityErrorCode.WRONG_SECRET)
                return RestorePreview("candidate", sourceName, "hash", "backup", "2026-01-02T03:04:05Z", "app", 1,
                    "build", 10, 2, 1, 1, 1, 1, 3, 1, null, true, emptyList(), encrypted = true, keyId = "key")
            }
        }
        val settings = object : SettingsRepository { override fun observeSettings() = flowOf(AppSettings()) }
        val vm = BackupViewModel(portability, settings, false, cloud, encryption = encryptionOn())
        rule.setContent { ValnookTheme { BackupScreen(vm, false) } }
        rule.scrollToTag("cloud-backup-first").performClick()
        rule.scrollToTag("cloud-restore-first").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("backup-secret").fetchSemanticsNodes().isNotEmpty() }

        rule.onNodeWithTag("backup-secret-input").performTextInput("not it")
        rule.onNodeWithTag("backup-secret-open").performClick()
        rule.waitUntil(5_000) { tried.size == 1 }
        rule.onNodeWithText(text.getString(dev.valnook.feature.backup.R.string.backup_secret_wrong)).assertExists()
        rule.onNodeWithTag("backup-secret").assertExists()

        rule.onNodeWithTag("backup-secret-input").performTextReplacement("the passphrase")
        rule.onNodeWithTag("backup-secret-open").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("backup-restore-preview").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("backup-secret").assertDoesNotExist()
        org.junit.Assert.assertEquals(listOf("not it", "the passphrase"), tried)
    }

    @Test fun a_key_pause_says_why_and_links_to_the_encryption_page() {
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = flowOf(CloudBackupRuntimeState(connected = true, accountDisplay = "Synthetic",
                pauseReason = dev.valnook.domain.cloud.BackupPauseReason.KEY_REQUIRED))
        }
        val settings = object : SettingsRepository { override fun observeSettings() = flowOf(AppSettings()) }
        val vm = BackupViewModel(UnavailableDataPortability, settings, false, cloud, encryption = encryptionOn())
        var opened = 0
        rule.setContent { ValnookTheme { BackupScreen(vm, false, onEncryption = { opened++ }) } }
        rule.onNodeWithText(text.getString(dev.valnook.feature.backup.R.string.cloud_paused_key_required))
            .performScrollTo().assertExists()
        rule.scrollToTag("cloud-open-encryption").performClick()
        rule.runOnIdle { org.junit.Assert.assertEquals(1, opened) }
    }

    private fun descriptor(id: String, fileName: String, createdAt: String) = CloudBackupDescriptor(
        fileId = id,
        fileName = fileName,
        snapshotCreatedAtUtc = createdAt,
        driveCreatedAtUtc = createdAt,
        byteCount = 1024,
        appVersion = "0.0.6",
        internalBuildRevision = "test",
        databaseSchemaVersion = 10,
        formatVersion = 1,
        dataSchemaVersion = 1,
        verificationState = "verified",
        compatible = true
    )
}
