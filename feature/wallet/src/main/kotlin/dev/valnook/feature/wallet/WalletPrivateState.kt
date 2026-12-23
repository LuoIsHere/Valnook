package dev.valnook.feature.wallet

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.runtime.*
import dev.valnook.domain.model.DomainException
import dev.valnook.domain.model.ErrorCode
import dev.valnook.domain.repository.WalletAuthentication
import dev.valnook.domain.repository.WalletAuthenticator
import dev.valnook.domain.repository.WalletPrivateContent
import dev.valnook.domain.repository.WalletPrivateException
import dev.valnook.domain.repository.WalletPrivateProblem
import dev.valnook.domain.repository.WalletPrivateRepository
import kotlinx.coroutines.*

/** Why a read or save of the private details failed, as the error dialog explains it. */
internal enum class WalletPrivateNotice {
    /** Any failure that may pass if tried again. */
    UNAVAILABLE,
    /** The user could not be confirmed: the prompt failed, or the device still refused afterwards. */
    NOT_CONFIRMED,
    NO_SCREEN_LOCK,
    KEY_INVALIDATED,
    /** Saved elsewhere since they were read: the edit was not saved and the card turned back to its front. */
    CHANGED_ELSEWHERE,
}

/** Ephemeral only: never put these values into saved state, logging or the overview cache. */
@Stable
internal class WalletPrivateState(private val cardId: Long?, private val repository: WalletPrivateRepository?,
    private val scope: CoroutineScope, private val authenticator: WalletAuthenticator? = null,
    /** System animations are off: the card turns over at once and the header opens at once. */
    val reduced: Boolean = false) {
    val angle = Animatable(0f)
    var content by mutableStateOf<WalletPrivateContent?>(null); private set
    var draft by mutableStateOf<WalletPrivateContent?>(null)
    var warning by mutableStateOf(false); private set
    var loading by mutableStateOf(false); private set
    var saving by mutableStateOf(false); private set
    var notice by mutableStateOf<WalletPrivateNotice?>(null)
    var discard by mutableStateOf(false)
    var desiredBack by mutableStateOf(false); private set
    /** The card turned over without a screen lock: its back says so instead of showing the details. */
    var needsScreenLock by mutableStateOf(false); private set
    var copyNotice by mutableStateOf<Boolean?>(null); private set
    var lastCopySucceeded by mutableStateOf(true); private set
    private var copyNoticeJob: Job? = null
    // Status only, never retain clipboard values in feedback or saved state.
    // 提示仅保存成功/失败状态，不得包含复制内容，也不得写入页面恢复状态或日志。
    fun reportCopy(success: Boolean) {
        clearCopyNotice(); lastCopySucceeded = success; copyNotice = success
        copyNoticeJob = scope.launch { delay(2200); copyNotice = null }
    }
    private fun clearCopyNotice() { copyNoticeJob?.cancel(); copyNotice = null }
    var expand: suspend () -> Unit = {}
    private var job: Job? = null
    private var ticket = 0
    val available get() = cardId != null && repository != null
    val sensitive get() = content != null || draft != null || angle.value > 0f
    val editing get() = draft != null || warning

    fun flip() {
        if (!available || saving || editing) return
        clearCopyNotice()
        desiredBack = !desiredBack
        val generation = ++ticket
        job?.cancel()
        job = scope.launch {
            try {
                if (desiredBack && content == null && !needsScreenLock) {
                    loading = true
                    var locked = false
                    val value = try {
                        readConfirmed()
                    } catch (failure: WalletPrivateException) {
                        if (failure.problem != WalletPrivateProblem.NO_SCREEN_LOCK) throw failure
                        locked = true
                        null
                    }
                    if (generation != ticket) return@launch
                    when {
                        // The card still turns over, so the details do not look lost: its back asks for a lock.
                        locked -> needsScreenLock = true
                        // The prompt was closed: the card stays on its front, with nothing to report.
                        value == null -> { desiredBack = false; return@launch }
                        else -> content = value
                    }
                }
                loading = false
                expand()
                turn(if (desiredBack) 180f else 0f, WalletMotion.flip())
                if (!desiredBack) { content = null; needsScreenLock = false }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (generation == ticket) { notice = noticeFor(failure); desiredBack = false }
            }
            finally { if (generation == ticket) loading = false }
        }
    }

    /**
     * Runs [action]; when the device first wants the user confirmed, asks once and runs it again. Null when the user
     * closed the prompt. A prompt that could not be completed throws, like a second refusal does.
     */
    private suspend fun <T> confirmed(action: suspend () -> T): T? {
        try {
            return action()
        } catch (failure: WalletPrivateException) {
            if (failure.problem != WalletPrivateProblem.AUTHENTICATION_REQUIRED) throw failure
        }
        return if (ask()) action() else null
    }

    /**
     * Reads the back to turn it over. Saved details show only once the user is confirmed for this turn: the key may
     * still open from an earlier confirmation or from unlocking the phone, and that window is not a reason to skip the
     * prompt. An empty back has nothing to protect and asks nothing; neither does a state without an authenticator,
     * whose key is not bound to the user. Null when the user closed the prompt.
     */
    private suspend fun readConfirmed(): WalletPrivateContent? {
        val read = suspend { repository!!.read(cardId!!) }
        val value = try {
            read()
        } catch (failure: WalletPrivateException) {
            if (failure.problem != WalletPrivateProblem.AUTHENTICATION_REQUIRED) throw failure
            // The prompt the key asked for is the one for this turn.
            return if (ask()) read() else null
        }
        if (value.revision == 0L || authenticator == null) return value
        return if (ask()) value else null
    }

    /** Shows the prompt: true when confirmed, false when closed; any other answer throws as a refusal would. */
    private suspend fun ask(): Boolean = when (authenticator?.authenticate()) {
        WalletAuthentication.CONFIRMED -> true
        WalletAuthentication.CANCELLED -> false
        WalletAuthentication.NO_SCREEN_LOCK -> throw WalletPrivateException(WalletPrivateProblem.NO_SCREEN_LOCK)
        WalletAuthentication.FAILED, null -> throw WalletPrivateException(WalletPrivateProblem.AUTHENTICATION_REQUIRED)
    }

    private fun noticeFor(failure: Exception): WalletPrivateNotice = noticeForWalletPrivate(failure)

    private suspend fun turn(target: Float, spec: AnimationSpec<Float>) {
        if (reduced) angle.snapTo(target) else angle.animateTo(target, spec)
    }

    suspend fun front() {
        clearCopyNotice()
        ++ticket; job?.cancelAndJoin(); loading = false; desiredBack = false
        // Not just above 0: a turn cut short while it swung past the front leaves the card a few degrees below it.
        if(angle.value!=0f) turn(0f, WalletMotion.faceFront())
        content = null; needsScreenLock = false
    }

    fun edit() {
        if (content == null || saving || loading || angle.isRunning) return
        clearCopyNotice()
        val generation = ticket
        job = scope.launch {
            try {
                val dismissed = repository!!.warningDismissed()
                if (generation == ticket) { if (dismissed) draft = content else warning = true }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (generation == ticket) notice = noticeFor(failure) }
        }
    }
    fun confirmWarning(dismissForever: Boolean) {
        val generation = ticket
        job = scope.launch {
            try {
                if (dismissForever) repository!!.dismissWarning()
                if (generation == ticket) { warning = false; draft = content }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (generation == ticket) notice = noticeFor(failure) }
        }
    }
    fun cancelWarning() {
        // Invalidate even non-cancellable storage completions: a dismissed notice must not reopen private UI.
        // 取消提示也必须撤销异步结果，避免已开始的本地写入完成后重新打开私密编辑界面。
        ++ticket; job?.cancel(); warning = false
    }
    fun cancelEdit() { if (!saving) { if (draft != content) discard = true else draft = null } }
    fun updateDraft(value: WalletPrivateContent) {
        // A delayed IME/palette callback must not recreate a closed or already-saving private draft.
        // 输入法或配色控件的迟到回调不得重新创建已关闭/正在保存的私密草稿。
        if (!saving && draft != null) draft = value
    }
    fun discardEdit() { draft = null; discard = false }
    fun save() {
        val value = draft ?: return
        if (saving) return
        val generation = ticket
        saving = true
        job = scope.launch {
            try {
                // A closed prompt leaves the draft open to save again.
                val saved = confirmed { repository!!.save(cardId!!, value) } ?: return@launch
                if (generation == ticket) { content = saved; draft = null; notice = null }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (generation != ticket) return@launch
                val reason = noticeFor(failure)
                notice = reason
                // What is on the back is out of date, and saving this draft again would only fail again: close
                // it and turn to the front, so the next turn over reads the details anew.
                if (reason == WalletPrivateNotice.CHANGED_ELSEWHERE) {
                    draft = null; desiredBack = false
                    turn(0f, WalletMotion.faceFront())
                    content = null
                }
            }
            finally { if (generation == ticket) saving = false }
        }
    }
    fun conceal() {
        clearCopyNotice()
        ++ticket; job?.cancel(); content = null; draft = null; warning = false; discard = false
        loading = false; saving = false; notice = null; desiredBack = false; needsScreenLock = false
        scope.launch(start = CoroutineStart.UNDISPATCHED) { angle.snapTo(0f) }
    }
}

/** Maps a private-details failure to its user-facing notice. */
internal fun noticeForWalletPrivate(failure: Throwable): WalletPrivateNotice = when {
    failure is DomainException && failure.code == ErrorCode.STALE_RECORD -> WalletPrivateNotice.CHANGED_ELSEWHERE
    failure !is WalletPrivateException -> WalletPrivateNotice.UNAVAILABLE
    else -> when (failure.problem) {
        WalletPrivateProblem.AUTHENTICATION_REQUIRED -> WalletPrivateNotice.NOT_CONFIRMED
        WalletPrivateProblem.NO_SCREEN_LOCK -> WalletPrivateNotice.NO_SCREEN_LOCK
        WalletPrivateProblem.KEY_INVALIDATED -> WalletPrivateNotice.KEY_INVALIDATED
    }
}
