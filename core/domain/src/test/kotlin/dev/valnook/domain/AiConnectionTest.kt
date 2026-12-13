package dev.valnook.domain

import dev.valnook.domain.ai.AiAccountChoice
import dev.valnook.domain.ai.AiCheck
import dev.valnook.domain.ai.AiCheckItem
import dev.valnook.domain.ai.AiCheckReport
import dev.valnook.domain.ai.AiCheckState
import dev.valnook.domain.ai.AiCleartext
import dev.valnook.domain.ai.AiConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiConnectionTest {
    @Test fun a_pasted_address_is_trimmed_to_the_base() {
        assertEquals("https://api.example.test", AiConnection.normalizeBaseUrl(" https://api.example.test/ "))
        assertEquals("https://api.example.test/v1", AiConnection.normalizeBaseUrl("https://api.example.test/v1/chat/completions"))
        assertEquals("http://192.0.2.10:11434/v1", AiConnection.normalizeBaseUrl("http://192.0.2.10:11434/v1/chat/completions/"))
    }

    @Test fun only_plain_http_or_https_addresses_are_valid() {
        assertTrue(AiConnection.validBaseUrl("https://api.example.test"))
        assertTrue(AiConnection.validBaseUrl("http://localhost:8080/v1"))
        assertFalse(AiConnection.validBaseUrl(""))
        assertFalse(AiConnection.validBaseUrl("ftp://api.example.test"))
        assertFalse(AiConnection.validBaseUrl("https://user:pass@api.example.test"))
        assertFalse(AiConnection.validBaseUrl("https://api.example.test/?key=1"))
        assertFalse(AiConnection.validBaseUrl("https://api.example.test/#x"))
        assertFalse(AiConnection.validBaseUrl("https://api example.test"))
        assertFalse(AiConnection.validBaseUrl("api.example.test"))
    }

    @Test fun plain_http_goes_only_to_this_device_or_the_local_network() {
        val allowed = listOf("localhost", "127.0.0.1", "127.255.0.9", "10.0.2.2", "10.255.255.255", "172.16.0.1",
            "172.31.255.255", "192.168.1.10", "169.254.3.4", "100.64.0.1", "100.127.255.255", "[::1]", "::1",
            "[fd12:3456::7]", "fc00::1", "fe80::1%wlan0", "febf::1", "::ffff:192.168.1.10", "0:0:0:0:0:0:0:1",
            // A name is judged once it is looked up.
            "nas.lan", "api.example.test")
        allowed.forEach { assertTrue(it, AiCleartext.hostAllowed(it)) }
        val refused = listOf("8.8.8.8", "192.0.2.10", "172.15.255.255", "172.32.0.1", "192.169.0.1", "169.255.0.1",
            "100.63.255.255", "100.128.0.1", "11.0.0.1", "0.0.0.0", "[2001:db8::1]", "fec0::1", "::ffff:8.8.8.8", "::")
        refused.forEach { assertFalse(it, AiCleartext.hostAllowed(it)) }
        // Not an address literal, so left to the lookup: never mistaken for one.
        listOf("1.2.3", "1.2.3.4.5", "256.1.1.1", "01234.1.1.1", "+1.2.3.4", "1::2::3", "12345::1", "g::1")
            .forEach { assertTrue(it, AiCleartext.hostAllowed(it)) }
        assertTrue(AiCleartext.addressAllowed(byteArrayOf(192.toByte(), 168.toByte(), 0, 1)))
        assertFalse(AiCleartext.addressAllowed(byteArrayOf(8, 8, 8, 8)))
        assertFalse(AiCleartext.addressAllowed(ByteArray(5)))
    }

    @Test fun only_plain_http_beyond_the_local_network_needs_https() {
        fun needs(url: String) = AiConnection(null, url, "m").needsHttps
        assertTrue(needs("http://192.0.2.10:11434/v1"))
        assertTrue(needs("HTTP://[2001:db8::1]:8080"))
        assertFalse(needs("http://192.168.0.10:11434/v1"))
        assertFalse(needs("http://[::1]:8080"))
        assertFalse(needs("http://nas.lan:11434"))
        assertFalse(needs("https://192.0.2.10"))
        assertFalse(needs(""))
    }

    @Test fun any_change_to_the_address_model_or_parameters_voids_a_check() {
        val base = AiConnection(null, "https://api.example.test/v1", "model-a", "",
            """{"thinking": {"type": "disabled"}}""", """{"thinking": {"type": "enabled"}}""")
        assertTrue(base.usable)
        assertFalse(base.cleartext)
        assertEquals("api.example.test", base.host)
        // Nothing is filled in until the user does.
        assertFalse(dev.valnook.domain.ai.AiSettings().connection.usable)
        listOf(base.copy(baseUrl = "https://other.test"), base.copy(model = "other"), base.copy(extraParams = "{}"),
            base.copy(thinkingOffParams = ""), base.copy(thinkingOnParams = "")).forEach {
            assertNotEquals(base.fingerprint, it.fingerprint)
        }
        // The stored preset id (no longer used) is not part of what was checked.
        assertEquals(base.fingerprint, base.copy(presetId = "old").fingerprint)
    }

    @Test fun the_features_need_the_two_required_checks() {
        fun report(connect: AiCheckState, tools: AiCheckState) = AiCheckReport("x", 0,
            mapOf(AiCheckItem.CONNECT to AiCheck(connect), AiCheckItem.TOOLS to AiCheck(tools)))
        assertTrue(report(AiCheckState.PASSED, AiCheckState.PASSED).usable)
        assertFalse(report(AiCheckState.PASSED, AiCheckState.UNKNOWN).usable)
        assertFalse(report(AiCheckState.FAILED, AiCheckState.PASSED).usable)
        assertEquals(AiCheckState.NOT_CHECKED, report(AiCheckState.PASSED, AiCheckState.PASSED).of(AiCheckItem.IMAGE).state)
    }

    @Test fun an_account_name_ending_in_its_currency_does_not_repeat_it() {
        assertEquals("Synthetic card · USD", AiAccountChoice(9, "Synthetic card · USD", "USD", false).nameWithCurrency)
        assertEquals("Synthetic card · Savings · CNY", AiAccountChoice(4, "Synthetic card · Savings", "CNY", false).nameWithCurrency)
        assertEquals("Synthetic wallet · CNY", AiAccountChoice(5, "Synthetic wallet", "CNY", false).nameWithCurrency)
    }
}
