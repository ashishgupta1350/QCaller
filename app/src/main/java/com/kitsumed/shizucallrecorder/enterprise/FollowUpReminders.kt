package com.kitsumed.shizucallrecorder.enterprise

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

internal object FollowUpReminders {
    const val ALARM_ACTION = "com.callarchive.phone.EVENT_FOLLOW_UP_REMINDER"
    private const val ENABLED = "enabled"
    private const val REMINDERS = "pending"
    private var revision = 0
    private var lastSnapshot = 0L

    fun enabled(context: Context): Boolean = preferences(context).getBoolean(ENABLED, true)

    fun canScheduleExactly(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager(context)?.canScheduleExactAlarms() == true

    @Synchronized
    fun revision(): Int = revision

    @Synchronized
    fun setEnabled(context: Context, value: Boolean) {
        preferences(context).edit().putBoolean(ENABLED, value).apply()
        if (!value) reset(context)
    }

    @Synchronized
    fun replace(context: Context, followUps: List<ScheduledFollowUp>, expectedRevision: Int, snapshotTime: Long) {
        if (!active(context) || revision != expectedRevision || snapshotTime < lastSnapshot) return
        lastSnapshot = snapshotTime
        val now = System.currentTimeMillis()
        val reminders = FollowUpReminderPlan.reconcile(read(context), followUps, now)
        save(context, reminders)
        schedule(context, reminders, now)
    }

    @Synchronized
    fun dropLead(context: Context, leadId: String, dueBefore: Long = Long.MAX_VALUE) {
        revision++
        val reminders = read(context).filterNot { it.followUp.leadId == leadId && it.followUp.at <= dueBefore }
        save(context, reminders)
        schedule(context, reminders, System.currentTimeMillis())
    }

    @Synchronized
    fun reset(context: Context) {
        revision++
        lastSnapshot = 0
        preferences(context).edit().remove(REMINDERS).apply()
        alarmManager(context)?.cancel(alarmIntent(context))
    }

    @Synchronized
    fun pause(context: Context) {
        revision++
        alarmManager(context)?.cancel(alarmIntent(context))
    }

    @Synchronized
    fun restore(context: Context) {
        if (active(context)) schedule(context, read(context), System.currentTimeMillis())
    }

    @Synchronized
    fun notifyDue(context: Context) {
        if (!active(context)) return
        val now = System.currentTimeMillis()
        val reminders = read(context)
        val remaining = reminders.filter { it.triggerAt > now }
        save(context, remaining)
        schedule(context, remaining, now)
        FollowUpReminderPlan.due(reminders, now).forEach { Enterprise.postFollowUpReminder(context, it) }
    }

    @SuppressLint("ScheduleExactAlarm")
    private fun schedule(context: Context, reminders: List<FollowUpReminder>, now: Long) {
        val manager = alarmManager(context) ?: return
        val intent = alarmIntent(context)
        val next = reminders.firstOrNull { it.followUp.at > now }
        if (next == null || !active(context)) {
            manager.cancel(intent)
            return
        }
        val trigger = maxOf(next.triggerAt, now)
        if (canScheduleExactly(context)) {
            try {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, intent)
                return
            } catch (_: SecurityException) {
                // The system can revoke exact scheduling between the permission check and the call.
            }
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, intent)
    }

    private fun read(context: Context): List<FollowUpReminder> {
        val stored = preferences(context).getString(REMINDERS, null) ?: return emptyList()
        val array = runCatching { JSONArray(stored) }.getOrElse { return emptyList() }
        return List(array.length()) { array.optJSONObject(it) }.mapNotNull { item ->
            val id = item?.optString("leadId")?.takeIf(EnterpriseRules::isServerId) ?: return@mapNotNull null
            val name = item.optString("leadName")
            val at = item.optLong("at").takeIf { it > 0 } ?: return@mapNotNull null
            val offset = item.optInt("offset").takeIf { it in FollowUpReminderPlan.offsets } ?: return@mapNotNull null
            FollowUpReminder(ScheduledFollowUp(id, name, at), offset)
        }.sortedBy(FollowUpReminder::triggerAt)
    }

    private fun save(context: Context, reminders: List<FollowUpReminder>) {
        val array = JSONArray()
        for (reminder in reminders) {
            array.put(JSONObject().put("leadId", reminder.followUp.leadId).put("leadName", reminder.followUp.leadName)
                .put("at", reminder.followUp.at).put("offset", reminder.minutesBefore))
        }
        preferences(context).edit().putString(REMINDERS, array.toString()).apply()
    }

    private fun active(context: Context) = enabled(context) && EnterpriseSession.get(context).isPaired

    private fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences("enterprise_follow_up_reminders", Context.MODE_PRIVATE)

    private fun alarmManager(context: Context) = context.getSystemService(AlarmManager::class.java)

    private fun alarmIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, FollowUpReminderReceiver::class.java).setAction(ALARM_ACTION), PendingIntent.FLAG_IMMUTABLE
    )
}

class FollowUpReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            FollowUpReminders.ALARM_ACTION -> FollowUpReminders.notifyDue(context)
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> {
                FollowUpReminders.restore(context)
                if (Enterprise.isPaired(context)) Enterprise.pollNow(context)
            }
        }
    }
}
