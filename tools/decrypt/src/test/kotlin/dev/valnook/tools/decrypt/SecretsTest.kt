package dev.valnook.tools.decrypt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SecretsTest {
    private fun prompt(typed: String?): Pair<SecretPrompt, () -> CharArray?> {
        var given: CharArray? = null
        val prompt = SecretPrompt({ typed?.toCharArray().also { given = it } }, recovery = false)
        return prompt to { given }
    }

    private fun assertUsage(block: () -> Unit) {
        try {
            block()
            fail("Expected a usage error")
        } catch (stop: Stop) {
            assertEquals(Exit.USAGE, stop.exit)
        }
    }

    @Test
    fun a_passphrase_is_taken_as_typed_with_its_edge_spaces() {
        assertEquals(" Fixture pass, v1! ", String(prompt(" Fixture pass, v1! ").first.passphrase()))
        assertEquals(128, prompt("a".repeat(128)).first.passphrase().size)
    }

    @Test
    fun passphrases_that_cannot_be_valnook_ones_are_refused_and_cleared() {
        assertUsage { prompt(null).first.passphrase() }
        assertUsage { prompt("").first.passphrase() }
        assertUsage { prompt("a".repeat(129)).first.passphrase() }
        val (nonAscii, given) = prompt("pass\u00e9word")
        assertUsage { nonAscii.passphrase() }
        assertTrue(given()!!.all { it == '\u0000' })
    }

    @Test
    fun a_recovery_key_is_read_as_in_the_app_and_cleared() {
        var given: CharArray? = null
        val typed = "1xgbq j55wn-ymvj9 qj6t4 83h9e r3r60 qc403 75v9g qgvt2 3wwgf az1ar"
        val prompt = SecretPrompt({ typed.toCharArray().also { given = it } }, recovery = true)
        assertNotNull(prompt.recoveryKey())
        assertTrue(given!!.all { it == '\u0000' })
        assertUsage { SecretPrompt({ "1XGBQ-J55WN".toCharArray() }, recovery = true).recoveryKey() }
        assertUsage { SecretPrompt({ null }, recovery = true).recoveryKey() }
    }

    @Test
    fun piped_input_gives_one_line_without_its_end() {
        assertArrayEquals("abc".toCharArray(), ConsoleSecrets.readLine("abc\r\nnext".byteInputStream()))
        assertArrayEquals(CharArray(0), ConsoleSecrets.readLine("\n".byteInputStream()))
        assertArrayEquals("x".repeat(200).toCharArray(), ConsoleSecrets.readLine("x".repeat(200).byteInputStream()))
        assertNull(ConsoleSecrets.readLine("".byteInputStream()))
    }

    @Test
    fun a_byte_order_mark_before_piped_input_is_left_out() {
        assertArrayEquals("abc".toCharArray(), ConsoleSecrets.readLine("\uFEFFabc\r\n".byteInputStream()))
        assertNull(ConsoleSecrets.readLine("\uFEFF".byteInputStream()))
        // Only at the start: anywhere else it is a character the passphrase check refuses.
        assertArrayEquals("a\uFEFFb".toCharArray(), ConsoleSecrets.readLine("a\uFEFFb\n".byteInputStream()))
    }
}
