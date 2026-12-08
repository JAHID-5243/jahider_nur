package com.jahid.jahidernur

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock

/**
 * Watchdog for GPS auto-record (v3.8).
 *
 * The problem it fixes: HONOR / MagicOS battery management kills the
 * [TripRecordService] foreground service even though the user left the
 * auto-record switch ON, so the switch kept "turning itself off" and
 * recording had to be re-enabled by hand again and again.
 *
 * The user's choice is persisted natively (SharedPreferences
 * [MainActivity.KEY_AUTO_RECORD], set by startAutoRecord/stopAutoRecord).
 * While that flag is ON this watchdog re-arms itself roughly every
 * 15 minutes via AlarmManager.setAndAllowWhileIdle; each firing checks
 * whether the service is actually running and restarts it if not.
 * MainActivity also re-arms the chain on every app start, and
 * [BootReceiver] restores it after a reboot. When the user turns
 * recording OFF, the chain is cancelled and nothing restarts.
 *
 * Restarting a foreground service from the background is restricted on
 * Android 12+; it is allowed when the app is exempt from battery
 * optimisation — which is why MainActivity asks for that exemption the
 * first time recording is switched on. Any failure to start is caught
 * and simply retried at the next firing, never a crash.
 */
object RecordWatchdog {

    const val ACTION_WATCHDOG = "com.jahid.jahidernur.RECORD_WATCHDOG"
    private const val ALARM_REQUEST_CODE = 3007
    private const val INTERVAL_MS = 15 * 60 * 1000L // ~15 minutes

    /** True while the user wants GPS auto-record on (persisted choice). */
    fun wanted(context: Context): Boolean =
        context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(MainActivity.KEY_AUTO_RECORD, false)

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, RecordWatchdogReceiver::class.java).apply {
            action = ACTION_WATCHDOG
        }
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Arm the next watchdog firing (no-op when recording is not wanted). */
    fun schedule(context: Context) {
        if (!wanted(context)) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + INTERVAL_MS,
                pendingIntent(context)
            )
        } catch (e: Exception) {
            // Never let scheduling crash the caller.
        }
    }

    /** Stop the watchdog chain (user turned recording off). */
    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        try {
            am.cancel(pendingIntent(context))
        } catch (e: Exception) {
            // ignore
        }
    }

    /**
     * If recording is wanted but the service is not running, start it.
     * Needs the location permission; without it there is nothing legal
     * to start, and the next app open will ask again.
     */
    fun ensureRunning(context: Context) {
        if (!wanted(context)) return
        if (TripRecordService.isRunning()) return
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            TripRecordService.start(context)
        } catch (e: Exception) {
            // Background foreground-service start can be refused by the
            // system (Android 12+ without a battery exemption). The next
            // watchdog firing — or the next app start — retries.
        }
    }
}

/**
 * One watchdog firing: restart the recording service if it died, then
 * re-arm the chain. Does nothing at all when the user has switched
 * auto-record off.
 */
class RecordWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!RecordWatchdog.wanted(context)) return
        RecordWatchdog.ensureRunning(context)
        RecordWatchdog.schedule(context)
    }
}
