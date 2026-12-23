package dev.valnook.app.di

import dev.valnook.domain.cloud.CloudAuthorizationGrant
import dev.valnook.domain.cloud.CloudBackupError
import dev.valnook.domain.cloud.CloudBackupException
import dev.valnook.domain.cloud.CloudBackupRuntimeState
import dev.valnook.domain.cloud.CloudBackupService
import dev.valnook.domain.cloud.CloudImageStatus
import dev.valnook.domain.cloud.CloudRestoreDownload
import dev.valnook.domain.encryption.BackupEncryptionService
import dev.valnook.domain.encryption.BackupUnlock
import dev.valnook.domain.encryption.CardBackRecovery
import dev.valnook.domain.encryption.EncryptionError
import dev.valnook.domain.encryption.EncryptionException
import dev.valnook.domain.encryption.OpenedCardBacks
import dev.valnook.domain.encryption.SensitiveSync
import dev.valnook.domain.fx.FxRateSync
import dev.valnook.domain.fx.FxSyncStatus
import dev.valnook.domain.fx.FxSyncTrigger
import dev.valnook.domain.model.AppSettings
import dev.valnook.domain.model.OperationResult
import dev.valnook.domain.model.WalletFaceStyle
import dev.valnook.domain.model.WalletImage
import dev.valnook.domain.repository.AccountGroupWriter
import dev.valnook.domain.repository.CommandSource
import dev.valnook.domain.repository.FinancialCommand
import dev.valnook.domain.repository.FinancialCommands
import dev.valnook.domain.repository.SettingsChange
import dev.valnook.domain.repository.SettingsWriter
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateRepository
import dev.valnook.domain.repository.WalletRepository
import dev.valnook.fx.FxSyncEngine
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.flow.flowOf

/**
 * What the session wrappers in this file need from [AppSessionManager]: its single write lock, and its checks that a
 * call still belongs to the current session and that the phone, not the web admin, owns writes.
 */
internal interface SessionGate {
    /** Runs [block] holding the write lock; not reentrant. */
    suspend fun <T> locked(block: suspend () -> T): T

    /** False while the web admin owns writes. */
    val mobileOwnsWrites: Boolean

    /** Throws once [sessionId] is no longer the current session. */
    fun requireCurrent(sessionId: String)

    /** Throws while the web admin owns writes or once [sessionId] is no longer current. */
    fun requireMobileWrite(sessionId: String)

    /** [block] under the write lock, after [requireMobileWrite]. */
    suspend fun <T> mobileWrite(sessionId: String, block: suspend () -> T): T = locked {
        requireMobileWrite(sessionId)
        block()
    }
}

/** The OneDrive backup, for the real data only and refused while the web admin holds the data or after a switch. */
internal class SessionCloudBackup(
    private val sessionId: String,
    private val mode: DataMode,
    private val delegate: CloudBackupService,
    private val gate: SessionGate,
) : CloudBackupService {
    override val cloudAllowed: Boolean = mode == DataMode.REAL
    override fun observeState() = if (mode == DataMode.REAL) delegate.observeState()
        else flowOf(CloudBackupRuntimeState())
    private fun check() {
        if (!gate.mobileOwnsWrites) throw CloudBackupException(CloudBackupError.WEB_ADMIN_ACTIVE)
        gate.requireCurrent(sessionId)
        if (mode != DataMode.REAL) throw CloudBackupException(CloudBackupError.DEMO_RESTRICTED)
    }
    override suspend fun connect(grant: CloudAuthorizationGrant) { check(); delegate.connect(grant) }
    override suspend fun disconnect() { check(); delegate.disconnect() }
    override suspend fun manualBackup() { check(); delegate.manualBackup() }
    override suspend fun refresh() { check(); delegate.refresh() }
    override suspend fun setAutomatic(enabled: Boolean) { check(); delegate.setAutomatic(enabled) }
    override suspend fun setIntervalHours(hours: Int) { check(); delegate.setIntervalHours(hours) }
    override suspend fun resumeAfterRestore() { check(); delegate.resumeAfterRestore() }
    override suspend fun reconcileSchedule() { check(); delegate.reconcileSchedule() }
    override suspend fun downloadOriginal(fileId: String, output: OutputStream) { check(); delegate.downloadOriginal(fileId, output) }
    override suspend fun stageForRestore(fileId: String): CloudRestoreDownload {
        check(); return delegate.stageForRestore(fileId)
    }
    override fun openStagedRestore(localId: String): InputStream { check(); return delegate.openStagedRestore(localId) }
    override fun releaseStagedRestore(localId: String) { delegate.releaseStagedRestore(localId) }
    override suspend fun consumeBanner(eventId: String) { check(); delegate.consumeBanner(eventId) }
    override fun observeImages() = if (mode == DataMode.REAL) delegate.observeImages()
        else flowOf(CloudImageStatus())
    override suspend fun fetchImages(keys: Collection<String>): Int { check(); return delegate.fetchImages(keys) }
    override suspend fun fetchMissingImages(attachedSinceMs: Long?): Int { check(); return delegate.fetchMissingImages(attachedSinceMs) }
    override fun stopImageTransfer() = delegate.stopImageTransfer()
    override fun acknowledgeImageNotice() { if (mode == DataMode.REAL) delegate.acknowledgeImageNotice() }
    override suspend fun refreshImages() { check(); delegate.refreshImages() }
}

/**
 * The real data's card back recovery, refused while the web admin holds the data or after a session switch.
 * Writing the backs back and clearing them wait for the other writes; opening the copies writes nothing.
 */
internal class SessionCardBacks(
    private val sessionId: String,
    private val delegate: CardBackRecovery,
    private val gate: SessionGate,
) : CardBackRecovery {
    override suspend fun status() = delegate.status()
    override suspend fun open(secret: BackupUnlock): OpenedCardBacks {
        try {
            gate.requireMobileWrite(sessionId)
        } catch (error: Exception) {
            when (secret) {
                is BackupUnlock.Passphrase -> secret.chars.fill('\u0000')
                is BackupUnlock.RecoveryKey -> secret.chars.fill('\u0000')
            }
            throw error
        }
        val opened = delegate.open(secret)
        return object : OpenedCardBacks {
            override val count get() = opened.count
            override val remaining get() = opened.remaining
            override suspend fun restore() = gate.mobileWrite(sessionId) { opened.restore() }
        }
    }
    override suspend fun clearLost() = gate.mobileWrite(sessionId) { delegate.clearLost() }
}

/** The real data's backup encryption, refused while the web admin holds the data or after a session switch. */
internal class SessionBackupEncryption(
    private val sessionId: String,
    private val delegate: BackupEncryptionService,
    private val gate: SessionGate,
) : BackupEncryptionService {
    override val available: Boolean = true
    override fun observeState() = delegate.observeState()
    override fun checkPassphrase(passphrase: CharArray) = delegate.checkPassphrase(passphrase)
    override fun observeRecoveryKeyUnconfirmed() = delegate.observeRecoveryKeyUnconfirmed()
    override suspend fun confirmRecoveryKeySaved() = delegate.confirmRecoveryKeySaved()
    override fun observeChangeDropped() = delegate.observeChangeDropped()
    override suspend fun dismissChangeDropped() = delegate.dismissChangeDropped()
    override fun observeSensitiveSync() = delegate.observeSensitiveSync()
    override suspend fun setSensitiveSync(sync: SensitiveSync) = checked { delegate.setSensitiveSync(sync) }
    private fun check() {
        if (!gate.mobileOwnsWrites) throw EncryptionException(EncryptionError.WEB_ADMIN_ACTIVE)
        gate.requireCurrent(sessionId)
    }
    /** Clears [secrets] when the call is refused before reaching the service. */
    private inline fun <T> checked(vararg secrets: CharArray, block: () -> T): T {
        try {
            check()
        } catch (error: Exception) {
            secrets.forEach { it.fill('\u0000') }
            throw error
        }
        return block()
    }
    private fun BackupUnlock.chars() = when (this) {
        is BackupUnlock.Passphrase -> chars
        is BackupUnlock.RecoveryKey -> chars
    }
    override suspend fun setupMode() = checked { delegate.setupMode() }
    override suspend fun enable(passphrase: CharArray, replaceDisabled: Boolean) =
        checked(passphrase) { delegate.enable(passphrase, replaceDisabled) }
    override suspend fun reenable(secret: BackupUnlock) = checked(secret.chars()) { delegate.reenable(secret) }
    override suspend fun changePassphrase(old: CharArray, new: CharArray) =
        checked(old, new) { delegate.changePassphrase(old, new) }
    override suspend fun resetPassphrase(recoveryKey: CharArray, new: CharArray) =
        checked(recoveryKey, new) { delegate.resetPassphrase(recoveryKey, new) }
    override suspend fun regenerateRecoveryKey(passphrase: CharArray) =
        checked(passphrase) { delegate.regenerateRecoveryKey(passphrase) }
    override suspend fun disable(passphrase: CharArray) = checked(passphrase) { delegate.disable(passphrase) }
    override suspend fun keepEncrypting(passphrase: CharArray) =
        checked(passphrase) { delegate.keepEncrypting(passphrase) }
    override suspend fun disableHere(passphrase: CharArray) = checked(passphrase) { delegate.disableHere(passphrase) }
    override suspend fun rotateRootKey(passphrase: CharArray, newPassphrase: CharArray) =
        checked(passphrase, newPassphrase) { delegate.rotateRootKey(passphrase, newPassphrase) }
    override suspend fun unlock(secret: BackupUnlock) = checked(secret.chars()) { delegate.unlock(secret) }
    override suspend fun confirmDisabled(secret: BackupUnlock) =
        checked(secret.chars()) { delegate.confirmDisabled(secret) }
    override suspend fun acceptDisabledUnchecked() = checked { delegate.acceptDisabledUnchecked() }
    override suspend fun reuploadKeyFile() = checked { delegate.reuploadKeyFile() }
    override suspend fun resumePending() = delegate.resumePending()
}

/** Ledger writes, one at a time and only from the phone in the current session. Cancelling a preview is always allowed. */
internal class SessionCommands(
    private val sessionId: String,
    private val delegate: FinancialCommands,
    private val gate: SessionGate,
    private val onRecurringChanged: () -> Unit = {},
) : FinancialCommands {
    override suspend fun previewAccountDeletion(accountId: Long, balanceAccountId: Long?) =
        gate.mobileWrite(sessionId) { delegate.previewAccountDeletion(accountId, balanceAccountId) }
    override suspend fun cancelAccountDeletion(ticket: String) = gate.locked { delegate.cancelAccountDeletion(ticket) }
    override suspend fun previewInstrumentDeletion(instrumentId: Long) =
        gate.mobileWrite(sessionId) { delegate.previewInstrumentDeletion(instrumentId) }
    override suspend fun cancelInstrumentDeletion(ticket: String) = gate.locked { delegate.cancelInstrumentDeletion(ticket) }
    override suspend fun execute(command: FinancialCommand): OperationResult =
        gate.mobileWrite(sessionId) { delegate.execute(command) }.also {
            if (command is dev.valnook.domain.repository.RecurringBillCommand) onRecurringChanged()
        }
    override suspend fun execute(command: FinancialCommand, source: CommandSource): OperationResult = execute(command)
    override suspend fun operationResult(operationId: String): OperationResult? =
        gate.mobileWrite(sessionId) { delegate.operationResult(operationId) }
}

/** Settings writes; a new base currency asks the real data's exchange rates to start over. */
internal class SessionSettingsWriter(
    private val sessionId: String,
    private val mode: DataMode,
    private val source: DatabaseGraph,
    private val fxEngine: FxSyncEngine,
    private val gate: SessionGate,
    private val onLedgerZoneChanged: () -> Unit = {},
) : SettingsWriter {
    override suspend fun applyChange(change: SettingsChange): AppSettings {
        var baseChanged = false
        var zoneChanged = false
        val result = gate.mobileWrite(sessionId) {
            val previous = source.database.fx().baseCurrency()
            source.settingsWriter.applyChange(change).also { saved ->
                baseChanged = saved.baseCurrency?.code != previous
                if (change is dev.valnook.domain.repository.SaveLedgerTimeZone) {
                    val newZone = dev.valnook.data.time.resolveZoneId(saved.ledgerTimeZone).first
                    dev.valnook.data.quote.CloseDates.align(source.database, newZone, source.clock.millis())
                    source.ledgerZone.update(newZone)
                    zoneChanged = true
                }
            }
        }
        // A new base starts its history over; the sync itself checks whether automatic rates are on.
        if (baseChanged && mode == DataMode.REAL) fxEngine.request(FxSyncTrigger.BASE_CHANGED)
        if (zoneChanged) onLedgerZoneChanged()
        return result
    }
}

/** Automatic exchange rates, for the real data only: the demo never goes online and its switch stays off. */
internal class SessionFxSync(
    private val sessionId: String,
    mode: DataMode,
    private val fxEngine: FxSyncEngine,
    private val gate: SessionGate,
) : FxRateSync {
    private val real = mode == DataMode.REAL
    override fun observeStatus() = if (real) fxEngine.observeStatus() else flowOf(FxSyncStatus())
    override fun observeNotice() = if (real) fxEngine.observeNotice() else flowOf(null)
    override suspend fun consumeNotice(id: String) { if (real) fxEngine.consumeNotice(id) }
    override suspend fun refreshNow() {
        if (!real) return
        gate.mobileWrite(sessionId) {}
        fxEngine.sync(FxSyncTrigger.MANUAL)
    }
    override suspend fun setAutoEnabled(on: Boolean) {
        if (!real) return
        fxEngine.setAutoEnabled(on) { block -> gate.mobileWrite(sessionId) { block() } }
    }
    override suspend fun dismissNotice() {
        if (!real) return
        fxEngine.dismissNotice { block -> gate.mobileWrite(sessionId) { block() } }
    }
}

/** Wallet card writes from the phone in the current session; deleting a card also drops private copies left behind. */
internal class SessionWallet(
    private val sessionId: String,
    private val delegate: WalletRepository,
    private val cleanup: suspend () -> Unit,
    private val gate: SessionGate,
) : WalletRepository {
    override fun observeCards() = delegate.observeCards()
    override suspend fun image(key: String) = delegate.image(key)
    override suspend fun save(id: Long?, expectedRevision: Long?, name: String, cashAccountId: Long?, imageKey: String?,
        image: WalletImage?, faceStyle: WalletFaceStyle?, accountId: Long?) =
        gate.mobileWrite(sessionId) {
            delegate.save(id, expectedRevision, name, cashAccountId, imageKey, image, faceStyle, accountId)
        }
    override suspend fun delete(id: Long, expectedRevision: Long) = gate.mobileWrite(sessionId) {
        delegate.delete(id, expectedRevision)
        runCatching { cleanup() }
        Unit
    }
    override suspend fun reorder(expected: List<Long>, ordered: List<Long>) =
        gate.mobileWrite(sessionId) { delegate.reorder(expected, ordered) }
    override fun observeFaces() = delegate.observeFaces()
    override suspend fun addFace(label: String, image: WalletImage) =
        gate.mobileWrite(sessionId) { delegate.addFace(label, image) }
    override suspend fun deleteFace(key: String) = gate.mobileWrite(sessionId) { delegate.deleteFace(key) }
}

/** Wallet card private details; even reading them waits for other writes and needs the current session. */
internal class SessionWalletPrivate(
    private val sessionId: String,
    private val delegate: WalletPrivateRepository,
    private val gate: SessionGate,
) : WalletPrivateRepository {
    override suspend fun read(cardId: Long) = gate.mobileWrite(sessionId) { delegate.read(cardId) }
    override suspend fun save(cardId: Long, content: WalletPrivateContent) =
        gate.mobileWrite(sessionId) { delegate.save(cardId, content) }
    override suspend fun warningDismissed() = gate.mobileWrite(sessionId) { delegate.warningDismissed() }
    override suspend fun dismissWarning() = gate.mobileWrite(sessionId) { delegate.dismissWarning() }
    override suspend fun addCardBackTipDismissed() = gate.mobileWrite(sessionId) { delegate.addCardBackTipDismissed() }
    override suspend fun dismissAddCardBackTip() = gate.mobileWrite(sessionId) { delegate.dismissAddCardBackTip() }
    override suspend fun hasScreenLock() = delegate.hasScreenLock()
}

/** Account group writes from the phone in the current session. */
internal class SessionAccountGroupWriter(
    private val sessionId: String,
    private val delegate: AccountGroupWriter,
    private val gate: SessionGate,
) : AccountGroupWriter {
    private suspend fun <T> mobile(block: suspend AccountGroupWriter.() -> T): T =
        gate.mobileWrite(sessionId) { delegate.block() }
    override suspend fun create(name: String) = mobile { create(name) }
    override suspend fun rename(groupId: Long, name: String) = mobile { rename(groupId, name) }
    override suspend fun delete(groupId: Long) = mobile { delete(groupId) }
    override suspend fun reorderGroups(orderedIds: List<Long>) = mobile { reorderGroups(orderedIds) }
    override suspend fun moveAccounts(groupId: Long, accountIds: List<Long>) = mobile { moveAccounts(groupId, accountIds) }
    override suspend fun reorderAccounts(groupId: Long, orderedIds: List<Long>) = mobile { reorderAccounts(groupId, orderedIds) }
    override suspend fun setCollapsed(groupId: Long, collapsed: Boolean) = mobile { setCollapsed(groupId, collapsed) }
}
