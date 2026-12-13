package dev.valnook.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.valnook.data.quote.EncryptedQuoteKeyStore
import dev.valnook.domain.quote.QuoteProviderId
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuoteKeyStoreTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val directory = File(context.noBackupFilesDir, "quote_private")

    @Before
    fun prepare() {
        EncryptedQuoteKeyStore(context).destroy()
    }

    @After
    fun cleanUp() {
        EncryptedQuoteKeyStore(context).destroy()
    }

    @Test
    fun keys_are_kept_encrypted_per_service_and_survive_a_new_instance() {
        val store = EncryptedQuoteKeyStore(context)
        assertEquals(emptySet<QuoteProviderId>(), store.saved.value)
        store.write(QuoteProviderId.EODHD, EODHD_KEY)
        store.write(QuoteProviderId.FINNHUB, FINNHUB_KEY)
        assertEquals(setOf(QuoteProviderId.EODHD, QuoteProviderId.FINNHUB), store.saved.value)

        val reopened = EncryptedQuoteKeyStore(context)
        assertEquals(setOf(QuoteProviderId.EODHD, QuoteProviderId.FINNHUB), reopened.saved.value)
        assertEquals(EODHD_KEY, reopened.read(QuoteProviderId.EODHD))
        assertEquals(FINNHUB_KEY, reopened.read(QuoteProviderId.FINNHUB))
        // What is on disk never holds a key in clear.
        directory.walkTopDown().filter { it.isFile }.forEach { file ->
            val text = file.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(file.name, text.contains(EODHD_KEY) || text.contains(FINNHUB_KEY))
        }

        reopened.clear(QuoteProviderId.EODHD)
        assertEquals(setOf(QuoteProviderId.FINNHUB), reopened.saved.value)
        assertNull(EncryptedQuoteKeyStore(context).read(QuoteProviderId.EODHD))
        assertEquals(FINNHUB_KEY, EncryptedQuoteKeyStore(context).read(QuoteProviderId.FINNHUB))
    }

    @Test
    fun destroying_removes_both_keys_and_a_new_key_can_be_saved_after() {
        val store = EncryptedQuoteKeyStore(context)
        store.write(QuoteProviderId.EODHD, EODHD_KEY)
        store.write(QuoteProviderId.FINNHUB, FINNHUB_KEY)
        store.destroy()
        assertEquals(emptySet<QuoteProviderId>(), store.saved.value)
        val reopened = EncryptedQuoteKeyStore(context)
        assertEquals(emptySet<QuoteProviderId>(), reopened.saved.value)
        assertNull(reopened.read(QuoteProviderId.EODHD))
        assertNull(reopened.read(QuoteProviderId.FINNHUB))

        reopened.write(QuoteProviderId.FINNHUB, "replacement0key")
        assertEquals("replacement0key", EncryptedQuoteKeyStore(context).read(QuoteProviderId.FINNHUB))
    }

    private companion object {
        // Made up.
        const val EODHD_KEY = "synthetic0eodhd0key.12345678"
        const val FINNHUB_KEY = "synthetic0finnhub0key0abcdefghijklmnop"
    }
}
