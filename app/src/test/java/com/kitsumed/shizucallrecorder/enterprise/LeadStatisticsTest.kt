package com.kitsumed.shizucallrecorder.enterprise

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class LeadStatisticsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
    private val now = at("2026-12-23T02:40:00")
    private val stats = LeadStats(0, 0, 0, null, listOf(
        LeadStats.Arrival(at("2026-12-23T02:05:00"), "Instagram", "Dec / Clinic video"),
        LeadStats.Arrival(at("2026-12-23T00:00:00"), "Facebook", "Dec / Clinic video"),
        LeadStats.Arrival(at("2026-12-22T23:59:59"), "Instagram", "Other"),
        LeadStats.Arrival(at("2026-12-22T03:00:00"), "Instagram", null),
        LeadStats.Arrival(at("2026-12-22T02:59:59"), "Instagram", null)
    ), emptyMap(), emptyList())

    @Test
    fun countsLeadsPerHour() {
        val hours = stats.byHour(null, now, zone)
        assertEquals(24, hours.size)
        assertEquals(at("2026-12-22T03:00:00"), hours.first().start)
        assertEquals(listOf(1, 1, 0, 1), listOf(hours[0], hours[21], hours[22], hours[23]).map { it.count })
        assertEquals(1, hours[20].count)
        assertEquals(0, stats.byHour("Instagram", now, zone)[21].count)
    }

    @Test
    fun countsLeadsPerDay() {
        val days = stats.byDay(null, now, zone, 3)
        assertEquals(listOf(0, 3, 2), days.map { it.count })
        assertEquals(at("2026-12-23T00:00:00"), days.last().start)
    }

    @Test
    fun ranksSourcesAndAds() {
        assertEquals(listOf("Instagram" to 4, "Facebook" to 1), stats.sources())
        assertEquals(mapOf("Clinic video" to 2, "Other" to 1, null to 2), stats.ads(null).toMap())
        assertEquals(listOf("Clinic video" to 1), stats.ads("Facebook"))
        assertEquals("Instagram", LeadStats.sourceName("Meta ad (Instagram)"))
        assertEquals("WhatsApp ad", LeadStats.sourceName("WhatsApp ad"))
    }

    @Test
    fun shortensDurations() {
        assertEquals(listOf("1m", "8m", "2h", "3d"), listOf(0.2, 8.4, 125.0, 4300.0).map(::shortDuration))
    }
}
