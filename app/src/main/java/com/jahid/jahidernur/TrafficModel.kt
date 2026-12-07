package com.jahid.jahidernur

import java.util.Calendar

/**
 * The Traffic Agent's road model — a compact Kotlin copy of the SAME
 * pattern model used by the Jahider Noor page (index.html) and the
 * desktop Traffic Agent, so the hourly phone notifications agree with
 * what the app itself shows:
 *
 *  - free-flow minutes: E11 = 25, E311 = 35, E611 = 45
 *  - hourly jam pattern per route & direction as keypoint factors
 *    (hour-of-day -> multiplier of free-flow), linearly interpolated
 *  - morning peak Sharjah->Dubai (SD) 06:30-09:30, evening peak
 *    Dubai->Sharjah (DS) 17:00-20:30
 *  - Friday lighter (excess x 0.45), Sat/Sun much lighter (excess x 0.15),
 *    late night free-flow
 *
 * Pattern only — the personal-trip blending lives in the page, which owns
 * the trip store. If the page's tables ever change, update these too.
 */
object TrafficModel {

    enum class Dir { SD, DS }

    val ROUTES: List<String> = listOf("E11", "E311", "E611")

    private val FREE_FLOW: Map<String, Int> = mapOf(
        "E11" to 25, "E311" to 35, "E611" to 45
    )

    fun freeFlow(route: String): Int = FREE_FLOW[route] ?: 30

    // Keypoints: pairs of (hour, factor). Same numbers as the page's KP.
    private val KP: Map<Dir, Map<String, Array<DoubleArray>>> = mapOf(
        Dir.SD to mapOf(
            "E11" to arrayOf(
                doubleArrayOf(0.0, 1.0), doubleArrayOf(5.0, 1.02), doubleArrayOf(6.0, 1.15),
                doubleArrayOf(6.5, 1.5), doubleArrayOf(7.5, 2.5), doubleArrayOf(8.0, 2.6),
                doubleArrayOf(8.5, 2.45), doubleArrayOf(9.0, 2.32), doubleArrayOf(9.5, 1.98),
                doubleArrayOf(10.0, 1.55), doubleArrayOf(11.0, 1.25), doubleArrayOf(13.0, 1.15),
                doubleArrayOf(16.0, 1.2), doubleArrayOf(17.5, 1.45), doubleArrayOf(19.0, 1.4),
                doubleArrayOf(20.5, 1.2), doubleArrayOf(22.0, 1.05), doubleArrayOf(24.0, 1.0)
            ),
            "E311" to arrayOf(
                doubleArrayOf(0.0, 1.0), doubleArrayOf(5.0, 1.02), doubleArrayOf(6.0, 1.12),
                doubleArrayOf(6.5, 1.35), doubleArrayOf(7.5, 1.85), doubleArrayOf(8.0, 1.95),
                doubleArrayOf(9.0, 1.8), doubleArrayOf(9.5, 1.6), doubleArrayOf(10.0, 1.4),
                doubleArrayOf(11.0, 1.2), doubleArrayOf(13.0, 1.12), doubleArrayOf(16.0, 1.18),
                doubleArrayOf(17.5, 1.35), doubleArrayOf(19.0, 1.3), doubleArrayOf(20.5, 1.15),
                doubleArrayOf(22.0, 1.03), doubleArrayOf(24.0, 1.0)
            ),
            "E611" to arrayOf(
                doubleArrayOf(0.0, 1.0), doubleArrayOf(5.0, 1.01), doubleArrayOf(6.0, 1.08),
                doubleArrayOf(6.5, 1.2), doubleArrayOf(7.5, 1.35), doubleArrayOf(8.0, 1.38),
                doubleArrayOf(9.0, 1.32), doubleArrayOf(9.5, 1.25), doubleArrayOf(10.0, 1.18),
                doubleArrayOf(11.0, 1.12), doubleArrayOf(13.0, 1.08), doubleArrayOf(16.0, 1.1),
                doubleArrayOf(17.5, 1.2), doubleArrayOf(19.0, 1.18), doubleArrayOf(20.5, 1.08),
                doubleArrayOf(22.0, 1.02), doubleArrayOf(24.0, 1.0)
            )
        ),
        Dir.DS to mapOf(
            "E11" to arrayOf(
                doubleArrayOf(0.0, 1.0), doubleArrayOf(5.0, 1.02), doubleArrayOf(6.5, 1.2),
                doubleArrayOf(8.0, 1.3), doubleArrayOf(9.5, 1.22), doubleArrayOf(11.0, 1.15),
                doubleArrayOf(13.0, 1.12), doubleArrayOf(15.0, 1.25), doubleArrayOf(16.5, 1.7),
                doubleArrayOf(17.5, 2.6), doubleArrayOf(18.0, 3.6), doubleArrayOf(18.5, 3.4),
                doubleArrayOf(19.5, 2.6), doubleArrayOf(20.5, 1.8), doubleArrayOf(21.5, 1.35),
                doubleArrayOf(22.5, 1.12), doubleArrayOf(24.0, 1.0)
            ),
            "E311" to arrayOf(
                doubleArrayOf(0.0, 1.0), doubleArrayOf(5.0, 1.02), doubleArrayOf(6.5, 1.15),
                doubleArrayOf(8.0, 1.25), doubleArrayOf(9.5, 1.18), doubleArrayOf(11.0, 1.12),
                doubleArrayOf(13.0, 1.1), doubleArrayOf(15.0, 1.2), doubleArrayOf(16.5, 1.5),
                doubleArrayOf(17.5, 1.85), doubleArrayOf(18.0, 2.0), doubleArrayOf(18.5, 1.95),
                doubleArrayOf(19.5, 1.7), doubleArrayOf(20.5, 1.4), doubleArrayOf(21.5, 1.2),
                doubleArrayOf(22.5, 1.08), doubleArrayOf(24.0, 1.0)
            ),
            "E611" to arrayOf(
                doubleArrayOf(0.0, 1.0), doubleArrayOf(5.0, 1.01), doubleArrayOf(6.5, 1.08),
                doubleArrayOf(8.0, 1.12), doubleArrayOf(9.5, 1.1), doubleArrayOf(11.0, 1.08),
                doubleArrayOf(13.0, 1.06), doubleArrayOf(15.0, 1.1), doubleArrayOf(16.5, 1.18),
                doubleArrayOf(17.5, 1.24), doubleArrayOf(18.0, 1.22), doubleArrayOf(18.5, 1.22),
                doubleArrayOf(19.5, 1.18), doubleArrayOf(20.5, 1.12), doubleArrayOf(21.5, 1.06),
                doubleArrayOf(22.5, 1.02), doubleArrayOf(24.0, 1.0)
            )
        )
    )

    private fun factorAt(kp: Array<DoubleArray>, h: Double): Double {
        if (h <= kp[0][0]) return kp[0][1]
        for (i in 1 until kp.size) {
            if (h <= kp[i][0]) {
                val h0 = kp[i - 1][0]
                val f0 = kp[i - 1][1]
                val h1 = kp[i][0]
                val f1 = kp[i][1]
                return f0 + (f1 - f0) * (h - h0) / (h1 - h0)
            }
        }
        return kp[kp.size - 1][1]
    }

    /** Pattern minutes for one route/direction at the moment in [cal]. */
    fun patternMins(route: String, dir: Dir, cal: Calendar): Int {
        val table = KP[dir]?.get(route) ?: return freeFlow(route)
        val h = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0
        var f = factorAt(table, h)
        // Calendar.DAY_OF_WEEK: Sunday=1..Saturday=7 -> JS getDay(): Sunday=0..Saturday=6
        val dow = cal.get(Calendar.DAY_OF_WEEK) - 1
        if (dow == 0 || dow == 6) {
            f = 1.0 + (f - 1.0) * 0.15 // weekend: much lighter
        } else if (dow == 5) {
            f = 1.0 + (f - 1.0) * 0.45 // Friday: lighter
        }
        return Math.round(freeFlow(route) * f).toInt()
    }

    /** All three routes at [cal] for [dir], best (fastest) first. */
    fun estimates(dir: Dir, cal: Calendar): List<Pair<String, Int>> =
        ROUTES.map { it to patternMins(it, dir, cal) }.sortedBy { it.second }

    /**
     * Morning plan: the latest departure (minutes since midnight on
     * [dayCal]'s date) that still arrives by [dutyStartMin], and the route
     * that allows it. Searches at most 4 hours back; null if none works.
     */
    fun leaveBy(dutyStartMin: Int, dayCal: Calendar): Pair<String, Int>? {
        var best: Pair<String, Int>? = null
        for (route in ROUTES) {
            var t = dutyStartMin - 1
            val floor = maxOf(0, dutyStartMin - 240)
            while (t >= floor) {
                val dep = dayCal.clone() as Calendar
                dep.set(Calendar.HOUR_OF_DAY, t / 60)
                dep.set(Calendar.MINUTE, t % 60)
                dep.set(Calendar.SECOND, 0)
                dep.set(Calendar.MILLISECOND, 0)
                if (t + patternMins(route, Dir.SD, dep) <= dutyStartMin) {
                    if (best == null || t > best.second) best = route to t
                    break
                }
                t--
            }
        }
        return best
    }
}
