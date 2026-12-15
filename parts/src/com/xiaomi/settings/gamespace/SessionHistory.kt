/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Every finished game session, kept on the device (device-protected storage, so
 * it is readable before the first unlock too). Feeds the Lobby and Statistics.
 * Written through AtomicFile: a crash in the middle never leaves a broken file.
 */
object SessionHistory {

    data class Session(
        val pkg: String,
        /** Wall clock, ms. */
        val start: Long,
        val durationMs: Long,
        /** -1 when unknown. */
        val avgFps: Int,
        /** Share of the session within the game's normal frame rate, -1 unknown. */
        val stablePercent: Int,
        val maxTempTenths: Int,
        /** Only measured on battery, -1 otherwise. */
        val avgMilliwatts: Int,
        val batteryDelta: Int,
        val engineTarget: Int,
        val engineCpuMhz: Int,
    ) {
        fun toJson() = JSONObject()
            .put("pkg", pkg).put("start", start).put("dur", durationMs)
            .put("fps", avgFps).put("stable", stablePercent).put("temp", maxTempTenths)
            .put("mw", avgMilliwatts).put("batt", batteryDelta)
            .put("engTarget", engineTarget).put("engCpu", engineCpuMhz)

        companion object {
            fun fromJson(o: JSONObject) = Session(
                pkg = o.getString("pkg"), start = o.getLong("start"), durationMs = o.getLong("dur"),
                avgFps = o.optInt("fps", -1), stablePercent = o.optInt("stable", -1),
                maxTempTenths = o.optInt("temp", Int.MIN_VALUE), avgMilliwatts = o.optInt("mw", -1),
                batteryDelta = o.optInt("batt", 0), engineTarget = o.optInt("engTarget", -1),
                engineCpuMhz = o.optInt("engCpu", -1),
            )
        }
    }

    data class GameTotals(
        val pkg: String,
        val playedMs: Long,
        val sessions: Int,
        val lastPlayed: Long,
        /** Weighted by time played, -1 unknown. */
        val avgFps: Int,
        val maxTempTenths: Int,
    )

    private const val TAG = "HanitaSessions"
    private const val FILE = "game_sessions.json"
    private const val MAX_SESSIONS = 500
    private val lock = Any()

    private fun file(context: Context) =
        AtomicFile(File(context.createDeviceProtectedStorageContext().filesDir, FILE))

    /** Newest first. */
    fun all(context: Context): List<Session> = synchronized(lock) {
        try {
            val text = String(file(context).readFully())
            val arr = JSONArray(text)
            (0 until arr.length()).mapNotNull {
                try { Session.fromJson(arr.getJSONObject(it)) } catch (e: Exception) { null }
            }.sortedByDescending { it.start }
        } catch (e: java.io.FileNotFoundException) {
            emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read the history", e)
            emptyList()
        }
    }

    fun add(context: Context, session: Session) = synchronized(lock) {
        val list = (listOf(session) + all(context)).take(MAX_SESSIONS)
        val f = file(context)
        val out = try { f.startWrite() } catch (e: Exception) {
            Log.e(TAG, "Cannot write the history", e)
            return@synchronized
        }
        try {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            out.write(arr.toString().toByteArray())
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            Log.e(TAG, "Cannot write the history", e)
        }
    }

    fun totalsByGame(sessions: List<Session>): Map<String, GameTotals> =
        sessions.groupBy { it.pkg }.mapValues { (pkg, list) ->
            val withFps = list.filter { it.avgFps > 0 }
            val fpsTime = withFps.sumOf { it.durationMs }
            GameTotals(
                pkg = pkg,
                playedMs = list.sumOf { it.durationMs },
                sessions = list.size,
                lastPlayed = list.maxOf { it.start + it.durationMs },
                avgFps = if (fpsTime > 0) (withFps.sumOf { it.avgFps * it.durationMs } / fpsTime).toInt() else -1,
                maxTempTenths = list.maxOf { it.maxTempTenths },
            )
        }

    /** Minutes played on each of the last [days] days, oldest first (today last). */
    fun minutesPerDay(sessions: List<Session>, days: Int, now: Long = System.currentTimeMillis()): IntArray {
        val out = IntArray(days)
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val todayStart = cal.timeInMillis
        val dayMs = 24 * 60 * 60 * 1000L
        sessions.forEach { s ->
            val idx = days - 1 - Math.floorDiv(todayStart - startOfDay(s.start), dayMs).toInt()
            if (idx in 0 until days) out[idx] += (s.durationMs / 60_000L).toInt()
        }
        return out
    }

    private fun startOfDay(t: Long) = Calendar.getInstance().apply {
        timeInMillis = t
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    /**
     * Stability without the FPS Engine: share of seconds at no less than 90 % of
     * what the game usually reaches (its 90th percentile). Loading screens count
     * against it only when they drag on.
     */
    fun stablePercent(fpsSamples: IntArray, count: Int): Int {
        if (count < 30) return -1
        val sorted = fpsSamples.copyOf(count).also { it.sort() }
        val p90 = sorted[(count * 9) / 10]
        if (p90 <= 0) return -1
        val ok = (0 until count).count { fpsSamples[it] >= p90 * 0.9 }
        return ok * 100 / count
    }
}
