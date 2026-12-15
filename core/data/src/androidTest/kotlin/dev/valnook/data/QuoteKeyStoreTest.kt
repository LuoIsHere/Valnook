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

    @Test
    fun a_damaged_record_counts_as_no_key_and_is_removed() {
        val store = EncryptedQuoteKeyStore(context)
        store.write(QuoteProviderId.EODHD, EODHD_KEY)
        store.write(QuoteProviderId.FINNHUB, FINNHUB_KEY)
        val record = File(directory, "eodhd.bin")
        val bytes = record.readBytes()
        bytes[bytes.size - 1] = (bytes.last() + 1).toByte()
        record.writeBytes(bytes)
        assertNull(store.read(QuoteProviderId.EODHD))
        assertEquals(setOf(QuoteProviderId.FINNHUB), store.saved.value)
        assertFalse(record.exists())
        assertEquals(FINNHUB_KEY, store.read(QuoteProviderId.FINNHUB))
    }

    @Test
    fun a_new_key_can_be_saved_after_the_encryption_key_is_gone() {
        val store = EncryptedQuoteKeyStore(context)
        store.write(QuoteProviderId.EODHD, EODHD_KEY)
        store.write(QuoteProviderId.FINNHUB, FINNHUB_KEY)
        // As after a lock screen reset on some devices.
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("valnook_quote_keys_v1") }
        // Saving one takes the place of both, as neither can be read again.
        store.write(QuoteProviderId.FINNHUB, "replacement0key")
        assertEquals(setOf(QuoteProviderId.FINNHUB), store.saved.value)
        assertEquals("replacement0key", EncryptedQuoteKeyStore(context).read(QuoteProviderId.FINNHUB))
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry("valnook_quote_keys_v1") }
        assertNull(store.read(QuoteProviderId.FINNHUB))
        assertEquals(emptySet<QuoteProviderId>(), store.saved.value)
    }

    private companion object {
        // Made up.
        const val EODHD_KEY = "synthetic0eodhd0key.12345678"
        const val FINNHUB_KEY = "synthetic0finnhub0key0abcdefghijklmnop"
    }
}
