package com.kitsumed.shizucallrecorder.phone

import org.junit.Assert.*
import org.junit.Test

class PersonalPhoneTest {
    private fun contact(id: Long, name: String, phone: String) =
        ContactNumber(id, name, phone, id, "test", false, null)

    @Test fun recentCallsFirstAndUncalledStayAlphabetical() {
        val contacts = listOf(contact(1, "Al", "71111"), contact(2, "Ben", "72222"),
            contact(3, "Cara", "73333"), contact(4, "Dev", "74444"))
        val ordered = contacts.byLastCall(mapOf(4L to 54L, 2L to 22L))
        assertEquals(listOf(4L, 2L, 1L, 3L), matchDialedContacts(ordered, "7").map { it.id })
        assertEquals(listOf("Dev", "Ben"), ordered.filter { matchesPhoneSearch(it.name, it.number, "E") }.map { it.name })
        assertEquals(contacts, contacts.byLastCall(emptyMap()))
    }

    @Test fun t9WordsAndPartialNumbers() {
        assertTrue(matchesT9("Kiran Sharma", "742762"))
        assertTrue(matchesT9("A Ari", "274"))
        assertTrue(matchesT9("Al Bee", "25233"))
        assertFalse(matchesT9("Kiran", "4726"))
        assertTrue(matchesPhoneSearch(null, "+91 777-555", "77 55"))
        assertFalse(matchesPhoneSearch("Kiran", "555", "Ravi5"))
        val row = contact(1, "Kiran Sharma", "123456")
        assertEquals(listOf(row), matchDialedContacts(listOf(row, row), "54726"))
        assertTrue(matchDialedContacts(listOf(row), "+54726").isEmpty())
    }

    @Test fun bankMessagesWithoutTheUsualWording() {
        val hdfc = MessageClassifier.classify("VM-HDFCBK", "Sent Rs.500.00\nFrom HDFC Bank A/C *1234\nTo ASHA\nOn 05/11/26", false)
        assertEquals(MessageBucket.Spend to 50_000L, hdfc.bucket to hdfc.paise)
        val sbi = MessageClassifier.classify("AX-SBIUPI", "Dear UPI user A/C X1234 debited by 40.0 on date 05Nov26 trf to ASHA Refno 123456789012", false)
        assertEquals(MessageBucket.Spend to 4_000L, sbi.bucket to sbi.paise)
        assertEquals(0L, MessageClassifier.classify("AX-SBIINB", "Your account will be debited by 2 working days", false).paise)
    }

    @Test fun previewsKeepLatestMessagePerThreadInOrder() {
        val a = SmsMessage(10, "123", "reply", 100, true, 1)
        val b = SmsMessage(9, "456", "another", 90, false, 2)
        val c = SmsMessage(8, "+91123", "hello", 80, false, 1)
        assertEquals(listOf(a, b), listOf(a, b, c).conversationPreviews())
    }
}
