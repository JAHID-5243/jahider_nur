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
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
 *
 * v4.6: this service ALSO owns live-location sharing. While the page has
 * handed over live targets (see [LiveShare]), a second, faster location
 * listener feeds [maybeWriteLive], which writes each target's Firebase
 * node natively — so customer tracking keeps moving with the app
 * backgrounded and the screen off, where the old page-JS writes died.
 * The service stays alive while EITHER auto-record is wanted OR at
 * least one live target exists.
 *
 * v4.9: this service ALSO hosts the Accident Alert monitors (see
 * [AccidentMonitor], ported from the HK app): an accelerometer
 * impact listener (>= 4.5 g) and the extreme-bang microphone
 * thread. Both only trigger while DRIVING — speed >= ~15 km/h seen
 * within the last 2 minutes, or live targets active — so a dropped
 * phone at home or a loud bang in the warehouse never raises a
 * false alert. Bang listening switched on is a third reason for
 * the service to stay alive.
 */
class TripRecordService : Service(), LocationListener, SensorEventListener {

    private var locationManager: LocationManager? = null

    // Trip-detection state. @Volatile: the bang-monitor thread reads
    // the last fix through the position lambda (v4.9).
    @Volatile private var lastLocation: Location? = null
    private var inTrip = false
    private var movingSinceMs = 0L
    private var candidateStart: Location? = null
    private var tripStart: Location? = null
    private var tripStartTimeMs = 0L
    private var tripDistanceM = 0f
    private var stationarySinceMs = 0L
    private var stationaryStartLoc: Location? = null

    // Live-sharing state (v4.6): a dedicated faster listener plus the
    // cadence bookkeeping for the native Firebase writes.
    private var liveListenerRegistered = false
    @Volatile private var lastLiveFix: Location? = null

    // Accident Alert state (v4.9): accelerometer registration guard
    // and the last moment the phone was seen driving fast enough
    // for the impact/bang gate. @Volatile: the gate is also read
    // from the bang-monitor thread.
    private var sensorRegistered = false
    @Volatile private var lastDrivingMs = 0L
    // Foreground types currently claimed (0 = not started yet,
    // -1 = pre-Android-10 plain startForeground).
    private var foregroundTypes = 0
    private var lastLiveWriteMs = 0L
    private var lastLiveWriteLoc: Location? = null

    private val liveLocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onLiveFix(location)
        }

        override fun onProviderEnabled(provider: String) {
            // Nothing special: fixes resume on their own.
        }

        override fun onProviderDisabled(provider: String) {
            // Nothing special: the other provider may still deliver fixes.
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        startForegroundWithNotification()
        startListening()
        syncLiveListener()
        startAccidentMonitors()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Stay alive while ANY job needs the service: auto-record
        // (the user's saved choice), live sharing (≥1 target), or
        // accident bang listening (v4.9). Only when none is wanted
        // should the service linger no longer.
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val autoWanted = prefs.getBoolean(MainActivity.KEY_AUTO_RECORD, false)
        if (!autoWanted && !LiveShare.hasTargets(this) &&
            !AccidentMonitor.bangEnabled(this)
        ) {
            stopSelf()
            return START_NOT_STICKY
        }
        // setLiveTargets starts this service when the first target
        // appears; a (re)start is our cue to re-check the listener.
        syncLiveListener()
        // v4.9: a (re)start is also how bang listening picks up a
        // freshly granted RECORD_AUDIO permission — refresh the
        // foreground types (microphone) and the monitors, both
        // idempotent.
        startForegroundWithNotification(onlyIfTypeChanged = true)
        startAccidentMonitors()
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            locationManager?.removeUpdates(this)
        } catch (e: Exception) {
            // ignore
        }
        try {
            locationManager?.removeUpdates(liveLocationListener)
        } catch (e: Exception) {
            // ignore
        }
        liveListenerRegistered = false
        locationManager = null
        // v4.9: accident monitors stop with the service.
        try {
            (getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                ?.unregisterListener(this)
        } catch (e: Exception) {
            // ignore
        }
        sensorRegistered = false
        AccidentMonitor.stopSoundMonitor()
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

    /**
     * The foreground types this service should claim right now.
     * v4.9: accident bang listening needs the microphone type on
     * Android 14+; only claim it when bang listening is on AND
     * RECORD_AUDIO is granted — claiming it without permission
     * would crash the start. -1 before Android 10 (no types).
     */
    private fun desiredForegroundTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        if (Build.VERSION.SDK_INT >= 34 &&
            AccidentMonitor.bangEnabled(this) &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }

    private fun startForegroundWithNotification(onlyIfTypeChanged: Boolean = false) {
        val types = desiredForegroundTypes()
        // A plain (re)start with the same types needs no new
        // startForeground call — setLiveTargets restarts this
        // service on every lifecycle change.
        if (onlyIfTypeChanged && types == foregroundTypes) return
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

        // v4.6: the notification names the job the service is actually
        // doing — live sharing when that is the only reason it runs.
        val autoWanted = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(MainActivity.KEY_AUTO_RECORD, false)
        val noteText = when {
            autoWanted -> "GPS auto trip recording is on"
            LiveShare.hasTargets(this) -> "Live location sharing is on"
            AccidentMonitor.bangEnabled(this) -> "Accident alert listening is on"
            else -> "GPS auto trip recording is on"
        }

        val notification: Notification = builder
            .setContentTitle("Jahider Noor")
            .setContentText(noteText)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(NOTIFICATION_ID, notification, types)
                foregroundTypes = types
            } catch (e: Exception) {
                // Mic type refused (e.g. background restart on
                // Android 14): fall back to location-only so trip
                // recording / live sharing never die for the mic.
                // foregroundTypes stays location-only, so a later
                // foreground (re)start retries the mic type.
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
                foregroundTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
            foregroundTypes = -1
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

        // v4.9: remember when we were last clearly driving, for
        // the accident impact/bang gate.
        if (speed * 3.6f >= DRIVING_SPEED_KMH) {
            lastDrivingMs = System.currentTimeMillis()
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

        // v4.6: the trip-recording fixes double as live-share fixes —
        // and each one re-checks whether the live listener should be
        // registered (targets can appear/disappear while we run).
        syncLiveListener()
        val kmh: Int? = when {
            location.hasSpeed() -> Math.round(location.speed * 3.6f)
            prev != null -> Math.round(speed * 3.6f)
            else -> null
        }
        maybeWriteLive(location, kmh)
    }

    // ------------------------------------------------------------------
    // Live sharing (v4.6): native Firebase writes from THIS service
    // ------------------------------------------------------------------

    /**
     * Register the faster live listener while at least one live target
     * exists; unregister it when the last target goes away (auto-record
     * keeps its own slower listener either way). Cheap to call often:
     * it only touches the LocationManager on an actual change.
     */
    private fun syncLiveListener() {
        val want = LiveShare.hasTargets(this)
        if (want == liveListenerRegistered) return
        val lm = locationManager ?: return
        if (want) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            try {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    LIVE_MIN_TIME_MS,
                    LIVE_MIN_DISTANCE_M,
                    liveLocationListener
                )
            } catch (e: Exception) {
                // GPS provider may be unavailable; network below may work.
            }
            try {
                lm.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    LIVE_MIN_TIME_MS,
                    LIVE_MIN_DISTANCE_M,
                    liveLocationListener
                )
            } catch (e: Exception) {
                // ignore
            }
            liveListenerRegistered = true
        } else {
            try {
                lm.removeUpdates(liveLocationListener)
            } catch (e: Exception) {
                // ignore
            }
            liveListenerRegistered = false
            lastLiveFix = null
            lastLiveWriteLoc = null
            lastLiveWriteMs = 0L
        }
    }

    /** One fix from the dedicated live listener. */
    private fun onLiveFix(location: Location) {
        val prev = lastLiveFix
        val kmh: Int? = when {
            location.hasSpeed() -> Math.round(location.speed * 3.6f)
            prev != null -> {
                val dtSec = (fixTime(location) - fixTime(prev)) / 1000f
                if (dtSec > 0f) Math.round(prev.distanceTo(location) / dtSec * 3.6f) else null
            }
            else -> null
        }
        // v4.9: live fixes count for the accident gate too — they
        // arrive faster than the trip-recording fixes on a run.
        if (kmh != null && kmh >= DRIVING_SPEED_KMH) {
            lastDrivingMs = System.currentTimeMillis()
        }
        lastLiveFix = location
        maybeWriteLive(location, kmh)
    }

    /**
     * The write cadence: publish at most once every ~8 s, or sooner
     * when the driver moved ≥20 m since the last write — frequent
     * enough for a customer to watch the dot move, gentle enough for
     * the free database and the phone's battery. No targets = no
     * writes, ever. The HTTP itself runs inside [LiveShare.writeAll]
     * on its own executor; nothing here touches the WebView, so the
     * writes happen with the screen off and the page destroyed.
     */
    private fun maybeWriteLive(location: Location, speedKmh: Int?) {
        if (!LiveShare.hasTargets(this)) return
        val now = System.currentTimeMillis()
        val lastLoc = lastLiveWriteLoc
        val due = lastLoc == null ||
            now - lastLiveWriteMs >= LIVE_WRITE_MIN_INTERVAL_MS ||
            lastLoc.distanceTo(location) >= LIVE_WRITE_MIN_MOVE_M
        if (!due) return
        lastLiveWriteMs = now
        lastLiveWriteLoc = Location(location)
        LiveShare.writeAll(this, location.latitude, location.longitude, speedKmh, if (location.hasBearing()) location.bearing else null)
    }

    override fun onProviderEnabled(provider: String) {
        // Nothing special: fixes resume on their own.
    }

    override fun onProviderDisabled(provider: String) {
        // Nothing special: the other provider may still deliver fixes.
    }

    // ------------------------------------------------------------------
    // Accident Alert (v4.9): impact sensor + extreme-bang mic
    // monitor, hosted while this service runs. Both only trigger
    // while DRIVING (recent speed, or live targets active) so a
    // dropped phone at home or a loud bang in the warehouse never
    // raises a false alert.
    // ------------------------------------------------------------------

    private fun drivingGate(): Boolean {
        if (LiveShare.hasTargets(this)) return true
        val last = lastDrivingMs
        return last > 0L &&
            System.currentTimeMillis() - last <= DRIVING_GATE_WINDOW_MS
    }

    /** Idempotent: safe to call on every (re)start. */
    private fun startAccidentMonitors() {
        if (!sensorRegistered) {
            try {
                val sm = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                val accel = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                if (sm != null && accel != null) {
                    sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME)
                    sensorRegistered = true
                }
            } catch (e: Exception) {
                // No accelerometer: bang + voice + manual SOS remain.
            }
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            AccidentMonitor.startSoundMonitor(
                this,
                gate = { drivingGate() },
                position = {
                    val f = lastLocation ?: lastLiveFix
                    if (f != null) f.latitude to f.longitude else null to null
                }
            )
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || event.sensor?.type != Sensor.TYPE_ACCELEROMETER) return
        val v = event.values
        if (v == null || v.size < 3) return
        val g = AccidentMonitor.gForce(v[0], v[1], v[2])
        if (g >= AccidentMonitor.IMPACT_G && drivingGate()) {
            val f = lastLocation ?: lastLiveFix
            AccidentMonitor.trigger(
                this, "impact",
                f?.latitude, f?.longitude
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // Nothing to do.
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

        // Live sharing (v4.6): the dedicated listener asks for a fix
        // every ~5 s / 10 m; writes are then throttled to ≥8 s apart
        // or ≥20 m moved, whichever comes first.
        private const val LIVE_MIN_TIME_MS = 5_000L
        private const val LIVE_MIN_DISTANCE_M = 10f
        private const val LIVE_WRITE_MIN_INTERVAL_MS = 8_000L
        private const val LIVE_WRITE_MIN_MOVE_M = 20f

        // Accident Alert gate (v4.9): driving means speed >=
        // ~15 km/h seen within the last 2 minutes (a crash stops
        // the car, so the gate must remember the speed from just
        // before it), or live targets active.
        private const val DRIVING_SPEED_KMH = 15f
        private const val DRIVING_GATE_WINDOW_MS = 120_000L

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
