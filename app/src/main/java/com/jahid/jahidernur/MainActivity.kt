package com.jahid.jahidernur

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
    }

    private fun disableAutoRecord() {
        prefs.edit().putBoolean(KEY_AUTO_RECORD, false).apply()
        TripRecordService.stop(this)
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
        private const val REQ_AUTO_RECORD = 1002

        private var activeActivity: WeakReference<MainActivity>? = null

        /** Called by TripRecordService when a new trip has been saved. */
        fun pushTripsToActivePage() {
            activeActivity?.get()?.pushTripsToPage()
        }
    }
}
