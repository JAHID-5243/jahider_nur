package com.jahid.jahidernur

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Calendar

/**
 * Hourly road alerts: once an hour, during duty hours, the agent posts a
 * phone notification with the current road situation — the user never has
 * to open the app.
 *
 * Scheduling is battery-safe by design: AlarmManager.setAndAllowWhileIdle
 * (inexact, no SCHEDULE_EXACT_ALARM permission needed) chained by
 * [HourlyAlertReceiver] — each firing schedules the next top-of-hour.
 * Doze may delay a firing by some minutes; that is acceptable for an
 * hourly road picture. [BootReceiver] restores the chain after a reboot,
 * and MainActivity re-arms it on every app start.
 *
 * The routine (duty start/end, off day) is pushed from the page through
 * NoorNative.setRoutine and kept in the shared native prefs. Alerts only
 * POST between dutyStart-1h and dutyEnd, skipping the off day; outside
 * that window the chain stays alive but stays silent.
 */
object HourlyAlerts {

    const val DEFAULT_DUTY_START = "10:00"
    const val DEFAULT_DUTY_END = "00:00"
    const val DEFAULT_OFF_DAY = 0 // JS getDay(): 0 = Sunday

    private const val CHANNEL_ID = "noor_hourly_alerts"
    private const val NOTIFICATION_ID = 2001
    private const val ALARM_REQUEST_CODE = 3001
    const val ACTION_HOURLY = "com.jahid.jahidernur.HOURLY_ALERT"

    /** Which part of the duty cycle a moment falls in. */
    enum class Phase { MORNING, EVENING, LATE_NIGHT }

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)

    fun isOn(context: Context): Boolean =
        prefs(context).getBoolean(MainActivity.KEY_HOURLY_ALERTS, false)

    fun dutyStartMin(context: Context): Int =
        parseHhMm(prefs(context).getString(MainActivity.KEY_DUTY_START, DEFAULT_DUTY_START))

    fun dutyEndMin(context: Context): Int =
        parseHhMm(prefs(context).getString(MainActivity.KEY_DUTY_END, DEFAULT_DUTY_END))

    fun offDay(context: Context): Int =
        prefs(context).getInt(MainActivity.KEY_OFF_DAY, DEFAULT_OFF_DAY)

    /** "HH:mm" -> minutes since midnight; falls back to 10:00 on bad input. */
    fun parseHhMm(value: String?): Int {
        if (value != null) {
            val parts = value.trim().split(":")
            if (parts.size == 2) {
                val h = parts[0].toIntOrNull()
                val m = parts[1].toIntOrNull()
                if (h != null && m != null && h in 0..23 && m in 0..59) return h * 60 + m
            }
        }
        return 10 * 60
    }

    fun fmtHhMm(mins: Int): String {
        val m = ((mins % 1440) + 1440) % 1440
        return String.format("%02d:%02d", m / 60, m % 60)
    }

    // ------------------------------------------------------------------
    // Scheduling
    // ------------------------------------------------------------------

    private fun alarmIntent(context: Context): PendingIntent {
        val intent = Intent(context, HourlyAlertReceiver::class.java).apply {
            action = ACTION_HOURLY
        }
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Arm the next top-of-hour firing (no-op when alerts are off). */
    fun scheduleNext(context: Context) {
        if (!isOn(context)) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val next = Calendar.getInstance().apply {
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.HOUR_OF_DAY, 1)
        }
        try {
            am.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                next.timeInMillis,
                alarmIntent(context)
            )
        } catch (e: Exception) {
            // Never let scheduling crash the caller (activity or receiver).
        }
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            am.cancel(alarmIntent(context))
        } catch (e: Exception) {
            // ignore
        }
    }

    // ------------------------------------------------------------------
    // Duty window
    // ------------------------------------------------------------------

    /**
     * The phase at [now], or null when outside duty hours.
     * Duty day D's window is [dutyStart-60, dutyEnd] in minutes relative to
     * D 00:00; when dutyEnd <= dutyStart the duty runs past midnight, so
     * the small hours are checked against yesterday's duty day.
     */
    fun phaseAt(context: Context, now: Calendar): Phase? {
        val startMin = dutyStartMin(context)
        val endRaw = dutyEndMin(context)
        val off = offDay(context)
        val endAbs = if (endRaw <= startMin) endRaw + 1440 else endRaw
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val todayDow = now.get(Calendar.DAY_OF_WEEK) - 1 // JS convention

        // After-midnight tail of yesterday's duty day. (>= so a duty ending
        // exactly at 00:00 still gets its final firing at midnight sharp.)
        if (endAbs >= 1440) {
            val yesterdayDow = (todayDow + 6) % 7
            val nowInYesterday = nowMin + 1440
            if (yesterdayDow != off && nowInYesterday in (startMin - 60)..endAbs) {
                return Phase.LATE_NIGHT
            }
        }
        // Today's duty day (the pre-midnight part when duty crosses 00:00).
        if (todayDow != off) {
            val closeToday = minOf(endAbs, 1439)
            if (nowMin in (startMin - 60)..closeToday) {
                return if (nowMin < startMin) Phase.MORNING else Phase.EVENING
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // Notification
    // ------------------------------------------------------------------

    /** Compute the current situation and post the hourly notification. */
    fun postAlert(context: Context, now: Calendar) {
        val phase = phaseAt(context, now) ?: return

        // Android 13+: without the notification permission, stay silent.
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val dir = if (phase == Phase.MORNING) {
            TrafficModel.Dir.SD
        } else {
            TrafficModel.Dir.DS
        }
        val est = TrafficModel.estimates(dir, now)
        val sb = StringBuilder()
        est.forEachIndexed { i, (route, mins) ->
            if (i > 0) sb.append(" • ")
            sb.append(route).append(' ').append(mins).append(" মি")
            if (mins >= TrafficModel.freeFlow(route) * 9 / 5) sb.append(" (জ্যাম)")
        }
        val best = est.first().first
        val roadsLine = sb.toString()

        val text: String
        val bigText: String
        if (phase == Phase.MORNING) {
            val startMin = dutyStartMin(context)
            val plan = TrafficModel.leaveBy(startMin, now)
            if (plan != null) {
                val advice = "কাজ " + fmtHhMm(startMin) + " — " + plan.first +
                    " দিয়ে " + fmtHhMm(plan.second) + "-এ বের হও"
                text = "$roadsLine — $best ভালো"
                bigText = "$roadsLine\n$advice"
            } else {
                text = "$roadsLine — $best ভালো"
                bigText = text
            }
        } else {
            text = "$roadsLine — $best ভালো"
            bigText = text
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "রাস্তার খবর (ঘণ্টায়)",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            channel.description = "প্রতি ঘণ্টায় বর্তমান রাস্তার অবস্থা"
            nm.createNotificationChannel(channel)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle("Jahider Noor — রাস্তার খবর")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notification)
    }
}
