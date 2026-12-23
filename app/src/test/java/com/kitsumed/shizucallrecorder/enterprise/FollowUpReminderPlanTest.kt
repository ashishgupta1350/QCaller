package com.kitsumed.shizucallrecorder.enterprise

import java.time.Instant
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpReminderPlanTest {
    private val afternoon = Instant.parse("2026-12-10T08:30:00Z").toEpochMilli()
    private val lead = ScheduledFollowUp("ld_test", "Test caller", afternoon)
    private fun minutes(value: Long) = TimeUnit.MINUTES.toMillis(value)

    @Test
    fun schedulesAnHourFifteenMinutesAndFiveMinutesBefore() {
        val reminders = FollowUpReminderPlan.reconcile(emptyList(), listOf(lead), afternoon - minutes(90))
        assertEquals(listOf(60, 15, 5), reminders.map(FollowUpReminder::minutesBefore))
        assertEquals(listOf("2026-12-10T07:30:00Z", "2026-12-10T08:15:00Z", "2026-12-10T08:25:00Z"),
            reminders.map { Instant.ofEpochMilli(it.triggerAt).toString() })
    }

    @Test
    fun reschedulingOrClearingDropsPendingAlertsFromTheOldTime() {
        val now = afternoon - minutes(10)
        val old = FollowUpReminderPlan.reconcile(emptyList(), listOf(lead), afternoon - minutes(90))
        val moved = lead.copy(at = afternoon + minutes(60))
        val revised = FollowUpReminderPlan.reconcile(old, listOf(moved), now)
        assertTrue(revised.all { it.followUp.at == moved.at })
        assertTrue(FollowUpReminderPlan.reconcile(old, emptyList(), now).isEmpty())
    }

    @Test
    fun syncingDoesNotRecreatePastRemindersAndDelayedDeliveryOnlyShowsTheLatestOne() {
        val now = afternoon - minutes(3)
        val reminders = FollowUpReminderPlan.reconcile(emptyList(), listOf(lead), afternoon - minutes(90))
        assertEquals(listOf(5), FollowUpReminderPlan.due(reminders, now).map(FollowUpReminder::minutesBefore))
        assertEquals(listOf(5), FollowUpReminderPlan.due(reminders, afternoon + minutes(10)).map(FollowUpReminder::minutesBefore))
        assertTrue(FollowUpReminderPlan.due(reminders, afternoon + minutes(30)).isEmpty())
        assertTrue(FollowUpReminderPlan.reconcile(emptyList(), listOf(lead), now).isEmpty())
    }
}
