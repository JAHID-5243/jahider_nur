package com.jahid.jahidernur

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Stores the GPS trips recorded by [TripRecordService] as a JSON array in
 * a private file in the app's internal storage (noor_gps_trips.json).
 *
 * Each trip object looks like:
 * {"road":"GPS","fromArea":"GPS 25.346, 55.421","toArea":"GPS 25.204, 55.271",
 *  "date":"2026-12-07","time":"08:15","minutes":42}
 *
 * The page receives the whole array through window.NoorOnTrips(json).
 */
object TripStore {

    private const val FILE_NAME = "noor_gps_trips.json"

    @Synchronized
    fun loadTrips(context: Context): JSONArray {
        return try {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return JSONArray()
            val text = file.readText()
            if (text.isBlank()) JSONArray() else JSONArray(text)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    @Synchronized
    fun appendTrip(context: Context, trip: JSONObject) {
        try {
            val all = loadTrips(context)
            all.put(trip)
            File(context.filesDir, FILE_NAME).writeText(all.toString())
        } catch (e: Exception) {
            // If the write fails there is nothing sensible to recover here;
            // the trip is simply not kept.
        }
    }

    fun tripsJsonString(context: Context): String = loadTrips(context).toString()
}
