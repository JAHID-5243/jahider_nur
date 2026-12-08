package com.jahid.jahidernur

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.View
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.lang.ref.WeakReference
import java.util.Locale
import org.json.JSONObject

/**
 * Jahider Noor — a simple full-screen WebView wrapper.
 * The whole app UI is the bundled index.html in assets, so the app opens
 * instantly with its own icon and no browser chrome. Internet is used only
 * for the OpenStreetMap tiles and the Leaflet library on the map page.
 *
 * It also exposes a small native bridge to the page as `NoorNative`:
 *  - speak(text, lang)   -> the phone's own TextToSpeech engine
 *  - startAutoRecord()   -> start the GPS trip-recording foreground service
 *  - stopAutoRecord()    -> stop it
 *  - isAutoRecording()   -> whether it is currently running
 *  - setHourlyAlerts(on) -> hourly road-situation notifications (see
 *                           HourlyAlerts); asks for the Android 13+
 *                           notification permission when switched on
 *  - isHourlyAlerts()    -> whether hourly alerts are on
 *  - setRoutine(json)    -> the duty routine {dutyStart, dutyEnd, offDay}
 *                           the alert hours are derived from
 * Recorded GPS trips are pushed back into the page by calling
 * window.NoorOnTrips(jsonArrayString).
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    // TextToSpeech state. The engine initialises asynchronously, so
    // utterances requested before it is ready are queued and flushed later.
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val pendingSpeech = mutableListOf<Pair<String, String>>()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        activeActivity = WeakReference(this)

        webView = WebView(this)
        setContentView(webView)

        val s: WebSettings = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.setGeolocationEnabled(true)
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.mediaPlaybackRequiresUserGesture = false
        // Keep the page laid out like a phone page, not a shrunk desktop page
        s.useWideViewPort = false
        s.loadWithOverviewMode = false
        s.builtInZoomControls = false
        s.displayZoomControls = false

        // The native bridge must be registered before the page loads.
        webView.addJavascriptInterface(NoorBridge(), "NoorNative")

        webView.webViewClient = object : WebViewClient() {
            // Keep link taps inside the app instead of opening a browser.
            // (External http(s) links still load in the WebView; the page
            // itself only links out to openstreetmap.org directions.)
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    view?.loadUrl(url)
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // Hand the page any GPS trips recorded in earlier sessions.
                pushTripsToPage()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            // The map page asks for the phone's location through the
            // browser geolocation API. Ask Android for permission first,
            // then answer the page's prompt.
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    callback?.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1001)
                }
            }
        }

        // Hide the system status bar for a real full-screen app feel
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN

        restoreAutoRecord()

        // v3.8: keep the auto-record watchdog chain armed while the user
        // wants recording on, so a service killed by the phone's battery
        // management is restarted within ~15 minutes (see RecordWatchdog).
        if (RecordWatchdog.wanted(this)) RecordWatchdog.schedule(this)

        // Hourly alerts survive via the alarm chain + boot receiver, but
        // re-arm here too in case alarms were cleared (e.g. app update).
        if (HourlyAlerts.isOn(this)) HourlyAlerts.scheduleNext(this)

        webView.loadUrl("file:///android_asset/index.html")
    }

    // ------------------------------------------------------------------
    // JavaScript bridge: NoorNative
    // ------------------------------------------------------------------

    inner class NoorBridge {

        @JavascriptInterface
        fun speak(text: String, lang: String) {
            if (text.isBlank()) return
            mainHandler.post { speakQueued(text, lang) }
        }

        @JavascriptInterface
        fun startAutoRecord() {
            mainHandler.post { requestAutoRecord() }
        }

        @JavascriptInterface
        fun stopAutoRecord() {
            mainHandler.post { disableAutoRecord() }
        }

        @JavascriptInterface
        fun isAutoRecording(): Boolean = TripRecordService.isRunning()

        @JavascriptInterface
        fun setHourlyAlerts(on: Boolean) {
            mainHandler.post {
                if (on) enableHourlyAlerts() else disableHourlyAlerts()
            }
        }

        @JavascriptInterface
        fun isHourlyAlerts(): Boolean = HourlyAlerts.isOn(this@MainActivity)

        @JavascriptInterface
        fun setRoutine(json: String) {
            mainHandler.post { saveRoutine(json) }
        }
    }

    // ------------------------------------------------------------------
    // TextToSpeech
    // ------------------------------------------------------------------

    private fun speakQueued(text: String, lang: String) {
        ensureTts()
        if (ttsReady) {
            speakNow(text, lang)
        } else {
            synchronized(pendingSpeech) { pendingSpeech.add(text to lang) }
        }
    }

    private fun ensureTts() {
        if (tts != null) return
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                val queued: List<Pair<String, String>> = synchronized(pendingSpeech) {
                    val copy = pendingSpeech.toList()
                    pendingSpeech.clear()
                    copy
                }
                queued.forEach { (text, lang) -> speakNow(text, lang) }
            }
        }
    }

    private fun speakNow(text: String, lang: String) {
        val engine = tts ?: return
        engine.setLanguage(localeFor(engine, lang))
        engine.speak(
            text,
            TextToSpeech.QUEUE_ADD,
            null,
            "noor-" + System.currentTimeMillis()
        )
    }

    /**
     * Map a page language code ("bn", "en", "ar", "hi", "ml", "ur", "tl",
     * "zh", or a full locale like "bn-BD" / "en_US") to a Locale the TTS
     * engine can actually speak. If the exact language is unavailable,
     * fall back through the bare language to Locale.US — never fail silently.
     */
    private fun localeFor(engine: TextToSpeech, lang: String): Locale {
        val cleaned = lang.trim().replace('_', '-')
        if (cleaned.isNotEmpty()) {
            val full = Locale.forLanguageTag(cleaned)
            if (engine.isLanguageAvailable(full) >= TextToSpeech.LANG_AVAILABLE) {
                return full
            }
            val shortCode = cleaned.substringBefore('-').lowercase(Locale.ROOT)
            if (shortCode.isNotEmpty() && shortCode != cleaned.lowercase(Locale.ROOT)) {
                val short = Locale(shortCode)
                if (engine.isLanguageAvailable(short) >= TextToSpeech.LANG_AVAILABLE) {
                    return short
                }
            }
        }
        return Locale.US
    }

    // ------------------------------------------------------------------
    // GPS auto-record control
    // ------------------------------------------------------------------

    /** Called when the page turns auto-record on. Asks for permission first if needed. */
    private fun requestAutoRecord() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            enableAutoRecord()
        } else {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQ_AUTO_RECORD
            )
        }
    }

    private fun enableAutoRecord() {
        prefs.edit().putBoolean(KEY_AUTO_RECORD, true).apply()
        TripRecordService.start(this)
        // v3.8: arm the watchdog that revives the service if the phone's
        // battery management kills it, and (once) ask for the battery
        // optimisation exemption that makes killing far less likely.
        RecordWatchdog.schedule(this)
        maybeRequestBatteryExemption()
    }

    private fun disableAutoRecord() {
        prefs.edit().putBoolean(KEY_AUTO_RECORD, false).apply()
        TripRecordService.stop(this)
        RecordWatchdog.cancel(this)
    }

    /**
     * v3.8: ask (once only) to exempt the app from battery optimisation.
     * HONOR/MagicOS aggressively kills background services that are not
     * exempt, which is what kept switching GPS auto-record off by itself.
     * The exemption also lets the watchdog restart the foreground service
     * from the background on Android 12+. Declining is fine — recording
     * still works, the watchdog just retries when it can.
     */
    private fun maybeRequestBatteryExemption() {
        if (prefs.getBoolean(KEY_BATT_EXEMPT_ASKED, false)) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            prefs.edit().putBoolean(KEY_BATT_EXEMPT_ASKED, true).apply()
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            // Some OEM builds block the system dialog; recording still works.
        }
    }

    /** On app start, restart recording if the user left it on last time. */
    private fun restoreAutoRecord() {
        if (!prefs.getBoolean(KEY_AUTO_RECORD, false)) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            TripRecordService.start(this)
        } else {
            // The choice is remembered but permission is gone (e.g. revoked
            // in Settings). Ask once; if denied, recording simply stays off.
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ),
                REQ_AUTO_RECORD
            )
        }
    }

    // ------------------------------------------------------------------
    // Hourly road alerts
    // ------------------------------------------------------------------

    /** Called when the page turns hourly alerts on. Asks for the Android 13+ notification permission first if needed. */
    private fun enableHourlyAlerts() {
        prefs.edit().putBoolean(KEY_HOURLY_ALERTS, true).apply()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATIONS
            )
        }
        HourlyAlerts.scheduleNext(this)
    }

    private fun disableHourlyAlerts() {
        prefs.edit().putBoolean(KEY_HOURLY_ALERTS, false).apply()
        HourlyAlerts.cancel(this)
    }

    /**
     * The page pushes the duty routine as JSON:
     * {"dutyStart":"10:00","dutyEnd":"00:00","offDay":0} (offDay uses the
     * JS getDay() convention: 0 = Sunday). Bad or missing values fall back
     * to the defaults, never crash. The alert window is computed from
     * these prefs at every firing; the schedule is re-armed anyway so the
     * chain always reflects the latest state.
     */
    private fun saveRoutine(json: String) {
        try {
            val obj = JSONObject(json)
            val start = obj.optString("dutyStart", HourlyAlerts.DEFAULT_DUTY_START)
            val end = obj.optString("dutyEnd", HourlyAlerts.DEFAULT_DUTY_END)
            val off = obj.optInt("offDay", HourlyAlerts.DEFAULT_OFF_DAY)
            val editor = prefs.edit()
            // Store only values that parse as HH:mm; otherwise keep defaults.
            if (start.trim().split(":").size == 2) {
                editor.putString(KEY_DUTY_START, start.trim())
            }
            if (end.trim().split(":").size == 2) {
                editor.putString(KEY_DUTY_END, end.trim())
            }
            if (off in 0..6) editor.putInt(KEY_OFF_DAY, off)
            editor.apply()
            if (HourlyAlerts.isOn(this)) HourlyAlerts.scheduleNext(this)
        } catch (e: Exception) {
            // Malformed JSON from the page: keep the previous routine.
        }
    }

    // ------------------------------------------------------------------
    // Pushing recorded trips into the page
    // ------------------------------------------------------------------

    fun pushTripsToPage() {
        if (!::webView.isInitialized) return
        val json = TripStore.tripsJsonString(this)
        // Embed the JSON as a single-quoted JS string literal.
        val escaped = json
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "\\n")
            .replace("\r", "")
        val js = "if (window.NoorOnTrips) { window.NoorOnTrips('" + escaped + "'); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    // ------------------------------------------------------------------
    // Activity plumbing
    // ------------------------------------------------------------------

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            pendingGeoCallback?.invoke(pendingGeoOrigin, granted, false)
            pendingGeoOrigin = null
            pendingGeoCallback = null
        } else if (requestCode == REQ_AUTO_RECORD) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) {
                enableAutoRecord()
            } else {
                // Denied: recording simply stays off.
                prefs.edit().putBoolean(KEY_AUTO_RECORD, false).apply()
            }
        } else if (requestCode == REQ_NOTIFICATIONS) {
            // Granted or denied, the alert chain is already armed. If the
            // permission was denied, HourlyAlerts.postAlert simply stays
            // silent until the user allows notifications in Settings.
        }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        if (activeActivity?.get() === this) {
            activeActivity = null
        }
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
            // ignore
        }
        tts = null
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val PREFS_NAME = "noor_native_prefs"
        const val KEY_AUTO_RECORD = "auto_record_on"
        const val KEY_BATT_EXEMPT_ASKED = "batt_exempt_asked"
        const val KEY_HOURLY_ALERTS = "hourly_alerts_on"
        const val KEY_DUTY_START = "routine_duty_start"
        const val KEY_DUTY_END = "routine_duty_end"
        const val KEY_OFF_DAY = "routine_off_day"
        private const val REQ_AUTO_RECORD = 1002
        private const val REQ_NOTIFICATIONS = 1003

        private var activeActivity: WeakReference<MainActivity>? = null

        /** Called by TripRecordService when a new trip has been saved. */
        fun pushTripsToActivePage() {
            activeActivity?.get()?.pushTripsToPage()
        }
    }
}
