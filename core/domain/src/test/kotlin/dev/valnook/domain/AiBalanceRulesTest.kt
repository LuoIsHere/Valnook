package dev.valnook.domain

import dev.valnook.domain.ai.AiBalanceConsent
import dev.valnook.domain.ai.AiCheck
import dev.valnook.domain.ai.AiCheckItem
import dev.valnook.domain.ai.AiCheckReport
import dev.valnook.domain.ai.AiCheckState
import dev.valnook.domain.ai.AiConnection
import dev.valnook.domain.ai.AiFeatures
import dev.valnook.domain.ai.AiReadOnly
import dev.valnook.domain.ai.AiRules
import dev.valnook.domain.ai.AiSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Balances go out only with AI queries on and a consent for this very address and notice. */
class AiBalanceRulesTest {
    private val url = "https://api.example.test/v1"
    private val settings = AiSettings(AiConnection(null, url, "model-a"), enabled = true, query = true)
    private val report = AiCheckReport(settings.connection.fingerprint, 0, mapOf(
        AiCheckItem.CONNECT to AiCheck(AiCheckState.PASSED), AiCheckItem.TOOLS to AiCheck(AiCheckState.PASSED)))
    private val consent = AiBalanceConsent(url, AiRules.BALANCE_NOTICE)

    @Test fun balances_need_queries_and_a_consent_for_this_address_and_notice() {
        assertTrue(AiFeatures.of(settings, report, consent).balances)
        assertFalse("off by default", AiFeatures.of(settings, report).balances)
        assertFalse("queries off", AiFeatures.of(settings.copy(query = false), report, consent).balances)
        assertFalse("AI off", AiFeatures.of(settings.copy(enabled = false), report, consent).balances)
        assertFalse("checks not passed", AiFeatures.of(settings, null, consent).balances)
        assertFalse("another address", AiFeatures.of(settings, report, consent.copy(baseUrl = "https://other.example.test")).balances)
        assertFalse("an older notice", AiFeatures.of(settings, report, consent.copy(notice = AiRules.BALANCE_NOTICE - 1)).balances)
        // Another model on the same address keeps it, once checked.
        val model = settings.copy(connection = settings.connection.copy(model = "model-b"))
        assertTrue(AiFeatures.of(model, report.copy(fingerprint = model.connection.fingerprint), consent).balances)
    }

    @Test fun a_conversation_that_looked_up_balances_goes_on_only_with_them_on_at_the_same_address() {
        assertNull("never looked them up", AiReadOnly.of(null, balances = false, baseUrl = url))
        assertNull(AiReadOnly.of(url, balances = true, baseUrl = url))
        assertEquals(AiReadOnly.BALANCES_OFF, AiReadOnly.of(url, balances = false, baseUrl = url))
        assertEquals(AiReadOnly.OTHER_ADDRESS, AiReadOnly.of("https://old.example.test", balances = true, baseUrl = url))
        assertEquals(AiReadOnly.OTHER_ADDRESS, AiReadOnly.of("https://old.example.test", balances = false, baseUrl = url))
    }
}
