package com.kitsumed.shizucallrecorder.enterprise

import com.kitsumed.shizucallrecorder.R
import com.kitsumed.shizucallrecorder.phone.PhoneTone
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LeadListTest {
    private val now = 1_797_970_000_000L
    private val minute = 60_000L
    private val hour = 60 * minute

    private fun lead(id: String, cameIn: Long?, called: Long? = null, chat: Long? = null, stage: String = "new", name: String = id) =
        CrmLead(id, name, null, null, stage, null, null, null, 0, called, null, null, null, null, null, null, cameIn, chat)

    private val leads = listOf(
        lead("old", now - 50 * hour, name = "bina"),
        lead("fresh", now - 2 * minute, name = "Chetan"),
        lead("called", now - 30 * hour, called = now - hour, name = "asha"),
        lead("chatted", now - 5 * hour, chat = now - 4 * hour, name = "Dev"),
        lead("lost", now - 90 * hour, stage = "lost", name = "Esha")
    )

    private fun ids(sort: LeadSort) = LeadList.sorted(leads, sort).map(CrmLead::id)

    @Test
    fun sortsTheLeads() {
        assertEquals(listOf("fresh", "chatted", "called", "old", "lost"), ids(LeadSort.Newest))
        assertEquals(listOf("fresh", "old"), ids(LeadSort.NotContacted))
        assertEquals(listOf("old", "chatted", "called", "fresh"), ids(LeadSort.LongestWait))
        assertEquals(listOf("called", "old", "fresh", "chatted", "lost"), ids(LeadSort.Name))
    }

    @Test
    fun followUpsAreGroupedByWhenToCallBack() {
        val zone = ZoneId.of("Asia/Kolkata")
        val noon = LocalDateTime.parse("2026-12-23T12:00:00").atZone(zone).toInstant().toEpochMilli()
        val people = listOf(
            lead("midnight", 0, called = noon - 26 * hour).copy(nextCallAt = noon + 12 * hour),
            lead("evening", 0, called = noon - 12 * hour).copy(nextCallAt = noon + 6 * hour),
            lead("afternoon", 0).copy(nextCallAt = noon + hour), // Set without a call.
            lead("late", 0, called = noon - 12 * hour - 1).copy(nextCallAt = noon - 1),
            lead("week", 0, called = noon - 6 * 24 * hour),
            lead("older", 0, called = noon - 7 * 24 * hour),
            lead("never", 0),
            lead("booked", 0, called = noon - hour, stage = "booked")
        )
        fun ids(within: CalledWithin) = LeadList.followUps(people, within, noon, zone).mapValues { it.value.map(CrmLead::id) }.toList()
        assertEquals(listOf(
            FollowUpGroup.Overdue to listOf("late"),
            FollowUpGroup.Today to listOf("afternoon", "evening"),
            FollowUpGroup.Later to listOf("midnight"),
            FollowUpGroup.NoDate to listOf("week", "older")
        ), ids(CalledWithin.All))
        assertEquals(listOf(FollowUpGroup.Today to listOf("evening")), ids(CalledWithin.Today))
        assertEquals(listOf(FollowUpGroup.Overdue to listOf("late"), FollowUpGroup.Later to listOf("midnight")), ids(CalledWithin.Yesterday))
        assertEquals(listOf("late", "evening", "midnight", "week"), ids(CalledWithin.Week).flatMap { it.second })
    }

    @Test
    fun searchFindsNamesAndNumbers() {
        val asha = lead("a", now, name = "Asha").copy(phone = "+919812345210")
        val dev = lead("d", now, name = "Dev 45").copy(phone = "+919812399999")
        fun ids(query: String) = LeadList.matching(listOf(asha, dev), query).map(CrmLead::id)
        assertEquals(listOf("a"), ids("ash"))
        assertEquals(listOf("a"), ids("98123 45210"))
        assertEquals(listOf("d"), ids("45")) // Too few digits for a number.
        assertEquals(listOf("a", "d"), ids(""))
    }

    @Test
    fun latestAreTheFiveNewest() {
        val many = (1..8).map { lead("$it", now - it * hour) } + lead("unknown", null)
        assertEquals(listOf("1", "2", "3", "4", "5"), LeadList.latest(many.shuffled()).map(CrmLead::id))
    }

    @Test
    fun lastContactIsTheLaterOfCallAndWhatsApp() {
        assertNull(LeadList.contactedAt(lead("a", now)))
        assertEquals(20L, LeadList.contactedAt(lead("a", now, called = 10, chat = 20)))
        assertEquals(30L, LeadList.contactedAt(lead("a", now, called = 30, chat = 20)))
    }

    @Test
    fun ageAndColourFollowTheTime() {
        assertEquals(R.string.enterprise_age_now to null, LeadList.age(now - 59_000, now))
        assertEquals(R.string.enterprise_age_now to null, LeadList.age(now + minute, now)) // The phone's clock is behind.
        assertEquals(R.string.enterprise_age_minutes to 59L, LeadList.age(now - hour + 1, now))
        assertEquals(R.string.enterprise_age_hours to 1L, LeadList.age(now - hour, now))
        assertEquals(R.string.enterprise_age_days to 2L, LeadList.age(now - 50 * hour, now))
        assertEquals(PhoneTone.Jade, LeadList.tone(now - 59 * minute, now))
        assertEquals(PhoneTone.Blue, LeadList.tone(now - hour, now))
        assertEquals(PhoneTone.Plum, LeadList.tone(now - 24 * hour, now))
        assertEquals(PhoneTone.Plum, LeadList.tone(null, now))
    }

    @Test
    fun messageUsesOnlyARealFirstName() {
        val template = "Hi {name}, thanks."
        assertEquals("Hi Rajesh, thanks.", LeadMessage.fill(template, "rajesh kumar"))
        assertEquals("Hi प्रिया, thanks.", LeadMessage.fill(template, "प्रिया शर्मा"))
        listOf("?", "WhatsApp lead 5210", "Unknown caller", "91_shop", "").forEach { assertEquals("Hi, thanks.", LeadMessage.fill(template, it)) }
        assertEquals("No name here", LeadMessage.fill("No name here", "Asha"))
    }
}
