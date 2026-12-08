package com.jahid.jahidernur

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.Calendar

/**
 * Fired by the AlarmManager chain roughly once an hour. Always re-arms
 * the next firing first (so a crash or a silent hour never kills the
 * chain), then posts the road-situation notification — but only inside
 * duty hours; [HourlyAlerts.postAlert] itself decides that.
 */
class HourlyAlertReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!HourlyAlerts.isOn(context)) return
        HourlyAlerts.scheduleNext(context)
        HourlyAlerts.postAlert(context, Calendar.getInstance())
    }
}

/**
 * After a phone reboot all alarms are gone; if the user left hourly
 * alerts on, restore the chain. Also (v3.8) restore GPS auto-record:
 * if the user left it on, restart the recording service and re-arm its
 * watchdog. BOOT_COMPLETED is a protected broadcast (only the system
 * can send it), so exporting this receiver is safe.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (HourlyAlerts.isOn(context)) {
            HourlyAlerts.scheduleNext(context)
        }
        if (RecordWatchdog.wanted(context)) {
            RecordWatchdog.ensureRunning(context)
            RecordWatchdog.schedule(context)
        }
    }
}
