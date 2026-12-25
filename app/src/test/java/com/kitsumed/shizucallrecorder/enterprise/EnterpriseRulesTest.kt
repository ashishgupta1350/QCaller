package com.kitsumed.shizucallrecorder.enterprise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnterpriseRulesTest {
    @Test
    fun uploadPolicyTableMatchesTheContract() {
        assertEquals(UploadDecision.Upload, EnterpriseRules.uploadDecision(UploadPolicy.All, isCrmLead = true))
        assertEquals(UploadDecision.Upload, EnterpriseRules.uploadDecision(UploadPolicy.All, isCrmLead = false))
        assertEquals(UploadDecision.Upload, EnterpriseRules.uploadDecision(UploadPolicy.Leads, isCrmLead = true))
        assertEquals(UploadDecision.Skip, EnterpriseRules.uploadDecision(UploadPolicy.Leads, isCrmLead = false))
        assertEquals(UploadDecision.Upload, EnterpriseRules.uploadDecision(UploadPolicy.Choose, isCrmLead = true))
        assertEquals(UploadDecision.Ask, EnterpriseRules.uploadDecision(UploadPolicy.Choose, isCrmLead = false))
    }

    @Test
    fun unknownOrMissingPolicyMeansChoose() {
        assertEquals(UploadPolicy.All, UploadPolicy.parse("all"))
        assertEquals(UploadPolicy.Leads, UploadPolicy.parse("leads"))
        assertEquals(UploadPolicy.Choose, UploadPolicy.parse("choose"))
        assertEquals(UploadPolicy.Choose, UploadPolicy.parse(null))
        assertEquals(UploadPolicy.Choose, UploadPolicy.parse("ALL"))
    }

    @Test
    fun onlyAnsweredLeadCallsAskForDetails() {
        assertTrue(EnterpriseRules.needsReview(answered = true, isCrmLead = true, decision = UploadDecision.Upload))
        assertFalse(EnterpriseRules.needsReview(answered = false, isCrmLead = true, decision = UploadDecision.Upload))
        assertFalse(EnterpriseRules.needsReview(answered = true, isCrmLead = false, decision = UploadDecision.Upload))
        assertFalse(EnterpriseRules.needsReview(answered = true, isCrmLead = false, decision = UploadDecision.Ask))
        assertFalse(EnterpriseRules.needsReview(answered = true, isCrmLead = false, decision = UploadDecision.Skip))
    }

    @Test
    fun formTagKeepsThePartAfterTheLastBar() {
        assertEquals("App Development", EnterpriseRules.formTag("Invert | App Development"))
        assertEquals("Delhi NCR Ads Callback", EnterpriseRules.formTag("Delhi NCR Ads Callback"))
        assertNull(EnterpriseRules.formTag(" | "))
        assertNull(EnterpriseRules.formTag(null))
    }

    @Test
    fun masksFirstTwoAndLastThreeDigits() {
        assertEquals("98XXXXX210", EnterpriseRules.maskPhone("+919812345210"))
        assertEquals("44XXXXXXX958", EnterpriseRules.maskPhone("+442079460958"))
        assertEquals("XXXXX", EnterpriseRules.maskPhone("+12345"))
    }

    @Test
    fun normalizesPhoneNumbersLikeTheServer() {
        val expected = "+919812345210"
        listOf("+91 98123 45210", "09812345210", "919812345210", "9812345210", "0091 98123-45210", "(98123) 45210")
            .forEach { assertEquals(it, expected, EnterpriseRules.normalizePhone(it)) }
        assertEquals("+442079460958", EnterpriseRules.normalizePhone("+44 20 7946 0958"))
        assertNull(EnterpriseRules.normalizePhone("+915812345210"))
        assertNull(EnterpriseRules.normalizePhone("12345"))
        assertNull(EnterpriseRules.normalizePhone(""))
        assertNull(EnterpriseRules.normalizePhone(null))
    }

    @Test
    fun callIdIsStableAndAcceptedByTheServer() {
        val id = EnterpriseRules.callId(4821, 1765100000000)
        assertEquals("c-4821-1765100000000", id)
        assertEquals(id, EnterpriseRules.callId(4821, 1765100000000))
        assertTrue(EnterpriseRules.isCrmCallId(id))
        assertTrue(Regex("^c-[\\w-]{3,80}$").matches(id))
        assertNotEquals(id, EnterpriseRules.callId(4822, 1765100000000))
    }

    @Test
    fun numberKeyHidesTheNumber() {
        val key = EnterpriseRules.numberKey("+919812345210")
        assertEquals(64, key.length)
        assertFalse(key.contains("9812345210"))
        assertEquals(key, EnterpriseRules.numberKey("+919812345210"))
        assertNotEquals(key, EnterpriseRules.numberKey("+919812345211"))
        // The CRM computes the same key for GET /api/device/lead-keys (tests/domain.test.ts pins this value too).
        assertEquals("246a05fe2a42d323cba582b400ca38a9a200a69450772bc537779218f0171573", key)
    }

    @Test
    fun parsesPairingLinks() {
        val expected = PairLink("https://crm.example.com", "12345678")
        assertEquals(expected, EnterpriseRules.parsePairLink("qcaller-enterprise://pair?server=https%3A%2F%2Fcrm.example.com&code=12345678"))
        assertEquals(expected, EnterpriseRules.parsePairLink("  qcaller-enterprise://pair?server=https://crm.example.com/&code=12345678 "))
        assertEquals(expected, EnterpriseRules.parsePairLink("qcaller-enterprise://pair?code=12345678&server=https://crm.example.com"))
        assertEquals(expected, EnterpriseRules.parsePairLink("QCALLER-ENTERPRISE://pair/?server=https://crm.example.com&code=12345678"))
        assertEquals(PairLink("http://127.0.0.1:8787", "00001111"),
            EnterpriseRules.parsePairLink("qcaller-enterprise://pair?server=http://127.0.0.1:8787&code=00001111"))
    }

    @Test
    fun rejectsBadPairingLinks() {
        assertNull(EnterpriseRules.parsePairLink("qcaller-enterprise://pair?server=https://crm.example.com&code=1234567"))
        assertNull(EnterpriseRules.parsePairLink("qcaller-enterprise://pair?server=https://crm.example.com&code=abcdefgh"))
        assertNull(EnterpriseRules.parsePairLink("qcaller-enterprise://pair?code=12345678"))
        assertNull(EnterpriseRules.parsePairLink("qcaller-enterprise://pair?server=http://crm.example.com&code=12345678"))
        assertNull(EnterpriseRules.parsePairLink("https://crm.example.com/pair?code=12345678"))
        assertNull(EnterpriseRules.parsePairLink("qcaller-enterprise://other?server=https://crm.example.com&code=12345678"))
        assertNull(EnterpriseRules.parsePairLink(""))
    }

    @Test
    fun normalizesServerAddresses() {
        assertEquals("https://crm.example.com", EnterpriseRules.normalizeServer("crm.example.com"))
        assertEquals("https://crm.example.com", EnterpriseRules.normalizeServer(" https://CRM.example.com/ "))
        assertEquals("https://example.com:8443/crm", EnterpriseRules.normalizeServer("https://example.com:8443/crm/"))
        assertEquals("http://localhost:8787", EnterpriseRules.normalizeServer("http://localhost:8787"))
        assertNull(EnterpriseRules.normalizeServer("http://crm.example.com"))
        assertNull(EnterpriseRules.normalizeServer("https://user:pass@crm.example.com"))
        assertNull(EnterpriseRules.normalizeServer("https://crm.example.com/?x=1"))
        assertNull(EnterpriseRules.normalizeServer("ftp://crm.example.com"))
        assertNull(EnterpriseRules.normalizeServer("crm example.com"))
        assertNull(EnterpriseRules.normalizeServer(""))
    }

    @Test
    fun pairCodeIsEightDigits() {
        assertTrue(EnterpriseRules.isPairCode("01234567"))
        assertFalse(EnterpriseRules.isPairCode("1234567"))
        assertFalse(EnterpriseRules.isPairCode("123456789"))
        assertFalse(EnterpriseRules.isPairCode("1234 567"))
    }

    @Test
    fun serverIdsAreSafeForUrlPaths() {
        assertTrue(EnterpriseRules.isServerId("ld_ab12-CD"))
        assertFalse(EnterpriseRules.isServerId("ld/../me"))
        assertFalse(EnterpriseRules.isServerId("ld?x=1"))
        assertFalse(EnterpriseRules.isServerId(""))
        assertFalse(EnterpriseRules.isServerId(null))
    }

    @Test
    fun recordingContentTypesMatchTheServer() {
        assertEquals("audio/ogg", EnterpriseRules.audioType("Asha-2512071530_out.ogg", null))
        assertEquals("audio/opus", EnterpriseRules.audioType("call.opus", "audio/ogg"))
        assertEquals("audio/mp4", EnterpriseRules.audioType("call.m4a", "audio/x-m4a"))
        assertEquals("audio/aac", EnterpriseRules.audioType("call.AAC", null))
        assertEquals("audio/mpeg", EnterpriseRules.audioType("call.mp3", null))
        assertEquals("audio/wav", EnterpriseRules.audioType("recording", "audio/x-wav"))
        assertNull(EnterpriseRules.audioType("call.amr", "audio/amr"))
        assertNull(EnterpriseRules.audioType("call.3gp", "audio/3gpp"))
    }

    @Test
    fun notificationsContinueAfterAFullPage() {
        assertEquals(500L, EnterpriseRules.nextNotificationsSince(500, listOf(100, 200)))
        val fullPage = (1L..50L).map { it * 10 }
        assertEquals(500L, EnterpriseRules.nextNotificationsSince(9_999, fullPage))
        assertEquals(42L, EnterpriseRules.nextNotificationsSince(42, emptyList()))
    }
}
