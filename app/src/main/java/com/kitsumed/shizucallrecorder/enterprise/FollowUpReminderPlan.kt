package com.kitsumed.shizucallrecorder.enterprise

import java.util.concurrent.TimeUnit

internal data class ScheduledFollowUp(val leadId: String, val leadName: String, val at: Long)

internal data class FollowUpReminder(val followUp: ScheduledFollowUp, val minutesBefore: Int) {
    val triggerAt: Long get() = followUp.at - TimeUnit.MINUTES.toMillis(minutesBefore.toLong())
}

internal object FollowUpReminderPlan {
    val offsets = listOf(60, 15, 5)
    /** Without exact alarms Android can deliver one late; a late reminder is still better than none. */
    private val late = TimeUnit.MINUTES.toMillis(30)

    fun reconcile(
        previous: List<FollowUpReminder>,
        followUps: List<ScheduledFollowUp>,
        now: Long
    ): List<FollowUpReminder> {
        val active = followUps.filter { it.at > now }.associateBy(ScheduledFollowUp::leadId)
        val waiting = previous.filter { reminder ->
            reminder.triggerAt <= now && active[reminder.followUp.leadId]?.at == reminder.followUp.at
        }.map { it.copy(followUp = active.getValue(it.followUp.leadId)) }
        val future = active.values.flatMap { followUp -> offsets.map { FollowUpReminder(followUp, it) } }
            .filter { it.triggerAt > now }
        return (waiting + future).sortedBy(FollowUpReminder::triggerAt)
    }

    fun due(reminders: List<FollowUpReminder>, now: Long): List<FollowUpReminder> =
        reminders.filter { it.triggerAt <= now && it.followUp.at > now - late }
            .groupBy { it.followUp.leadId }
            .values.map { it.maxBy(FollowUpReminder::triggerAt) }
}
