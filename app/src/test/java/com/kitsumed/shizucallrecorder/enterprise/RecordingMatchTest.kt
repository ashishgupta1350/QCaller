package com.kitsumed.shizucallrecorder.enterprise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingMatchTest {
    private val start = 1_766_400_000_000L

    /** Rang for 20 s, then talked for 90 s. */
    private fun call(contact: String? = null) = QueuedCall(
        rowId = 1, key = EnterpriseRules.numberKey("+919812345210"), direction = "out", startedAt = start, endedAt = start + 110_000,
        durationSec = 90, answered = true, leadId = null, label = "", contactName = contact, decision = 1, sheet = false, note = null,
        stage = null, lostReason = null, budget = null, configuration = null, followUpAt = null, followUpSet = false, crmCallId = null,
        crmLeadId = null, upload = true, recordingId = null, recordingUri = null, recordingDone = false, noteSent = false,
        stageSent = false, followUpSent = false, requirementsSent = false
    )

    private fun file(name: String, endedAfter: Long = 112_000, duration: Long = 89_000) = RecordedFile(name, start + endedAfter, duration)
    private fun best(call: QueuedCall, vararg files: RecordedFile) = RecordingMatch.best(call, files.map { it.name to it })

    @Test
    fun findsTheFileNamedAfterTheCaller() {
        assertEquals("+919812345210-2512221340.mp3", best(call(), file("+919812345210-2512221340.mp3")))
        assertEquals("098123 45210_2512221340.mp3", best(call(), file("098123 45210_2512221340.mp3")))
        assertEquals("Asha Verma-2512221340.mp3", best(call("Asha Verma"), file("Asha Verma-2512221340.mp3"), file("Other-2512221340.mp3")))
    }

    @Test
    fun acceptsAnUnclearNameOnlyWhenOneFileFitsTheCall() {
        assertEquals("Call 1.mp3", best(call(), file("Call 1.mp3")))
        assertNull(best(call(), file("Call 1.mp3"), file("Call 2.mp3", endedAfter = 115_000)))
        assertNull(best(call(), file("Call 1.mp3", duration = 40_000)))
    }

    @Test
    fun neverTakesAnotherCallsRecording() {
        assertNull(best(call(), file("+919800000000-2512221340.mp3")))
        // Same caller, but the call before, the call after, and a file the recorder hasn't finished.
        assertNull(best(call(), file("+919812345210-2512221338.mp3", endedAfter = -5_000)))
        assertNull(best(call(), file("+919812345210-2512221345.mp3", endedAfter = 300_000)))
        assertNull(best(call(), file("+919812345210-2512221340.mp3", duration = 0)))
        assertFalse(RecordingMatch.couldBe(call(), start - 1))
        assertTrue(RecordingMatch.couldBe(call(), start + 112_000))
    }

    @Test
    fun onlyTheLastCallEndsWhenThePhoneGoesIdle() {
        // A 300 s call during which a second caller rang in and was missed.
        val calls = listOf(start to 300L, start + 100_000 to 0L)
        assertEquals(listOf(start + 320_000, start + 100_000), EnterpriseRules.endTimes(calls, idleAt = start + 320_000))
        assertEquals(emptyList<Long>(), EnterpriseRules.endTimes(emptyList(), start))
    }
}
