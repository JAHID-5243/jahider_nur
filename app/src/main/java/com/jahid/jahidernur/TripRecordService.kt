package com.jahid.jahidernur

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service behind the page's GPS auto-record switch.
 *
 * While it runs it listens to GPS/network location fixes, detects when a
 * real trip starts (movement sustained for a while) and ends (standing
 * still for about 5 minutes), and — for trips of at least 5 minutes and
 * 1 km — saves a trip record through [TripStore] and pushes the updated
 * trip list to the WebView page via MainActivity (window.NoorOnTrips).
 *
 * No external geocoding is used: the from/to areas are simply the rounded
 * start/end coordinates labelled "GPS".
 */
class TripRecordService : Service(), LocationListener {

    private var locationManager: LocationManager? = null

    // Trip-detection state
    private var lastLocation: Location? = null
    private var inTrip = false
    private var movingSinceMs = 0L
    private var candidateStart: Location? = null
    private var tripStart: Location? = null
    private var tripStartTimeMs = 0L
    private var tripDistanceM = 0f
    private var stationarySinceMs = 0L
    private var stationaryStartLoc: Location? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        startForegroundWithNotification()
        startListening()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // If the user turned auto-record off in the meantime, do not linger.
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(MainActivity.KEY_AUTO_RECORD, false)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            locationManager?.removeUpdates(this)
        } catch (e: Exception) {
            // ignore
        }
        locationManager = null
        running = false
        super.onDestroy()
    }

    /**
     * v3.8: if the user swipes the app away while auto-record is wanted,
     * re-arm the watchdog — its next firing restarts this service, so
     * recording survives instead of silently staying off.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (RecordWatchdog.wanted(this)) {
            RecordWatchdog.schedule(this)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------------
    // Foreground notification
    // ------------------------------------------------------------------

    private fun startForegroundWithNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Trip recording",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Shown while GPS auto trip recording is on"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // The channel-id Builder constructor only exists on API 26+;
        // minSdk is 24, so fall back to the plain constructor below that.
        val builder: Notification.Builder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }

        val notification: Notification = builder
            .setContentTitle("Jahider Noor")
            .setContentText("GPS auto trip recording is on")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // ------------------------------------------------------------------
    // Location listening
    // ------------------------------------------------------------------

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            // Permission was revoked while the service was meant to run.
            stopSelf()
            return
        }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager = lm
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, MIN_TIME_MS, MIN_DISTANCE_M, this)
        } catch (e: Exception) {
            // GPS provider may be unavailable; network provider below may still work.
        }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, MIN_TIME_MS, MIN_DISTANCE_M, this)
        } catch (e: Exception) {
            // ignore
        }
    }

    override fun onLocationChanged(location: Location) {
        val now = if (location.time > 0) location.time else System.currentTimeMillis()
        val prev = lastLocation

        // Speed in m/s: trust the fix's own speed when present, otherwise
        // derive it from the distance since the previous fix.
        val speed: Float = when {
            location.hasSpeed() -> location.speed
            prev != null -> {
                val dtSec = (now - fixTime(prev)) / 1000f
                if (dtSec > 0f) prev.distanceTo(location) / dtSec else 0f
            }
            else -> 0f
        }

        if (inTrip) {
            // Accumulate distance, ignoring implausible GPS jumps.
            if (prev != null) {
                val segment = prev.distanceTo(location)
                if (segment <= MAX_SEGMENT_M) tripDistanceM += segment
            }
            if (speed < STATIONARY_SPEED_MS) {
                if (stationarySinceMs == 0L) {
                    stationarySinceMs = now
                    stationaryStartLoc = location
                }
                if (now - stationarySinceMs >= STATIONARY_END_MS) {
                    endTrip(stationarySinceMs)
                }
            } else {
                stationarySinceMs = 0L
                stationaryStartLoc = null
            }
        } else {
            if (speed >= MOVING_SPEED_MS) {
                if (movingSinceMs == 0L) {
                    movingSinceMs = now
                    candidateStart = location
                }
                if (now - movingSinceMs >= MOVE_CONFIRM_MS) {
                    beginTrip()
                }
            } else {
                movingSinceMs = 0L
                candidateStart = null
            }
        }

        lastLocation = location
    }

    override fun onProviderEnabled(provider: String) {
        // Nothing special: fixes resume on their own.
    }

    override fun onProviderDisabled(provider: String) {
        // Nothing special: the other provider may still deliver fixes.
    }

    // ------------------------------------------------------------------
    // Trip lifecycle
    // ------------------------------------------------------------------

    private fun beginTrip() {
        val start = candidateStart ?: lastLocation ?: return
        inTrip = true
        tripStart = start
        tripStartTimeMs = fixTime(start)
        tripDistanceM = 0f
        stationarySinceMs = 0L
        stationaryStartLoc = null
        movingSinceMs = 0L
        candidateStart = null
    }

    private fun endTrip(endTimeMs: Long) {
        val start = tripStart
        val end = stationaryStartLoc ?: lastLocation
        val startTimeMs = tripStartTimeMs
        val durationMs = endTimeMs - startTimeMs
        val distanceM = tripDistanceM

        // Reset state first so a bad record can never wedge the detector.
        inTrip = false
        tripStart = null
        tripStartTimeMs = 0L
        tripDistanceM = 0f
        stationarySinceMs = 0L
        stationaryStartLoc = null

        if (start == null || end == null) return
        if (durationMs < MIN_TRIP_MS || distanceM < MIN_TRIP_DISTANCE_M) return

        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
        val record = JSONObject()
        record.put("road", "GPS")
        record.put("fromArea", areaLabel(start))
        record.put("toArea", areaLabel(end))
        record.put("date", dateFmt.format(Date(startTimeMs)))
        record.put("time", timeFmt.format(Date(startTimeMs)))
        record.put("minutes", (durationMs / 60000L).toInt())

        TripStore.appendTrip(this, record)
        // If the WebView is alive, hand the page the updated trip list.
        MainActivity.pushTripsToActivePage()
    }

    private fun fixTime(loc: Location): Long =
        if (loc.time > 0) loc.time else System.currentTimeMillis()

    private fun areaLabel(loc: Location): String =
        String.format(Locale.US, "GPS %.3f, %.3f", loc.latitude, loc.longitude)

    companion object {
        private const val CHANNEL_ID = "trip_record"
        private const val NOTIFICATION_ID = 2001

        private const val MIN_TIME_MS = 20_000L          // ~20 s between fixes
        private const val MIN_DISTANCE_M = 25f           // or 25 m moved
        private const val MOVING_SPEED_MS = 1.5f         // ~5.4 km/h
        private const val STATIONARY_SPEED_MS = 0.5f     // ~1.8 km/h
        private const val MOVE_CONFIRM_MS = 45_000L      // movement sustained 45 s
        private const val STATIONARY_END_MS = 300_000L   // still for 5 min = trip over
        private const val MIN_TRIP_MS = 300_000L         // keep trips >= 5 min
        private const val MIN_TRIP_DISTANCE_M = 1000f    // and >= 1 km
        private const val MAX_SEGMENT_M = 3000f          // ignore GPS jumps

        @Volatile
        var running: Boolean = false
            private set

        fun isRunning(): Boolean = running

        fun start(context: Context) {
            val intent = Intent(context, TripRecordService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TripRecordService::class.java))
        }
    }
}
