package com.kitsumed.shizucallrecorder.enterprise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PastedChatTest {
    @Test
    fun findsTheNumberOfAnUnsavedContact() {
        val copied = "[22/12, 10:05 am] +91 98123 45210: Hi, I saw your ad\n[22/12, 10:06 am] Invert Digital: Hello! Call +91 98000 00000: ok"
        assertEquals("+919812345210", EnterpriseRules.phoneInChat(copied))
        assertEquals("+919812345210", EnterpriseRules.phoneInChat("22/12/2026, 10:05\u202fam - +91 98123 45210: Hi"))
    }

    @Test
    fun leavesTheNumberEmptyWhenItIsNotClear() {
        assertNull(EnterpriseRules.phoneInChat("[22/12, 10:05 am] Asha: Call me on +91 98123 45210"))
        assertNull(EnterpriseRules.phoneInChat("[22/12, 10:05 am] +91 98123 45210: Hi\n[22/12, 10:06 am] +91 98123 45211: Hello"))
        assertNull(EnterpriseRules.phoneInChat("Hi there"))
    }

    @Test
    fun onlyChatsAreTakenFromTheClipboardByThemselves() {
        assertTrue(EnterpriseRules.looksLikeChat("[22/12, 10:05 am] Asha: Hi"))
        assertTrue(EnterpriseRules.looksLikeChat("22/12/2026, 10:05 am - Asha: Hi"))
        assertFalse(EnterpriseRules.looksLikeChat("https://example.com/a?b=c"))
        assertFalse(EnterpriseRules.looksLikeChat("password: 12/12"))
    }

    @Test
    fun makesInitials() {
        assertEquals("AV", EnterpriseRules.initials("Asha  Kumari Verma"))
        assertEquals("R", EnterpriseRules.initials("ravi"))
        assertEquals("?", EnterpriseRules.initials("…"))
    }
}
