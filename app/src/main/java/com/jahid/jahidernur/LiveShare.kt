package com.jahid.jahidernur

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Live-location targets and their Firebase writes (v4.6).
 *
 * WHY THIS EXISTS: up to v4.5 the WebView page itself wrote the driver's
 * position to Firebase (fetch + watchPosition in JS). Android throttles
 * and kills WebView work as soon as the app is backgrounded or the
 * screen turns off — exactly the state a driver's phone is in — so
 * customers watched a frozen "I am here" dot that never moved (the
 * 2026-12-09 demo in front of the GM). Food-delivery apps survive this
 * because a native foreground service owns the GPS and the network
 * writes. From v4.6 that service is [TripRecordService]; this object is
 * the shared state between the page (via the NoorNative bridge) and
 * the service:
 *
 *  - The page hands over the active targets as a JSON array —
 *    [{id, kind:"me"|"stop", name, stopLat, stopLng, ahead, etaMin,
 *    lang}] — through NoorNative.setLiveTargets, and removes a single
 *    one through NoorNative.clearLiveTarget (a finished delivery, or
 *    the personal session switched off). The list is persisted in
 *    SharedPreferences ([KEY_LIVE_TARGETS]) so the service can read it
 *    with the activity gone.
 *  - [TripRecordService] calls [writeAll] on its own GPS fixes; the
 *    actual HTTP runs on a single background executor, and the target
 *    list is re-read at execution time so a target cleared a moment
 *    ago is never written again.
 *  - Node payloads are field-for-field what the viewer page
 *    (jahid-5243.github.io/noor-live) already reads — the same fields
 *    the page's own JS writes produced in v4.1:
 *      "me"   -> {kind:"me", name, lat, lng, speedKmh, ts}
 *                plus, ONLY while a delivery run is active (v4.7),
 *                the target's optional delivery fields passed
 *                through untouched: nextName, nextLat, nextLng,
 *                remaining, etaMin — so the personal link shows the
 *                same delivery picture as a customer link. Absent
 *                in the target → absent in the node.
 *      "stop" -> {kind:"delivery", driverLat, driverLng, speedKmh, ts,
 *                 stopName, stopLat, stopLng, ahead, etaMins, lang,
 *                 done:false}
 *    The terminal "done" payload is NOT written from here — the page
 *    still writes it itself on completion, then clears the target.
 *
 * A failed write is silent by design: the next GPS fix retries, and a
 * customer simply keeps seeing the last known position meanwhile.
 */
object LiveShare {

    const val KEY_LIVE_TARGETS = "live_targets_json"

    private const val FB_BASE = "https://jahider-noor-live-default-rtdb.firebaseio.com"

    /** Serialises the HTTP writes so nodes land in fix order. */
    private val writer = Executors.newSingleThreadExecutor()

    private fun prefs(context: Context) =
        context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)

    /** The persisted target list (empty when nothing is being shared). */
    fun targets(context: Context): JSONArray {
        val raw = prefs(context).getString(KEY_LIVE_TARGETS, null) ?: return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    fun hasTargets(context: Context): Boolean = targets(context).length() > 0

    /**
     * Replace the whole target list (the page calls this on every
     * lifecycle change: personal live on/off, run start, stop done,
     * run end, language change). Entries without a usable id are
     * dropped. A non-empty list starts the foreground service — the
     * service must run whenever targets exist, even with auto-record
     * OFF. An empty list stops the service unless auto-record wants it.
     */
    fun setTargets(context: Context, jsonArrayString: String) {
        val parsed = try {
            JSONArray(jsonArrayString)
        } catch (e: Exception) {
            JSONArray()
        }
        val clean = JSONArray()
        for (i in 0 until parsed.length()) {
            val o = parsed.optJSONObject(i) ?: continue
            if (o.optString("id").isNotEmpty()) clean.put(o)
        }
        prefs(context).edit().putString(KEY_LIVE_TARGETS, clean.toString()).apply()
        if (clean.length() > 0) {
            try {
                TripRecordService.start(context)
            } catch (e: Exception) {
                // Foreground-service start refused (background limits):
                // the targets are saved, and the next app open or
                // auto-record start picks them up.
            }
        } else {
            maybeStopService(context)
        }
    }

    /** Remove ONE target (delivery done / personal session off). */
    fun clearTarget(context: Context, id: String) {
        if (id.isEmpty()) return
        val current = targets(context)
        val out = JSONArray()
        var removed = false
        for (i in 0 until current.length()) {
            val o = current.optJSONObject(i) ?: continue
            if (o.optString("id") == id) {
                removed = true
            } else {
                out.put(o)
            }
        }
        if (!removed) return
        prefs(context).edit().putString(KEY_LIVE_TARGETS, out.toString()).apply()
        if (out.length() == 0) maybeStopService(context)
    }

    /** The service only stops when nothing needs it any more. */
    private fun maybeStopService(context: Context) {
        val autoWanted = prefs(context).getBoolean(MainActivity.KEY_AUTO_RECORD, false)
        // v4.9: accident bang listening also keeps the service alive.
        if (!autoWanted && !hasTargets(context) &&
            !AccidentMonitor.bangEnabled(context)
        ) {
            try {
                TripRecordService.stop(context)
            } catch (e: Exception) {
                // ignore — stopping must never crash the caller
            }
        }
    }

    /**
     * Write every current target's node with one fresh fix. Called by
     * [TripRecordService] on its own location callbacks; the HTTP runs
     * on [writer], never on a location or UI thread, and never through
     * the WebView — the page may be hidden or destroyed.
     */
    fun writeAll(context: Context, lat: Double, lng: Double, speedKmh: Int?, heading: Float? = null) {
        val appContext = context.applicationContext
        writer.execute {
            // Re-read at execution time: a target cleared after this
            // write was queued must not be written again (it would
            // resurrect a node the page already closed with "done").
            val arr = targets(appContext)
            val ts = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val id = t.optString("id")
                if (id.isEmpty()) continue
                try {
                    patchNode(id, buildNode(t, lat, lng, speedKmh, ts, heading))
                } catch (e: Exception) {
                    // Offline / server hiccup: the next fix retries.
                }
            }
        }
    }

    /** The viewer-compatible node for one target + one fresh fix. */
    private fun buildNode(
        t: JSONObject,
        lat: Double,
        lng: Double,
        speedKmh: Int?,
        ts: Long,
        heading: Float? = null
    ): JSONObject {
        val node = JSONObject()
        val speedVal: Any = speedKmh ?: JSONObject.NULL
        if (t.optString("kind") == "stop") {
            node.put("kind", "delivery")
            node.put("driverLat", lat)
            node.put("driverLng", lng)
            node.put("speedKmh", speedVal)
            node.put("ts", ts)
            node.put("stopName", t.optString("name"))
            if (t.has("stopLat") && !t.isNull("stopLat")) {
                node.put("stopLat", t.optDouble("stopLat"))
            }
            if (t.has("stopLng") && !t.isNull("stopLng")) {
                node.put("stopLng", t.optDouble("stopLng"))
            }
            node.put(
                "ahead",
                if (t.has("ahead") && !t.isNull("ahead")) t.optInt("ahead") else JSONObject.NULL
            )
            node.put(
                "etaMins",
                if (t.has("etaMin") && !t.isNull("etaMin")) t.optInt("etaMin") else JSONObject.NULL
            )
            node.put("lang", t.optString("lang", "en"))
            node.put("done", false)
        } else {
            node.put("kind", "me")
            node.put("name", t.optString("name", "Jahid"))
            node.put("lat", lat)
            node.put("lng", lng)
            node.put("speedKmh", speedVal)
            node.put("ts", ts)
            // v4.7: pass the target's optional delivery fields
            // through (present only while a run is active); a field
            // absent or null in the target stays absent in the node,
            // so a plain "me" node is byte-for-byte the v4.6 shape.
            if (t.has("nextName") && !t.isNull("nextName")) {
                val nn = t.optString("nextName")
                if (nn.isNotEmpty()) node.put("nextName", nn)
            }
            if (t.has("nextLat") && !t.isNull("nextLat")) {
                node.put("nextLat", t.optDouble("nextLat"))
            }
            if (t.has("nextLng") && !t.isNull("nextLng")) {
                node.put("nextLng", t.optDouble("nextLng"))
            }
            if (t.has("remaining") && !t.isNull("remaining")) {
                node.put("remaining", t.optInt("remaining"))
            }
            if (t.has("etaMin") && !t.isNull("etaMin")) {
                node.put("etaMin", t.optInt("etaMin"))
            }
        }
        // v4.9: heading for the rotating red pickup marker, and the
        // driver's name/phone when the page put them in the target.
        if (heading != null && !heading.isNaN()) node.put("heading", heading.toDouble())
        val dn = t.optString("driverName"); if (dn.isNotEmpty()) node.put("driverName", dn)
        val dp = t.optString("driverPhone"); if (dp.isNotEmpty()) node.put("driverPhone", dp)
        return node
    }

    /**
     * PATCH-merge one node into /live/<id> (v4.9): merges one level,
     * so chat/feedback children written by the customer viewer and
     * page survive every GPS fix (a PUT wiped them). Keys absent
     * from the body are left alone. Throws on network/HTTP problem.
     */
    private fun patchNode(id: String, node: JSONObject) {
        val url = URL(FB_BASE + "/live/" + URLEncoder.encode(id, "UTF-8") + ".json")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PATCH"
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            val body = node.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("fb http $code")
        } finally {
            conn.disconnect()
        }
    }
}
