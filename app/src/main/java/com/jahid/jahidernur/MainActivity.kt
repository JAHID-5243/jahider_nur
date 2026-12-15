package com.jahid.jahidernur

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.telephony.SmsManager
import android.view.View
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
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
 *  - stopSpeak()         -> stop the TTS engine mid-utterance (v4.3)
 *  - startVoiceInput(tag)-> one spoken question via SpeechRecognizer
 *                           (v4.3); the result is pushed to the page as
 *                           window.NoorOnVoiceText(text), failures as
 *                           window.NoorOnVoiceError(code)
 *  - fetchArticle(url)   -> download one news article's page on a
 *                           background thread and extract its text
 *                           (v4.5); the text is pushed to the page as
 *                           window.NoorOnArticleText(text), failures as
 *                           window.NoorOnArticleError()
 *  - setLiveTargets(json)-> the active live-location targets (v4.6);
 *                           the GPS foreground service then writes
 *                           those Firebase nodes ITSELF, so customer
 *                           tracking keeps moving with the app
 *                           backgrounded and the screen off — page JS
 *                           writes died in that state (see LiveShare)
 *  - clearLiveTarget(id) -> drop one live target (delivery done /
 *                           personal session off) (v4.6)
 *  - startAutoRecord()   -> start the GPS trip-recording foreground service
 *  - stopAutoRecord()    -> stop it
 *  - isAutoRecording()   -> whether it is currently running
 *  - isAutoRecordWanted()-> the user's saved auto-record choice (v3.9)
 *  - getSharedLocation() -> coordinates from a shared map link (v3.9),
 *                           or "" — later arrivals are pushed to the
 *                           page as window.NoorOnSharedLocation(json)
 *  - setHourlyAlerts(on) -> hourly road-situation notifications (see
 *                           HourlyAlerts); asks for the Android 13+
 *                           notification permission when switched on
 *  - isHourlyAlerts()    -> whether hourly alerts are on
 *  - setRoutine(json)    -> the duty routine {dutyStart, dutyEnd, offDay}
 *                           the alert hours are derived from
 *  - openUrl(url)        -> open an http(s) link in the system browser
 *                           (v4.9, e.g. the update APK download)
 *  - Accident Alert (v4.9, ported from the HK app): getPendingSos() /
 *    clearPendingSos(), smsPermissionState() / requestSmsPermission() /
 *    sendSms(number, text), voiceSosState() / setVoiceSos(on) (the
 *    continuous "Accident, help me" listener; heard text is pushed as
 *    window.NoorOnVoiceHeard(text)), setBangMonitor(on, sensitivity) /
 *    bangState() / soundLevel() / resetSoundHold() (see
 *    [AccidentMonitor]); permission answers are pushed as
 *    window.NoorOnSosPermission(), impact/bang triggers as
 *    window.NoorOnSosTrigger(json)
 * Recorded GPS trips are pushed back into the page by calling
 * window.NoorOnTrips(jsonArrayString).
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    // v3.9 (FIX C): coordinates from a location shared by another app
    // (geo: / Google Maps link), as a JSON string for the page; empty
    // until one arrives. pageLoaded gates the direct JS push — before
    // that, the page picks the value up via getSharedLocation().
    @Volatile private var sharedLocJson: String = ""
    @Volatile private var pageLoaded = false

    // TextToSpeech state. The engine initialises asynchronously, so
    // utterances requested before it is ready are queued and flushed later.
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val pendingSpeech = mutableListOf<Pair<String, String>>()

    // Voice input state (v4.3). Only ONE listening session at a time;
    // the recognizer is created per session and destroyed afterwards.
    // pendingVoiceLang remembers the requested language while the
    // RECORD_AUDIO permission dialog is on screen.
    private var speechRecognizer: SpeechRecognizer? = null
    private var voiceListening = false
    private var pendingVoiceLang: String? = null

    // Accident Alert Voice SOS state (v4.9). A SEPARATE recognizer
    // from the one-shot voice input above: this one loops in the
    // foreground while the driver has it on, listening for the SOS
    // phrase. voiceSosWanted is the user's on/off choice;
    // voiceSosPausedForInput marks a temporary pause while a
    // one-shot voice-input session owns the mic (one mic, one
    // listener), after which listening resumes on its own.
    private var voiceSosRecognizer: SpeechRecognizer? = null
    private var voiceSosWanted = false
    private var voiceSosPausedForInput = false

    // v5.1 SMS sent-result tracking: sendId -> [partsLeft, firstErrorCode].
    // The page is told the REAL result (ok / no service / radio off / ...)
    // instead of a false "sent" the moment the radio accepts the message.
    private val smsPending = mutableMapOf<Int, IntArray>()
    private var smsSendSeq = 0
    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val id = intent?.getIntExtra(EXTRA_SMS_ID, -1) ?: -1
            var done: Int? = null
            synchronized(smsPending) {
                val st = smsPending[id] ?: return
                if (resultCode != Activity.RESULT_OK && st[1] == 0) st[1] = resultCode
                st[0]--
                if (st[0] <= 0) { smsPending.remove(id); done = st[1] }
            }
            val err = done ?: return
            if (err == 0) {
                Log.i(TAG, "SMS sent OK (id=$id)")
                pushSmsResult("ok")
            } else {
                Log.e(TAG, "SMS send failed (id=$id, resultCode=$err)")
                pushSmsResult(smsErrorName(err))
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        activeActivity = WeakReference(this)

        // v3.9 (FIX C): if the app was opened from a shared location
        // link, extract the coordinates now (page picks them up later).
        handleSharedIntent(intent)
        // v4.9: opened from the accident-alert notification? The page
        // is not loaded yet, so it picks the pending flag up via
        // getPendingSos() on load; this only covers a live page.
        handleSosIntent(intent)
        // v4.9: Voice SOS is not listening in a fresh activity, so a
        // stale "voice owns the mic" flag (process killed while it
        // was on) must not keep the bang monitor paused forever.
        // v5.2: sound/voice accident reaction OFF by default
        // (one-time upgrade migration; More toggles can re-enable).
        AccidentMonitor.forceSoundVoiceOffForV52(this)
        AccidentMonitor.setVoiceActive(this, false)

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
            // Keep ordinary link taps inside the app instead of opening
            // a browser — EXCEPT links that belong to another app
            // (WhatsApp share links, tel:, geo:, …): those are handed to
            // Android via an intent (see openExternalLink), because the
            // WebView cannot load non-http(s) schemes itself. Before
            // v4.2 a WhatsApp share tap died here: the page's
            // https://wa.me/ link redirects to whatsapp://send, the old
            // client let the WebView try to load that scheme, and the
            // user got "net::ERR_UNKNOWN_URL_SCHEME".
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url != null && isExternalAppLink(url)) {
                    openExternalLink(url)
                    return true
                }
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    view?.loadUrl(url)
                    return true
                }
                return false
            }

            // Modern Android calls this variant; funnel it through the
            // same logic so both entry points behave identically.
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                return shouldOverrideUrlLoading(view, url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                // Hand the page any GPS trips recorded in earlier sessions.
                pushTripsToPage()
                // …and a shared location, if the app was opened from one.
                pushSharedLocationToPage()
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
        restoreLiveShare()
        restoreBangMonitor()

        // v3.8: keep the auto-record watchdog chain armed while the user
        // wants recording on, so a service killed by the phone's battery
        // management is restarted within ~15 minutes (see RecordWatchdog).
        if (RecordWatchdog.wanted(this)) RecordWatchdog.schedule(this)

        // Hourly alerts survive via the alarm chain + boot receiver, but
        // re-arm here too in case alarms were cleared (e.g. app update).
        if (HourlyAlerts.isOn(this)) HourlyAlerts.scheduleNext(this)

        // v5.1: listen for real SMS sent results.
        val smsFilter = IntentFilter(ACTION_SMS_SENT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(smsSentReceiver, smsFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(smsSentReceiver, smsFilter)
        }

        webView.loadUrl("file:///android_asset/index.html")
    }

    // ------------------------------------------------------------------
    // External-app links (v4.2): WhatsApp & friends leave via intents
    // ------------------------------------------------------------------

    /**
     * True for links that belong to another app rather than to a web
     * page: the whatsapp: scheme, wa.me share links (wa.me answers with
     * a redirect to whatsapp://send, which is the hop that used to kill
     * the share buttons), and the tel: / mailto: / geo: / sms: /
     * intent: schemes. Ordinary http(s) is NOT external — it keeps
     * loading inside the app exactly as before.
     */
    private fun isExternalAppLink(url: String): Boolean {
        val uri = try {
            Uri.parse(url)
        } catch (e: Exception) {
            return false
        }
        if (uri.host?.lowercase(Locale.ROOT) == "wa.me") return true
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        return scheme == "whatsapp" || scheme == "tel" || scheme == "mailto" ||
            scheme == "geo" || scheme == "sms" || scheme == "intent"
    }

    /**
     * Hand an external-app link to Android: a plain ACTION_VIEW intent,
     * except intent:// links, which need Intent.parseUri to become the
     * intent they describe. Every failure (no app installed that can
     * take the link, a malformed link) is swallowed — the WebView just
     * stays on the current page instead of crashing or showing an
     * error page.
     */
    private fun openExternalLink(url: String) {
        try {
            val intent = if (url.startsWith("intent:")) {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
            }
            startActivity(intent)
        } catch (e: Exception) {
            // No handler app (e.g. WhatsApp not installed): stay put.
        }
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

        /** v4.3: stop speaking right now (the news read-aloud stop). */
        @JavascriptInterface
        fun stopSpeak() {
            mainHandler.post { stopSpeaking() }
        }

        /**
         * v4.3: listen for ONE spoken question. langTag is a BCP-47 tag
         * chosen by the page from its current language (bn-BD, en-US,
         * ar-AE, hi-IN, ml-IN, ur-PK, fil-PH, zh-CN). The heard text is
         * pushed back as window.NoorOnVoiceText(text); any failure as
         * window.NoorOnVoiceError(code) — the page never fakes a
         * question that was not actually heard.
         */
        @JavascriptInterface
        fun startVoiceInput(langTag: String) {
            mainHandler.post { beginVoiceInput(langTag) }
        }

        /**
         * v4.5: fetch one news article's page and extract its text, so
         * the agent can read the FULL story aloud (the RSS feed carries
         * only headlines). The download runs on a background thread —
         * never the UI thread — and the result is pushed back as
         * window.NoorOnArticleText(text); any failure (network, HTTP
         * error, too little real text) as window.NoorOnArticleError().
         */
        @JavascriptInterface
        fun fetchArticle(url: String) {
            Thread { fetchArticleInBackground(url) }.start()
        }

        /**
         * v4.6: hand the foreground service the live-location targets
         * ([{id, kind:"me"|"stop", name, stopLat, stopLng, ahead,
         * etaMin, lang}]). From here the SERVICE writes the Firebase
         * nodes from its own GPS fixes — no page JS involved, so the
         * writes survive the app being backgrounded with the screen
         * off. An empty array clears all targets. Bridge methods run
         * on a background thread, which is where the (tiny) JSON parse
         * and the service start belong anyway.
         */
        @JavascriptInterface
        fun setLiveTargets(jsonArrayString: String) {
            LiveShare.setTargets(this@MainActivity, jsonArrayString)
        }

        /** v4.6: drop ONE live target (delivery done / session off). */
        @JavascriptInterface
        fun clearLiveTarget(id: String) {
            LiveShare.clearTarget(this@MainActivity, id)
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

        /**
         * v3.9: the user's SAVED auto-record choice (persisted
         * auto_record_on flag), as opposed to the momentary service
         * state. The page switch follows this, so the switch no longer
         * flips off by itself when the phone kills the service.
         */
        @JavascriptInterface
        fun isAutoRecordWanted(): Boolean = prefs.getBoolean(KEY_AUTO_RECORD, false)

        /**
         * v3.9 (FIX C): the shared-location coordinates waiting for the
         * page, as {"lat":..,"lng":..} — or "" when none. The page asks
         * once on load; later arrivals are pushed via
         * window.NoorOnSharedLocation instead.
         */
        @JavascriptInterface
        fun getSharedLocation(): String = sharedLocJson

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

        /**
         * v4.9: open a web link in the system browser (Chrome). The
         * WebView cannot download/install an APK itself, so the
         * update banner hands the APK URL out through an ACTION_VIEW
         * intent; Android then asks the driver to tap Install, as
         * required for sideloads. http(s) only — the page can never
         * launch other schemes through this door.
         */
        @JavascriptInterface
        fun openUrl(url: String) {
            val u = url.trim()
            if (!u.startsWith("https://") && !u.startsWith("http://")) return
            mainHandler.post { openExternalLink(u) }
        }

        /** v5.0: keep screen on while driving a run/navigation (same as HK). */
        @JavascriptInterface
        fun keepScreenOn(on: Boolean) {
            mainHandler.post {
                try {
                    if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } catch (e: Exception) {
                    // Window already gone — nothing to keep on.
                }
            }
        }

        // ---- Accident Alert bridge (v4.9) ----

        /** Pending impact/bang trigger JSON, or "" (page polls on load). */
        @JavascriptInterface
        fun getPendingSos(): String = AccidentMonitor.pendingJson(this@MainActivity)

        @JavascriptInterface
        fun clearPendingSos() {
            AccidentMonitor.clearPending(this@MainActivity)
        }

        @JavascriptInterface
        fun smsPermissionState(): String =
            if (checkSelfPermission(Manifest.permission.SEND_SMS) ==
                PackageManager.PERMISSION_GRANTED) "granted" else "denied"

        @JavascriptInterface
        fun requestSmsPermission() {
            mainHandler.post {
                if (checkSelfPermission(Manifest.permission.SEND_SMS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQ_SMS)
                }
            }
        }

        /**
         * v5.1: open this app's App info page, where Android hides
         * "Allow restricted settings" (⋮ menu) for sideloaded apps —
         * without it the SMS Allow switch stays greyed out.
         */
        @JavascriptInterface
        fun openAppInfoSettings() {
            mainHandler.post {
                try {
                    val i = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + packageName)
                    )
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(i)
                } catch (e: Exception) {
                    Log.e(TAG, "openAppInfoSettings failed", e)
                }
            }
        }

        /**
         * Automatic family SMS after an alert (also used by the
         * v5.1 test-SMS button). Returns true only when the message
         * was QUEUED with the radio — the real result arrives via
         * window.NoorOnSmsResult(code): "ok", "no_service",
         * "radio_off", "null_pdu", "generic", "limit_exceeded" or
         * "error". Returns false when permission is missing — the
         * page then shows one-tap SMS/WhatsApp buttons instead
         * (honest fallback).
         */
        @JavascriptInterface
        fun sendSms(number: String, text: String): Boolean {
            val num = number.replace(Regex("[\\s\\-().]"), "")
            if (num.isEmpty() || text.isBlank()) return false
            if (checkSelfPermission(Manifest.permission.SEND_SMS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Log.e(TAG, "sendSms: SEND_SMS permission not granted")
                return false
            }
            return try {
                val sms: SmsManager = if (Build.VERSION.SDK_INT >= 31) {
                    getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
                }
                val parts = sms.divideMessage(text)
                val id = synchronized(smsPending) {
                    smsSendSeq++
                    smsPending[smsSendSeq] = intArrayOf(parts.size, 0)
                    smsSendSeq
                }
                val sentIntents = ArrayList<PendingIntent>(parts.size)
                for (idx in parts.indices) {
                    val i = Intent(ACTION_SMS_SENT).setPackage(packageName)
                    i.putExtra(EXTRA_SMS_ID, id)
                    i.putExtra(EXTRA_SMS_PART, idx)
                    sentIntents.add(
                        PendingIntent.getBroadcast(
                            this@MainActivity, id * 100 + idx, i,
                            PendingIntent.FLAG_UPDATE_CURRENT or
                                PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                }
                sms.sendMultipartTextMessage(num, null, parts, sentIntents, null)
                Log.i(TAG, "SMS queued to $num in ${parts.size} part(s), id=$id")
                true
            } catch (e: Exception) {
                Log.e(TAG, "sendSms failed", e)
                pushSmsResult("error")
                false
            }
        }

        @JavascriptInterface
        fun voiceSosState(): String = when {
            !SpeechRecognizer.isRecognitionAvailable(this@MainActivity) -> "unsupported"
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED -> "granted"
            else -> "denied"
        }

        /**
         * Turn Voice SOS listening on/off. Returns the resulting
         * state for the page: on / off / denied / unsupported.
         * Permission is asked in context (the More toggle).
         */
        @JavascriptInterface
        fun setVoiceSos(on: Boolean): String {
            if (!on) {
                mainHandler.post { stopVoiceSos() }
                return "off"
            }
            if (!SpeechRecognizer.isRecognitionAvailable(this@MainActivity)) {
                return "unsupported"
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                mainHandler.post {
                    requestPermissions(
                        arrayOf(Manifest.permission.RECORD_AUDIO), REQ_VOICE_SOS_MIC
                    )
                }
                return "denied"
            }
            mainHandler.post { startVoiceSos() }
            return "on"
        }

        @JavascriptInterface
        fun bangState(): String =
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED) "granted" else "denied"

        /**
         * Turn extreme-bang listening on/off (+ sensitivity). The
         * monitor thread itself lives in TripRecordService; here we
         * persist the choice, ask permission in context, and start
         * the service so it hosts the monitor (bang listening alone
         * keeps the service alive — see TripRecordService). Turning
         * it off stops the service only when neither auto-record
         * nor live sharing needs it.
         */
        @JavascriptInterface
        fun setBangMonitor(on: Boolean, sensitivity: String): String {
            AccidentMonitor.setBangEnabled(this@MainActivity, on, sensitivity)
            AccidentMonitor.resetHold()
            if (!on) {
                mainHandler.post { maybeStopServiceAfterBangOff() }
                return "off"
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                mainHandler.post {
                    requestPermissions(
                        arrayOf(Manifest.permission.RECORD_AUDIO), REQ_BANG_MIC
                    )
                }
                return "denied"
            }
            mainHandler.post { startTripServiceForBang() }
            return "on"
        }

        /** Live sound level JSON for the calibration meter. */
        @JavascriptInterface
        fun soundLevel(): String = AccidentMonitor.soundLevelJson(this@MainActivity)

        /** Clear the meter's held peak (calibration re-test). */
        @JavascriptInterface
        fun resetSoundHold() {
            AccidentMonitor.resetHold()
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

    /** v4.3: stop the current utterance and drop anything queued. */
    private fun stopSpeaking() {
        synchronized(pendingSpeech) { pendingSpeech.clear() }
        try {
            tts?.stop()
        } catch (e: Exception) {
            // Engine already gone — nothing to stop.
        }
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
    // Voice input (v4.3): one spoken question via SpeechRecognizer
    // ------------------------------------------------------------------

    /**
     * Entry point (main thread). Single-session guard first; then the
     * RECORD_AUDIO permission — if it is missing, ask for it and
     * remember the language; the permission result restarts the
     * session (or reports "no_permission" to the page).
     */
    private fun beginVoiceInput(langTag: String) {
        if (voiceListening) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingVoiceLang = langTag
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_VOICE)
            return
        }
        startListening(langTag)
    }

    private fun startListening(langTag: String) {
        if (voiceListening) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            pushVoiceError("unavailable")
            return
        }
        // v4.9: one mic, one listener — pause the Voice SOS loop
        // for this one-shot session (it resumes in endVoiceSession)
        // and keep the bang monitor paused while we listen.
        pauseVoiceSosForInput()
        AccidentMonitor.setVoiceActive(this, true)
        destroyRecognizer()
        val rec = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                endVoiceSession()
                if (text.isNotEmpty()) pushVoiceText(text) else pushVoiceError("no_match")
            }

            override fun onError(error: Int) {
                endVoiceSession()
                pushVoiceError(
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "no_permission"
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no_match"
                        else -> "error_$error"
                    }
                )
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, langTag)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        voiceListening = true
        try {
            rec.startListening(intent)
        } catch (e: Exception) {
            endVoiceSession()
            pushVoiceError("unavailable")
        }
    }

    /** End the current session (if any) and destroy its recognizer. */
    private fun endVoiceSession() {
        voiceListening = false
        destroyRecognizer()
        // v4.9: hand the mic back — bang monitoring may resume
        // unless Voice SOS is on, and a paused Voice SOS loop
        // restarts itself now that the one-shot session is over.
        if (!voiceSosWanted) AccidentMonitor.setVoiceActive(this, false)
        resumeVoiceSosAfterInput()
    }

    private fun destroyRecognizer() {
        try {
            speechRecognizer?.destroy()
        } catch (e: Exception) {
            // Already gone — destroying twice must never crash.
        }
        speechRecognizer = null
    }

    private fun pushVoiceText(text: String) {
        if (!::webView.isInitialized) return
        val js = "if (window.NoorOnVoiceText) { window.NoorOnVoiceText(" +
            JSONObject.quote(text) + "); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun pushVoiceError(code: String) {
        if (!::webView.isInitialized) return
        val js = "if (window.NoorOnVoiceError) { window.NoorOnVoiceError(" +
            JSONObject.quote(code) + "); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    // ------------------------------------------------------------------
    // Accident Alert Voice SOS (v4.9): continuous foreground
    // SpeechRecognizer listening for "Accident, help me, help me".
    // Heard text (partial results too, so a shouted phrase is caught
    // early) is pushed to the page as window.NoorOnVoiceHeard(text);
    // the page decides whether it is the SOS phrase. Foreground
    // only — Android does not allow background mic listening for
    // this; the impact + bang monitors in TripRecordService cover
    // screen-off. Separate recognizer from the one-shot voice
    // input above; the two never listen at the same time.
    // ------------------------------------------------------------------

    private fun startVoiceSos() {
        voiceSosWanted = true
        AccidentMonitor.setVoiceActive(this, true)
        if (voiceListening) {
            // A one-shot voice-input session owns the mic right now;
            // endVoiceSession resumes us when it finishes.
            voiceSosPausedForInput = true
            return
        }
        voiceSosPausedForInput = false
        if (voiceSosRecognizer == null) {
            voiceSosRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            voiceSosRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle?) {
                    val texts = results?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION
                    )
                    texts?.firstOrNull()?.let { pushVoiceHeard(it) }
                    restartVoiceSos(350)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val texts = partialResults?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION
                    )
                    // Partial results catch a shouted phrase early,
                    // before the driver finishes speaking.
                    texts?.firstOrNull()?.let { pushVoiceHeard(it) }
                }

                override fun onError(error: Int) {
                    // No-match / timeout are normal in a quiet cab:
                    // keep listening with a small backoff. A hard
                    // error (mic busy, permission) backs off longer.
                    val delay = if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    ) 400L else 2500L
                    restartVoiceSos(delay)
                }

                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        listenVoiceSosOnce()
    }

    private fun listenVoiceSosOnce() {
        if (!voiceSosWanted || voiceSosPausedForInput || voiceListening) return
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                )
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            }
            voiceSosRecognizer?.startListening(intent)
        } catch (e: Exception) {
            restartVoiceSos(2500)
        }
    }

    private fun restartVoiceSos(delayMs: Long) {
        if (!voiceSosWanted) return
        mainHandler.postDelayed({ listenVoiceSosOnce() }, delayMs)
    }

    private fun stopVoiceSos() {
        voiceSosWanted = false
        voiceSosPausedForInput = false
        AccidentMonitor.setVoiceActive(this, false)
        try { voiceSosRecognizer?.stopListening() } catch (e: Exception) { }
        try { voiceSosRecognizer?.cancel() } catch (e: Exception) { }
    }

    /** One-shot voice input is taking the mic: pause the SOS loop. */
    private fun pauseVoiceSosForInput() {
        if (!voiceSosWanted || voiceSosPausedForInput) return
        voiceSosPausedForInput = true
        try { voiceSosRecognizer?.stopListening() } catch (e: Exception) { }
        try { voiceSosRecognizer?.cancel() } catch (e: Exception) { }
    }

    /** One-shot voice input finished: resume the SOS loop if wanted. */
    private fun resumeVoiceSosAfterInput() {
        if (!voiceSosWanted || !voiceSosPausedForInput) return
        startVoiceSos()
    }

    private fun pushVoiceHeard(text: String) {
        if (!::webView.isInitialized || !pageLoaded) return
        val js = "if (window.NoorOnVoiceHeard) { window.NoorOnVoiceHeard(" +
            JSONObject.quote(text) + "); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    /** A SOS-related permission answer arrived: let the page re-render. */
    private fun pushSosPermission() {
        if (!::webView.isInitialized || !pageLoaded) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(
                    "if (window.NoorOnSosPermission) { window.NoorOnSosPermission(); }", null
                )
            }
        }
    }

    /** v5.1: real SMS sent result -> page (window.NoorOnSmsResult). */
    private fun pushSmsResult(code: String) {
        if (!::webView.isInitialized || !pageLoaded) return
        val js = "if (window.NoorOnSmsResult) { window.NoorOnSmsResult(" +
            JSONObject.quote(code) + "); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun smsErrorName(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_NO_SERVICE -> "no_service"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "radio_off"
        SmsManager.RESULT_ERROR_NULL_PDU -> "null_pdu"
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "limit_exceeded"
        else -> "generic"
    }

    /** Accident notification tapped / full-screen intent fired. */
    private fun handleSosIntent(intent: Intent?) {
        val json = intent?.getStringExtra(EXTRA_SOS) ?: return
        if (json.isEmpty()) return
        if (pageLoaded) pushSosToPage(json)
        // Before page load the page picks the pending flag up via
        // getPendingSos() on load — nothing else needed here.
    }

    private fun pushSosToPage(json: String) {
        if (!::webView.isInitialized) return
        val js = "if (window.NoorOnSosTrigger) { window.NoorOnSosTrigger(" +
            JSONObject.quote(json) + "); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    /**
     * v4.9: bang listening was left on — make sure TripRecordService
     * is hosting the monitors (it may have been killed, or never
     * started because auto-record and live sharing are both off).
     */
    private fun restoreBangMonitor() {
        if (!AccidentMonitor.bangEnabled(this)) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        startTripServiceForBang()
    }

    private fun startTripServiceForBang() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        try {
            TripRecordService.start(this)
        } catch (e: Exception) {
            // Start refused (background limits): the next app open
            // or auto-record start picks the monitors up.
        }
    }

    /** Bang switched off: stop the service if nothing else needs it. */
    private fun maybeStopServiceAfterBangOff() {
        val autoWanted = prefs.getBoolean(KEY_AUTO_RECORD, false)
        if (!autoWanted && !LiveShare.hasTargets(this)) {
            TripRecordService.stop(this)
        }
    }

    // ------------------------------------------------------------------
    // Article fetching (v4.5): the full news story, for read-aloud
    // ------------------------------------------------------------------

    /**
     * Background-thread worker for NoorBridge.fetchArticle. Downloads
     * the article page (following redirects, including the Google News
     * hop to the publisher), extracts the story text and pushes it to
     * the page. Anything short of ARTICLE_MIN_TEXT real characters is
     * reported as an error — the page then answers honestly instead of
     * reading menus or a paywall stub aloud.
     */
    private fun fetchArticleInBackground(startUrl: String) {
        val text = try {
            downloadArticleText(startUrl)
        } catch (e: Exception) {
            null
        }
        if (text != null && text.length >= ARTICLE_MIN_TEXT) {
            pushArticleText(text)
        } else {
            pushArticleError()
        }
    }

    /**
     * GET the page (mobile-browser User-Agent, 15 s timeouts, redirects
     * followed) and read at most ARTICLE_MAX_HTML characters of HTML.
     * Returns the extracted article text, or null on an HTTP error.
     */
    private fun downloadArticleText(startUrl: String): String? {
        val conn = URL(startUrl).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
            )
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml")
            if (conn.responseCode !in 200..299) return null
            val charset = charsetFor(conn.contentType)
            val sb = StringBuilder()
            conn.inputStream.bufferedReader(charset).use { reader ->
                val buf = CharArray(8192)
                while (sb.length < ARTICLE_MAX_HTML) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                }
            }
            return extractArticleText(sb.toString())
        } finally {
            conn.disconnect()
        }
    }

    /** The page's declared charset, or UTF-8 when absent/bogus. */
    private fun charsetFor(contentType: String?): Charset {
        val name = contentType
            ?.substringAfter("charset=", "")
            ?.trim()
            ?.trim('"')
            .orEmpty()
        if (name.isNotEmpty()) {
            try {
                return Charset.forName(name)
            } catch (e: Exception) {
                // A bogus charset name must not sink the fetch.
            }
        }
        return Charsets.UTF_8
    }

    /**
     * Pull the story out of raw HTML with no external libraries: drop
     * script/style/noscript blocks, take the text of every <p>…</p>,
     * strip the tags inside it, decode HTML entities, collapse
     * whitespace, and keep only paragraphs of 40+ characters (shorter
     * ones are menus, captions and ad labels). The joined text is
     * capped at ARTICLE_MAX_TEXT characters.
     */
    private fun extractArticleText(html: String): String {
        val noScripts = Regex("(?is)<(script|style|noscript)\\b[^>]*>.*?</\\1>")
            .replace(html, " ")
        val tagRe = Regex("(?is)<[^>]+>")
        val paras = mutableListOf<String>()
        var total = 0
        for (m in Regex("(?is)<p\\b[^>]*>(.*?)</p>").findAll(noScripts)) {
            var t = tagRe.replace(m.groupValues[1], " ")
            t = decodeHtmlEntities(t)
            t = t.replace(Regex("\\s+"), " ").trim()
            if (t.length >= 40) {
                paras.add(t)
                total += t.length
                if (total >= ARTICLE_MAX_TEXT) break
            }
        }
        var joined = paras.joinToString("\n")
        if (joined.length > ARTICLE_MAX_TEXT) {
            joined = joined.substring(0, ARTICLE_MAX_TEXT)
        }
        return joined
    }

    /** Common named entities + decimal/hex numeric character references. */
    private fun decodeHtmlEntities(s: String): String {
        var out = Regex("&#(\\d+);").replace(s) { m ->
            charRefOrEmpty(m.groupValues[1].toIntOrNull())
        }
        out = Regex("&#[xX]([0-9a-fA-F]+);").replace(out) { m ->
            charRefOrEmpty(m.groupValues[1].toIntOrNull(16))
        }
        return out
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&rsquo;", "’")
            .replace("&lsquo;", "‘")
            .replace("&rdquo;", "”")
            .replace("&ldquo;", "“")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")
            .replace("&amp;", "&")
    }

    private fun charRefOrEmpty(code: Int?): String {
        if (code == null || code !in 1..0x10FFFF || code in 0xD800..0xDFFF) return ""
        return try {
            String(Character.toChars(code))
        } catch (e: Exception) {
            ""
        }
    }

    private fun pushArticleText(text: String) {
        if (!::webView.isInitialized) return
        val js = "if (window.NoorOnArticleText) { window.NoorOnArticleText(" +
            JSONObject.quote(text) + "); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun pushArticleError() {
        if (!::webView.isInitialized) return
        val js = "if (window.NoorOnArticleError) { window.NoorOnArticleError(); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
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
        // The service also hosts live sharing (v4.6) and the
        // accident bang monitor (v4.9): only stop it when neither
        // still needs it.
        if (!LiveShare.hasTargets(this) && !AccidentMonitor.bangEnabled(this)) {
            TripRecordService.stop(this)
        }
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

    /**
     * v4.6: on app start, if live targets were left active (personal
     * live on, or a delivery run in progress) but the service is not
     * running — e.g. the phone killed it — start it again, so customer
     * tracking resumes instead of silently staying frozen. Needs the
     * location permission; without it there is nothing legal to start.
     */
    private fun restoreLiveShare() {
        if (!LiveShare.hasTargets(this)) return
        if (TripRecordService.isRunning()) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            try {
                TripRecordService.start(this)
            } catch (e: Exception) {
                // Start refused: the next setLiveTargets retries.
            }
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
    // Shared locations (v3.9, FIX C): geo: / Google Maps links
    // ------------------------------------------------------------------

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedIntent(intent)
        handleSosIntent(intent)
    }

    /** Parse a VIEW intent for coordinates; short links resolve async. */
    private fun handleSharedIntent(intent: Intent?) {
        if (intent == null || intent.action != Intent.ACTION_VIEW) return
        val data = intent.data ?: return
        val direct = extractLatLng(data.toString())
        if (direct != null) {
            setSharedLocation(direct.first, direct.second)
            return
        }
        val host = data.host ?: return
        if (host == "maps.app.goo.gl" || host == "goo.gl") {
            val shortUrl = data.toString()
            Thread {
                val resolved = resolveShortLink(shortUrl)
                val p = resolved?.let { extractLatLng(it) }
                if (p != null) {
                    runOnUiThread { setSharedLocation(p.first, p.second) }
                }
            }.start()
        }
        // Any failure is silent: the app simply opens normally.
    }

    private fun setSharedLocation(lat: Double, lng: Double) {
        if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return
        sharedLocJson = "{\"lat\":$lat,\"lng\":$lng}"
        if (pageLoaded) pushSharedLocationToPage()
    }

    private fun pushSharedLocationToPage() {
        if (!::webView.isInitialized || sharedLocJson.isEmpty()) return
        val js = "if (window.NoorOnSharedLocation) { window.NoorOnSharedLocation('" +
            sharedLocJson + "'); }"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(js, null)
            }
        }
    }

    /**
     * Pull a lat/lng pair out of a map link, in precision order:
     * Google "!3d<lat>!4d<lng>" data params, "@lat,lng" in the path,
     * a geo: URI body, then the q / query / destination / ll query
     * parameters (whose values may carry a label after the numbers).
     */
    private fun extractLatLng(url: String): Pair<Double, Double>? {
        val bang = Regex("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)").find(url)
        if (bang != null) {
            val p = validPair(bang.groupValues[1], bang.groupValues[2])
            if (p != null) return p
        }
        val at = Regex("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)").find(url)
        if (at != null) {
            val p = validPair(at.groupValues[1], at.groupValues[2])
            if (p != null) return p
        }
        if (url.startsWith("geo:")) {
            val body = url.substring(4).substringBefore("?").substringBefore(";")
            val p = parseLatLngPair(body)
            // geo:0,0?q=<real coords> is a common form — fall through to
            // the query parameters instead of accepting the 0,0 centre.
            if (p != null && !(p.first == 0.0 && p.second == 0.0)) return p
        }
        try {
            val uri = Uri.parse(url)
            for (key in listOf("q", "query", "destination", "ll")) {
                val v = uri.getQueryParameter(key)
                if (v != null) {
                    val p = parseLatLngPair(v)
                    if (p != null) return p
                }
            }
        } catch (e: Exception) {
            // Unparseable URI — no coordinates, nothing to do.
        }
        return null
    }

    private fun parseLatLngPair(s: String): Pair<Double, Double>? {
        val parts = s.split(",")
        if (parts.size < 2) return null
        return validPair(parts[0], parts[1])
    }

    private fun validPair(a: String, b: String): Pair<Double, Double>? {
        val lat = leadingDouble(a) ?: return null
        val lng = leadingDouble(b) ?: return null
        if (lat < -90.0 || lat > 90.0 || lng < -180.0 || lng > 180.0) return null
        return lat to lng
    }

    /** Leading numeric token of a string ("55.3 (Home)" -> 55.3). */
    private fun leadingDouble(s: String): Double? {
        val m = Regex("^-?\\d+(\\.\\d+)?").find(s.trim()) ?: return null
        return m.value.toDoubleOrNull()
    }

    /**
     * Follow a goo.gl short link by hand (no auto-redirect): read the
     * Location header hop by hop, up to 3 hops, and return the final
     * URL. Returns null on any network problem — silent fallback.
     */
    private fun resolveShortLink(startUrl: String): String? {
        var current = startUrl
        try {
            repeat(3) {
                val conn = URL(current).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android)")
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrEmpty()) return current
                    current = URL(URL(current), loc).toString()
                } else {
                    conn.disconnect()
                    return current
                }
            }
        } catch (e: Exception) {
            return null
        }
        return current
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
        } else if (requestCode == REQ_VOICE) {
            // v4.3: the page asked for one spoken question. Granted ->
            // start listening with the remembered language; denied ->
            // tell the page honestly (it shows the permission line).
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            val lang = pendingVoiceLang ?: "en-US"
            pendingVoiceLang = null
            if (granted) {
                mainHandler.post { startListening(lang) }
            } else {
                pushVoiceError("no_permission")
            }
        } else if (requestCode == REQ_NOTIFICATIONS) {
            // Granted or denied, the alert chain is already armed. If the
            // permission was denied, HourlyAlerts.postAlert simply stays
            // silent until the user allows notifications in Settings.
        } else if (requestCode == REQ_SMS) {
            pushSosPermission()
        } else if (requestCode == REQ_VOICE_SOS_MIC) {
            // Granted from the More toggle: start listening now and
            // let the page re-render its settings card.
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) mainHandler.post { startVoiceSos() }
            pushSosPermission()
        } else if (requestCode == REQ_BANG_MIC) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (granted) mainHandler.post { startTripServiceForBang() }
            pushSosPermission()
        }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        // v5.1: returning from App info / restricted-settings — let the
        // page re-render the SMS permission state right away.
        pushSosPermission()
    }

    override fun onDestroy() {
        try { unregisterReceiver(smsSentReceiver) } catch (e: Exception) { }
        if (activeActivity?.get() === this) {
            activeActivity = null
        }
        // v4.9: stop the Voice SOS loop first, so endVoiceSession
        // cannot resume it into a dying activity.
        stopVoiceSos()
        try { voiceSosRecognizer?.destroy() } catch (e: Exception) { }
        voiceSosRecognizer = null
        endVoiceSession()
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
        private const val REQ_VOICE = 1004
        // v4.9 Accident Alert (1001 is the geolocation prompt).
        private const val REQ_SMS = 1005
        private const val REQ_VOICE_SOS_MIC = 1006
        private const val REQ_BANG_MIC = 1007

        const val EXTRA_SOS = "noor_sos_trigger"

        // v5.1 SMS sent-result broadcast.
        private const val TAG = "JahiderNoor"
        private const val ACTION_SMS_SENT = "com.jahid.jahidernur.SMS_SENT"
        private const val EXTRA_SMS_ID = "noor_sms_id"
        private const val EXTRA_SMS_PART = "noor_sms_part"

        // v4.5 article fetching: raw-HTML read cap (~400 KB), extracted
        // text cap, and the minimum real text a page must yield before
        // it counts as a story at all.
        private const val ARTICLE_MAX_HTML = 400 * 1024
        private const val ARTICLE_MAX_TEXT = 7000
        private const val ARTICLE_MIN_TEXT = 300

        private var activeActivity: WeakReference<MainActivity>? = null

        /** Called by TripRecordService when a new trip has been saved. */
        fun pushTripsToActivePage() {
            activeActivity?.get()?.pushTripsToPage()
        }

        /** Impact/bang fired in the service: wake the page if alive. */
        fun pushSosTrigger(json: String) {
            val activity = activeActivity?.get() ?: return
            if (activity.pageLoaded) activity.pushSosToPage(json)
        }
    }
}
