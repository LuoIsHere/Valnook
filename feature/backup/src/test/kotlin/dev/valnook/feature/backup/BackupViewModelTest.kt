package dev.valnook.feature.backup

import dev.valnook.domain.cloud.CloudBackupDescriptor
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.CloudImageStatus
import dev.valnook.domain.cloud.CloudRestoreDownload
import dev.valnook.domain.cloud.UnavailableCloudBackupService
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.portability.DataPortability
import dev.valnook.domain.portability.UnavailableDataPortability
import dev.valnook.domain.portability.PortableFileResult
import dev.valnook.domain.portability.PortabilityProgress
import dev.valnook.domain.portability.PortabilityErrorCode
import dev.valnook.domain.portability.PortabilityException
import dev.valnook.domain.portability.PortabilityStage
import dev.valnook.domain.portability.RestorePreview
import dev.valnook.domain.portability.RestoreChallenge
import dev.valnook.domain.portability.RestoreKeyChange
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.repository.SettingsRepository
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackupViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val settings = object : SettingsRepository {
        override fun observeSettings() = flowOf(AppSettings())
    }

    @Before fun prepare() { Dispatchers.setMain(dispatcher) }
    @After fun close() { Dispatchers.resetMain() }

    @Test fun output_requests_use_unique_job_ids_and_the_published_extensions() {
        val real = BackupViewModel(UnavailableDataPortability, settings, demo = false)
        val first = real.backupRequest()
        val second = real.backupRequest()
        assertNotEquals(first.id, second.id)
        assertTrue(first.fileName.startsWith("Valnook_"))
        assertTrue(first.fileName.endsWith(".val_backup"))
        assertTrue(real.workbookRequest().fileName.endsWith(".xlsx"))

        val demo = BackupViewModel(UnavailableDataPortability, settings, demo = true)
        assertTrue(demo.workbookRequest().fileName.startsWith("Valnook_Demo_"))
    }

    @Test fun picker_requests_survive_saving_and_restoring() {
        val scope = androidx.compose.runtime.saveable.SaverScope { true }
        val request = OutputRequest("job-1", "Valnook_20261108_000000Z_job-1.val_backup")
        val saved = with(outputRequestSaver) { scope.save(request) }
        assertEquals(request, outputRequestSaver.restore(requireNotNull(saved)))
        val nothing = with(outputRequestSaver) { scope.save(null) }
        assertNull(nothing?.let { outputRequestSaver.restore(it) })
        val download = CloudDownloadRequest("file-1", "backup.val_backup")
        assertEquals(download, cloudDownloadSaver.restore(requireNotNull(with(cloudDownloadSaver) { scope.save(download) })))
    }

    @Test fun provider_reread_verifies_exact_bytes_and_rejects_partial_output() {
        val bytes = "portable-output".toByteArray()
        val expected = PortableFileResult("test", bytes.size.toLong(), sha256(bytes), 1, "now", false)
        assertTrue(verifyProviderCopy(expected) { ByteArrayInputStream(bytes) })
        assertEquals(false, verifyProviderCopy(expected) { null })
        try {
            verifyProviderCopy(expected) { ByteArrayInputStream(bytes.copyOf(bytes.size - 1)) }
            throw AssertionError("Expected mismatched provider output")
        } catch (error: PortabilityException) {
            assertEquals(PortabilityErrorCode.OUTPUT_UNAVAILABLE, error.errorCode)
        }
    }

    @Test fun cloud_restore_preview_clears_the_file_progress_busy_state() = runTest(dispatcher) {
        val descriptor = CloudBackupDescriptor("file", "backup.val_backup", "created", "drive", 1,
            "app", "build", 10, 1, 1, "verified", true)
        val cloudState = MutableStateFlow(CloudBackupRuntimeState(connected = true,
            backups = listOf(descriptor)))
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = cloudState
            override suspend fun stageForRestore(fileId: String) = CloudRestoreDownload("local", descriptor.fileName)
            override fun openStagedRestore(localId: String): InputStream = ByteArrayInputStream(byteArrayOf(1))
            override fun releaseStagedRestore(localId: String) = Unit
        }
        val preview = RestorePreview("candidate", descriptor.fileName, "hash", "backup", "created",
            "app", 1, "build", 10, 1, 1, 1, 1, 1, 3, 1, null, true, emptyList())
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun prepareRestore(input: InputStream, sourceName: String,
                progress: (PortabilityProgress) -> Unit): RestorePreview {
                progress(PortabilityProgress(PortabilityStage.VALIDATING_INPUT))
                return preview
            }
        }
        val vm = BackupViewModel(portability, settings, demo = false, cloudBackup = cloud)
        advanceUntilIdle()

        vm.prepareCloudRestore(descriptor)
        // Staged and read on a real IO thread, so waited for in real time.
        val restoredState = kotlinx.coroutines.withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) { vm.state.first { it.preview != null || it.error != null || it.cloudError != null } }
        }

        assertEquals(preview, restoredState.preview)
        assertFalse(restoredState.busy)
        assertNull(restoredState.stage)
    }

    @Test fun a_job_stays_busy_while_reading_the_file_back_and_cancel_does_nothing_meanwhile() = runTest(dispatcher) {
        val bytes = "portable-output".toByteArray()
        val reading = java.util.concurrent.CountDownLatch(1)
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun createBackup(backupId: String, output: java.io.OutputStream,
                progress: (PortabilityProgress) -> Unit): PortableFileResult {
                output.write(bytes)
                progress(PortabilityProgress(PortabilityStage.COMPLETE))
                return PortableFileResult("backup.val_backup", bytes.size.toLong(), sha256(bytes), 1, "now", false)
            }
        }
        val vm = BackupViewModel(portability, settings, demo = false)
        vm.createBackup(vm.backupRequest(), { java.io.ByteArrayOutputStream() }) {
            reading.await(); ByteArrayInputStream(bytes)
        }
        val verifying = kotlinx.coroutines.withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) { vm.state.first { it.stage == PortabilityStage.COMPLETE } }
        }
        // The engine is done, but the copy is still being read back: nothing else may start.
        assertTrue(verifying.busy)
        vm.cancelRestore()
        assertEquals(verifying, vm.state.value)
        reading.countDown()
        // Read back on a real thread, so waited for in real time.
        val done = kotlinx.coroutines.withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) { vm.state.first { it.completedFile != null } }
        }
        assertFalse(done.busy)
        assertTrue(done.completedFile!!.outputVerified)
    }

    @Test fun the_finished_backup_names_the_file_as_saved_and_falls_back_to_its_own_name() = runTest(dispatcher) {
        val bytes = "portable-output".toByteArray()
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun createBackup(backupId: String, output: java.io.OutputStream,
                progress: (PortabilityProgress) -> Unit): PortableFileResult {
                output.write(bytes)
                return PortableFileResult("Valnook_engine.val_backup", bytes.size.toLong(), sha256(bytes), 1, "now", false)
            }
        }
        suspend fun finishedName(savedName: String?): String {
            val vm = BackupViewModel(portability, settings, demo = false)
            vm.createBackup(vm.backupRequest(), { java.io.ByteArrayOutputStream() }, savedName) { ByteArrayInputStream(bytes) }
            return kotlinx.coroutines.withContext(Dispatchers.Default.limitedParallelism(1)) {
                withTimeout(5_000) { vm.state.first { !it.busy && it.completedFile != null } }
            }.completedFile!!.also { assertTrue(it.outputVerified) }.fileName
        }
        // Renamed in the picker, and given an extension by the provider.
        assertEquals("Monthly copy.val_backup.zip", finishedName("Monthly copy.val_backup.zip"))
        assertEquals("Valnook_engine.val_backup", finishedName(" "))
        assertEquals("Valnook_engine.val_backup", finishedName(null))
    }

    @Test fun a_cloud_restore_does_not_start_while_a_local_job_runs() = runTest(dispatcher) {
        val bytes = "portable-output".toByteArray()
        val reading = java.util.concurrent.CountDownLatch(1)
        var staged = 0
        val descriptor = CloudBackupDescriptor("file", "backup.val_backup", "created", "drive", 1,
            "app", "build", 10, 1, 1, "verified", true)
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = MutableStateFlow(CloudBackupRuntimeState(connected = true, backups = listOf(descriptor)))
            override suspend fun stageForRestore(fileId: String): CloudRestoreDownload { staged++; return CloudRestoreDownload("local", descriptor.fileName) }
        }
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun createBackup(backupId: String, output: java.io.OutputStream,
                progress: (PortabilityProgress) -> Unit): PortableFileResult {
                output.write(bytes)
                return PortableFileResult("backup.val_backup", bytes.size.toLong(), sha256(bytes), 1, "now", false)
            }
        }
        val vm = BackupViewModel(portability, settings, demo = false, cloudBackup = cloud)
        vm.createBackup(vm.backupRequest(), { java.io.ByteArrayOutputStream() }) { reading.await(); ByteArrayInputStream(bytes) }
        withTimeout(5_000) { vm.state.first { it.busy } }
        vm.prepareCloudRestore(descriptor)
        assertEquals(0, staged)
        reading.countDown()
        // The backup finishes before the test ends, so its thread never outlives it.
        kotlinx.coroutines.withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) { vm.state.first { it.completedFile != null } }
        }
    }

    @Test fun cloud_backup_selection_toggles_and_is_cleared_when_the_file_disappears() = runTest(dispatcher) {
        val first = CloudBackupDescriptor("first", "first.val_backup", "created-1", "drive-1", 1,
            "app", "build", 10, 1, 1, "verified", true)
        val second = CloudBackupDescriptor("second", "second.val_backup", "created-2", "drive-2", 2,
            "app", "build", 10, 1, 1, "verified", true)
        val cloudState = MutableStateFlow(CloudBackupRuntimeState(connected = true,
            backups = listOf(first, second)))
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = cloudState
        }
        val vm = BackupViewModel(UnavailableDataPortability, settings, demo = false, cloudBackup = cloud)
        advanceUntilIdle()

        vm.toggleCloudBackup(first.fileId)
        assertEquals(first.fileId, vm.state.value.selectedCloudBackupId)
        vm.toggleCloudBackup(first.fileId)
        assertNull(vm.state.value.selectedCloudBackupId)
        vm.toggleCloudBackup(second.fileId)
        assertEquals(second.fileId, vm.state.value.selectedCloudBackupId)

        cloudState.value = cloudState.value.copy(backups = listOf(first))
        advanceUntilIdle()
        assertNull(vm.state.value.selectedCloudBackupId)
    }

    /** Restores read files on a real IO thread, so their results are waited for in real time. */
    private suspend fun BackupViewModel.await(condition: (BackupUiState) -> Boolean): BackupUiState =
        state.awaitInRealTime(condition)

    /**
     * Waits off the test clock. The test then carries on inside the event loop of the thread this waited on, so a
     * job it starts next only runs once the test suspends again: the state before that job may still satisfy the
     * next wait, which must therefore be for something only the job brings.
     */
    private suspend fun <T> StateFlow<T>.awaitInRealTime(condition: (T) -> Boolean): T =
        kotlinx.coroutines.withContext(Dispatchers.Default.limitedParallelism(1)) {
            withTimeout(5_000) { first(condition) }
        }

    private fun preview(keyChange: RestoreKeyChange = RestoreKeyChange.NONE) = RestorePreview("candidate",
        "backup.val_backup", "hash", "backup", "created", "app", 1, "build", 10, 2, 1, 1, 1, 1, 3, 1, null, true,
        emptyList(), encrypted = true, keyId = "key", keyChange = keyChange)

    private fun BackupUnlock.text() = String(when (this) {
        is BackupUnlock.Passphrase -> chars
        is BackupUnlock.RecoveryKey -> chars
    })

    @Test fun an_encrypted_file_asks_for_its_secret_and_a_wrong_one_keeps_asking() = runTest(dispatcher) {
        val tried = mutableListOf<String>()
        var opened = 0
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun prepareRestore(input: InputStream, sourceName: String,
                progress: (PortabilityProgress) -> Unit): RestorePreview =
                throw PortabilityException(PortabilityErrorCode.SECRET_REQUIRED)
            override suspend fun prepareRestore(input: InputStream, sourceName: String, unlock: BackupUnlock?,
                cloudKeyFile: ByteArray?, progress: (PortabilityProgress) -> Unit): RestorePreview {
                assertNull("a file never brings a key file", cloudKeyFile)
                val text = unlock!!.text()
                tried += text
                if (text != "the passphrase") throw PortabilityException(PortabilityErrorCode.WRONG_SECRET)
                return preview()
            }
        }
        val vm = BackupViewModel(portability, settings, demo = false)
        vm.prepareRestore("backup.val_backup") { opened++; ByteArrayInputStream(byteArrayOf(1)) }
        assertEquals(SecretPrompt(), vm.await { it.secretPrompt != null && !it.busy }.secretPrompt)

        val wrong = "not it".toCharArray()
        vm.submitSecret(BackupUnlock.Passphrase(wrong))
        assertEquals(SecretPrompt(wrong = true), vm.await { it.secretPrompt?.wrong == true && !it.busy }.secretPrompt)
        assertTrue(wrong.all { it == '\u0000' })

        vm.submitSecret(BackupUnlock.Passphrase("the passphrase".toCharArray()))
        val done = vm.await { it.preview != null }
        assertNull(done.secretPrompt)
        assertFalse(done.busy)
        assertEquals(listOf("not it", "the passphrase"), tried)
        assertEquals("the file is opened again for each attempt", 3, opened)
    }

    @Test fun an_encrypted_cloud_backup_is_downloaded_once_and_read_again_with_the_secret_and_its_key_file() = runTest(dispatcher) {
        val descriptor = CloudBackupDescriptor("file", "backup.val_backup", "created", "drive", 1,
            "app", "build", 10, 2, 1, "verified", true, encrypted = true)
        val keyFile = byteArrayOf(7, 7)
        var staged = 0
        var released = 0
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = MutableStateFlow(CloudBackupRuntimeState(connected = true, backups = listOf(descriptor)))
            override suspend fun stageForRestore(fileId: String): CloudRestoreDownload {
                staged++
                return CloudRestoreDownload("local", descriptor.fileName, keyFile)
            }
            override fun openStagedRestore(localId: String): InputStream = ByteArrayInputStream(byteArrayOf(1))
            override fun releaseStagedRestore(localId: String) { released++ }
        }
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun prepareRestore(input: InputStream, sourceName: String, unlock: BackupUnlock?,
                cloudKeyFile: ByteArray?, progress: (PortabilityProgress) -> Unit): RestorePreview {
                assertTrue(keyFile.contentEquals(cloudKeyFile))
                if (unlock == null) throw PortabilityException(PortabilityErrorCode.SECRET_REQUIRED)
                if (unlock.text() != "ABCDE-FGHIJ") throw PortabilityException(PortabilityErrorCode.WRONG_SECRET)
                return preview(RestoreKeyChange.SAVE)
            }
        }
        val vm = BackupViewModel(portability, settings, demo = false, cloudBackup = cloud)
        vm.prepareCloudRestore(descriptor)
        vm.await { it.secretPrompt != null && !it.cloudBusy }
        vm.submitSecret(BackupUnlock.RecoveryKey("ABCDE-WRONG".toCharArray()))
        vm.await { it.secretPrompt?.wrong == true && !it.busy }
        assertEquals("kept while the secret is asked for", 0, released)
        vm.submitSecret(BackupUnlock.RecoveryKey("ABCDE-FGHIJ".toCharArray()))
        assertEquals(RestoreKeyChange.SAVE, vm.await { it.preview != null }.preview?.keyChange)
        assertEquals(1, staged)
        assertEquals(1, released)
    }

    @Test fun cancelling_the_key_replacement_does_not_restore() = runTest(dispatcher) {
        var challenges = 0
        val cancelled = kotlinx.coroutines.CompletableDeferred<String>()
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun prepareRestore(input: InputStream, sourceName: String,
                progress: (PortabilityProgress) -> Unit) = preview(RestoreKeyChange.REPLACE)
            override suspend fun issueRestoreChallenge(candidateId: String): RestoreChallenge {
                challenges++
                return RestoreChallenge(candidateId, "123456")
            }
            override suspend fun cancelRestore(candidateId: String) { cancelled.complete(candidateId) }
        }
        val vm = BackupViewModel(portability, settings, demo = false)
        vm.prepareRestore("backup.val_backup") { ByteArrayInputStream(byteArrayOf(1)) }
        vm.await { it.preview != null && !it.busy }
        vm.requestChallenge()
        assertTrue(vm.state.value.keyReplacePrompt)
        assertEquals(0, challenges)
        vm.declineKeyReplace()
        assertNull(vm.state.value.preview)
        assertFalse(vm.state.value.keyReplacePrompt)
        assertEquals("candidate", kotlinx.coroutines.withContext(Dispatchers.Default) { withTimeout(5_000) { cancelled.await() } })
        assertEquals(0, challenges)

        vm.prepareRestore("backup.val_backup") { ByteArrayInputStream(byteArrayOf(1)) }
        vm.await { it.preview != null && !it.busy }
        vm.requestChallenge()
        vm.confirmKeyReplace()
        assertEquals("123456", vm.await { it.challenge != null }.challenge?.value)
        assertEquals(1, challenges)
    }

    @Test fun disconnecting_also_signs_out_with_or_without_fetching_first() = runTest(dispatcher) {
        // Written by the jobs and read by the test, which may run on different threads.
        val steps = MutableStateFlow(emptyList<String>())
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = flowOf(CloudBackupRuntimeState(connected = true))
            override suspend fun fetchMissingImages(attachedSinceMs: Long?): Int { steps.update { it + "fetch" }; return 1 }
            override suspend fun disconnect() { steps.update { it + "disconnect" } }
        }
        val auth = object : CloudAuthorization by UnavailableCloudAuthorization {
            override suspend fun disconnect(): Boolean { steps.update { it + "sign out" }; return true }
        }
        val vm = BackupViewModel(UnavailableDataPortability, settings, demo = false, cloudBackup = cloud, authorization = auth)
        // Not busy is also the state before a job starts, so the job's last step is waited for first.
        suspend fun stepsOf(action: () -> Unit): List<String> {
            steps.value = emptyList()
            action()
            steps.awaitInRealTime { "sign out" in it }
            vm.await { !it.cloudBusy }
            return steps.value
        }
        assertEquals(listOf("fetch", "disconnect", "sign out"), stepsOf(vm::fetchThenDisconnect))
        assertEquals(listOf("disconnect", "sign out"), stepsOf(vm::disconnect))
    }

    @Test fun fetching_before_disconnecting_stays_connected_while_pictures_are_left() = runTest(dispatcher) {
        val images = MutableStateFlow(CloudImageStatus(onlyInCloud = 3))
        // The first fetch is stopped after one picture, the second brings the rest.
        val fetches = ArrayDeque(listOf(2, 0))
        var disconnected = 0
        var signedOut = 0
        val cloud = object : CloudBackupService by UnavailableCloudBackupService {
            override val cloudAllowed = true
            override fun observeState() = flowOf(CloudBackupRuntimeState(connected = true))
            override fun observeImages() = images
            override suspend fun fetchMissingImages(attachedSinceMs: Long?): Int {
                val before = images.value.onlyInCloud
                images.value = CloudImageStatus(onlyInCloud = fetches.removeFirst())
                return before - images.value.onlyInCloud
            }
            override suspend fun disconnect() { disconnected++ }
        }
        val auth = object : CloudAuthorization by UnavailableCloudAuthorization {
            override suspend fun disconnect(): Boolean { signedOut++; return true }
        }
        val vm = BackupViewModel(UnavailableDataPortability, settings, demo = false, cloudBackup = cloud, authorization = auth)
        vm.fetchThenDisconnect()
        vm.await { !it.cloudBusy && it.disconnectHeld }
        assertEquals(0, disconnected)
        assertEquals(0, signedOut)
        assertNull(vm.state.value.cloudError)

        vm.fetchThenDisconnect()
        vm.await { !it.cloudBusy && !it.disconnectHeld }
        assertEquals(1, disconnected)
        assertEquals(1, signedOut)
    }

    @Test fun nothing_is_exported_when_the_key_on_this_device_cannot_be_read() = runTest(dispatcher) {
        val portability = object : DataPortability by UnavailableDataPortability {
            override val backupAndRestoreAllowed = true
            override suspend fun createBackup(backupId: String, output: java.io.OutputStream,
                progress: (PortabilityProgress) -> Unit): PortableFileResult =
                throw PortabilityException(PortabilityErrorCode.ENCRYPTION_KEY_UNAVAILABLE)
        }
        val vm = BackupViewModel(portability, settings, demo = false)
        vm.createBackup(vm.backupRequest(), { java.io.ByteArrayOutputStream() })
        assertEquals(PortabilityErrorCode.ENCRYPTION_KEY_UNAVAILABLE,
            vm.await { it.error != null }.error)
        assertNull(vm.state.value.completedFile)
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
