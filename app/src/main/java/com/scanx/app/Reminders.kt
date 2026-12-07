package com.scanx.app

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reminders for dates found in a scan (a bill due, an appointment). Kept in preferences so they
 * survive a restart, and fired by AlarmManager with an inexact, battery-friendly alarm.
 */
object Reminders {

    data class Reminder(val id: Int, val scanId: String, val title: String, val body: String, val at: Long)

    private const val FILE = "reminders"
    private const val KEY = "list"
    private const val CHANNEL = "reminders"
    const val ACTION_FIRE = "com.scanx.app.REMINDER"
    const val EXTRA_REMINDER = "reminder_id"
    const val EXTRA_OPEN_SCAN = "open_scan_id"

    private fun load(ctx: Context): MutableList<Reminder> = try {
        val arr = JSONArray(ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, "[]"))
        (0 until arr.length()).map { i ->
            arr.getJSONObject(i).run {
                Reminder(getInt("id"), getString("scan"), getString("title"), optString("body"), getLong("at"))
            }
        }.toMutableList()
    } catch (_: Exception) {
        mutableListOf()
    }

    private fun store(ctx: Context, list: List<Reminder>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("scan", it.scanId).put("title", it.title).put("body", it.body).put("at", it.at))
        }
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    fun add(ctx: Context, scanId: String, title: String, body: String, at: Long) {
        val list = load(ctx)
        val id = ((list.maxOfOrNull { it.id } ?: 0) + 1)
        val r = Reminder(id, scanId, title, body, at)
        list += r
        store(ctx, list)
        arm(ctx, r)
    }

    /** After a reboot or an app update alarms are gone: set the future ones again, drop the past. */
    fun rearm(ctx: Context) {
        val now = System.currentTimeMillis()
        val list = load(ctx)
        val (future, past) = list.partition { it.at > now - 60_000 }
        if (past.isNotEmpty()) store(ctx, future)
        future.forEach { arm(ctx, it) }
    }

    private fun pending(ctx: Context, r: Reminder): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, r.id,
            Intent(ctx, ReminderReceiver::class.java).setAction(ACTION_FIRE).putExtra(EXTRA_REMINDER, r.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun arm(ctx: Context, r: Reminder) {
        try {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.at, pending(ctx, r))
        } catch (_: Exception) {
        }
    }

    fun fire(ctx: Context, id: Int) {
        val list = load(ctx)
        val r = list.firstOrNull { it.id == id } ?: return
        store(ctx, list.filter { it.id != id })
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL, ctx.getString(R.string.reminder_channel), NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(
                ctx, r.id,
                Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(EXTRA_OPEN_SCAN, r.scanId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.m_scan)
                .setContentTitle(r.title)
                .setContentText(r.body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(r.body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            if (NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
                @Suppress("MissingPermission")
                NotificationManagerCompat.from(ctx).notify(10_000 + r.id, n)
            }
        } catch (_: Exception) {
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Reminders.ACTION_FIRE -> Reminders.fire(ctx, intent.getIntExtra(Reminders.EXTRA_REMINDER, -1))
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Reminders.rearm(ctx)
        }
    }
}
