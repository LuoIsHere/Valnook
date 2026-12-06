package dev.valnook.data.cloud

import dev.valnook.domain.cloud.CloudAccessProvider
import dev.valnook.domain.cloud.CloudAccessResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Hands out tokens as [provider] does and remembers, in memory only, which account each one belongs to, so a token
 * Microsoft Graph turns down (401) is swapped for a fresh one of that same account, never of another.
 *
 * A token can run out within a long backup run (the sign-in library hands out a cached one with only minutes left),
 * and Graph now and then turns down one that is still valid. [refresh] asks for a new token once per rejected one;
 * requests that still carry the old token get the new one from [current] without being turned down first.
 *
 * Tokens are never written anywhere, and only the last few are kept.
 */
internal class GraphTokens(private val provider: CloudAccessProvider) : CloudAccessProvider {
    private val lock = Any()
    private val accounts = bounded<String>()
    private val replaced = bounded<String>()
    private val refreshing = Mutex()

    override suspend fun access(accountReference: String): CloudAccessResult =
        provider.access(accountReference).also { remember(it, accountReference) }

    override suspend fun freshAccess(accountReference: String): CloudAccessResult =
        provider.freshAccess(accountReference).also { remember(it, accountReference) }

    /** The token to send in place of [token]: the fresh one that replaced it, or [token] itself. */
    fun current(token: String): String = synchronized(lock) {
        var at = token
        repeat(MAX_KEPT) { at = replaced[at] ?: return at }
        at
    }

    /**
     * A fresh token for the account [rejected] was handed out for. Null when it was not handed out here or no fresh one
     * can be had: signed out, another account signed in since, or the sign-in service out of reach.
     */
    suspend fun refresh(rejected: String): String? = refreshing.withLock {
        // Several requests turned down with the same token ask for one fresh token, not one each.
        synchronized(lock) { replaced[rejected] }?.let { return@withLock current(it) }
        val account = synchronized(lock) { accounts[rejected] } ?: return@withLock null
        val fresh = provider.freshAccess(account)
        if (fresh !is CloudAccessResult.Granted) return@withLock null
        synchronized(lock) {
            accounts[fresh.accessToken] = account
            if (fresh.accessToken != rejected) replaced[rejected] = fresh.accessToken
        }
        fresh.accessToken
    }

    private fun remember(result: CloudAccessResult, account: String) {
        if (result is CloudAccessResult.Granted) synchronized(lock) { accounts[result.accessToken] = account }
    }

    private companion object {
        const val MAX_KEPT = 8

        fun <V> bounded(): MutableMap<String, V> = object : LinkedHashMap<String, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?) = size > MAX_KEPT
        }
    }
}
