/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Hanita FPS Engine: keeps a game at its frame rate target with the lowest CPU
 * ceiling that still holds it, so it runs cooler and uses less power.
 *
 * It talks to /dev/hanita_pacer, which only exists in the Hanita kernel. The
 * kernel aggregates our ceilings with everybody else's (PowerHAL, thermal) and
 * drops all of them as soon as the device is closed, so stopping the engine or
 * a crash of this process always leaves the system stock.
 *
 * Control loop, every [TICK_MS]:
 *  - FPS short of the target (or a hard stutter): give two steps back at once
 *    and wait [COOLDOWN_MS] before trying to lower again. If it happened right
 *    after a step down, that level is too low for this game: remember it.
 *  - FPS steady at the target for [HOLD_MS]: lower the ceiling one step.
 */
class FpsEngine(
    private val prefs: SharedPreferences,
    private val pkg: String,
    private val mode: Int,
    priority: Int,
) {
    private class Cluster(val cpu: Int, val hwMaxKhz: Int, val freqs: List<Int>) {
        /** Ceiling for a level; 0 = no ceiling. */
        fun ceilingKhz(level: Int): Int {
            if (level <= 0) return 0
            val want = (hwMaxKhz * RATIOS[level.coerceAtMost(RATIOS.lastIndex)]).toInt()
            val pick = freqs.filter { it <= want }.maxOrNull() ?: freqs.min()
            return maxOf(pick, MIN_CEILING_KHZ)
        }

        companion object {
            fun load(cpu: Int): Cluster? {
                val base = "/sys/devices/system/cpu/cpufreq/policy$cpu"
                val max = read("$base/cpuinfo_max_freq")?.trim()?.toIntOrNull() ?: return null
                val freqs = read("$base/scaling_available_frequencies")
                    ?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() }
                    ?.takeIf { it.isNotEmpty() } ?: return null
                return Cluster(cpu, max, freqs.sorted())
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val clusters = CLUSTERS.mapNotNull { Cluster.load(it) }
    private val tolerance = TOLERANCE[priority] ?: TOLERANCE.getValue(PRIORITY_BALANCE)
    private val maxLevel = MAX_LEVEL[priority] ?: MAX_LEVEL.getValue(PRIORITY_BALANCE)
    private val window = ArrayDeque<Int>()
    private val learnedKey = "engine_max_level_$pkg"

    private var dev: FileOutputStream? = null
    private var target = if (mode >= MIN_TARGET) mode else 0
    private var level = 0
    private var learnedMax = maxLevel
    private var lastChange = 0L
    private var lastStepDown = 0L
    private var cooldownUntil = 0L
    private var retargetRate = 0
    private var retargetTicks = 0

    // Session numbers
    private var statTicks = 0
    private var statOnTarget = 0
    private var bigCeilingSum = 0L

    data class Summary(val target: Int, val stablePercent: Int, val bigCeilingMhz: Int)

    val running get() = dev != null

    fun start(): Boolean {
        if (clusters.isEmpty()) {
            Log.w(TAG, "No cpufreq policies to drive")
            return false
        }
        dev = try {
            FileOutputStream(DEVICE)
        } catch (e: IOException) {
            Log.w(TAG, "Cannot open $DEVICE: ${e.message}")
            null
        } ?: return false
        // Give the remembered limit one more chance each session, the game may have changed.
        learnedMax = (prefs.getInt(learnedKey, maxLevel) + 1).coerceIn(1, maxLevel)
        lastChange = SystemClock.elapsedRealtime()
        Log.i(TAG, "Started for $pkg: mode=$mode target=$target maxLevel=$learnedMax")
        handler.post(tick)
        return true
    }

    /** Closing the device makes the kernel drop every ceiling. */
    fun stop() {
        handler.removeCallbacks(tick)
        try {
            dev?.close()
        } catch (e: IOException) {
            Log.w(TAG, "close failed", e)
        }
        dev = null
        prefs.edit().putInt(learnedKey, learnedMax).apply()
        Log.i(TAG, "Stopped for $pkg at level $level")
    }

    fun summary(): Summary? {
        if (statTicks < MIN_STAT_TICKS || target == 0) return null
        return Summary(
            target = target,
            stablePercent = statOnTarget * 100 / statTicks,
            bigCeilingMhz = (bigCeilingSum / statTicks / 1000).toInt(),
        )
    }

    private val tick = object : Runnable {
        override fun run() {
            if (dev == null) return
            readFps()?.let { step(it) }
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun step(fps: Int) {
        window.addLast(fps)
        while (window.size > WINDOW) window.removeFirst()
        if (window.size < WINDOW) return

        val avg = window.average()
        val low = window.min()
        val now = SystemClock.elapsedRealtime()

        detectTarget(avg)
        if (target == 0) return

        statTicks++
        if (fps >= target * ON_TARGET) statOnTarget++
        val big = clusters.last()
        bigCeilingSum += big.ceilingKhz(level).takeIf { it > 0 } ?: big.hwMaxKhz

        val short = avg < target * tolerance || low < target * STUTTER
        val steady = avg >= target * (tolerance + 0.02) && low >= target * STEADY_LOW

        when {
            short && level > 0 -> {
                if (now - lastStepDown < BLAME_MS) {
                    learnedMax = (level - 1).coerceAtLeast(1)
                    Log.i(TAG, "Level $level too low for $pkg, limit now $learnedMax")
                }
                setLevel((level - 2).coerceAtLeast(0), now)
                cooldownUntil = now + COOLDOWN_MS
            }
            steady && now - lastChange >= HOLD_MS && now >= cooldownUntil &&
                level < minOf(maxLevel, learnedMax) -> {
                setLevel(level + 1, now)
                lastStepDown = now
            }
        }
    }

    /**
     * Auto mode: the game's own cap is the standard rate the frame rate sits on.
     * Up is taken at once; down only without our ceilings, so they can never
     * pull the target down with them.
     */
    private fun detectTarget(avg: Double) {
        if (mode != MODE_AUTO) return
        val rate = RATES.firstOrNull { kotlin.math.abs(avg - it) <= it * SNAP } ?: return
        when {
            rate > target -> {
                target = rate
                retargetTicks = 0
                Log.i(TAG, "Target for $pkg: $target FPS")
            }
            rate < target && level == 0 -> {
                if (rate == retargetRate) retargetTicks++ else {
                    retargetRate = rate
                    retargetTicks = 1
                }
                if (retargetTicks * TICK_MS >= RETARGET_DOWN_MS) {
                    target = rate
                    retargetTicks = 0
                    Log.i(TAG, "Target for $pkg lowered to $target FPS")
                }
            }
            else -> retargetTicks = 0
        }
    }

    private fun setLevel(newLevel: Int, now: Long) {
        if (newLevel == level) return
        for (c in clusters) {
            if (!write("cpu ${c.cpu} 0 ${c.ceilingKhz(newLevel)}")) return
        }
        level = newLevel
        lastChange = now
    }

    private fun write(cmd: String): Boolean = try {
        dev?.write(cmd.toByteArray())
        true
    } catch (e: IOException) {
        Log.e(TAG, "'$cmd' failed, stopping", e)
        stop()
        false
    }

    private fun readFps(): Int? = read(GED_KPI)?.substringBefore(',')?.trim()?.toIntOrNull()
        ?.takeIf { it in 1..240 }

    companion object {
        private const val TAG = "HanitaFpsEngine"
        const val DEVICE = "/dev/hanita_pacer"
        private const val GED_KPI = "/sys/kernel/ged/hal/ged_kpi"

        const val MODE_OFF = 0
        const val MODE_AUTO = 1
        const val MIN_TARGET = 30
        const val PRIORITY_TEMPERATURE = 0
        const val PRIORITY_BALANCE = 1
        const val PRIORITY_SMOOTH = 2

        /** Mid and big clusters; the little one already runs low. */
        private val CLUSTERS = listOf(4, 7)
        /** Ceiling as a share of each cluster's top frequency, per level. */
        private val RATIOS = doubleArrayOf(1.0, 0.90, 0.82, 0.75, 0.68, 0.62, 0.56, 0.50)
        private const val MIN_CEILING_KHZ = 1_000_000 // the kernel enforces it too
        private val MAX_LEVEL = mapOf(PRIORITY_TEMPERATURE to 7, PRIORITY_BALANCE to 5, PRIORITY_SMOOTH to 3)
        private val TOLERANCE = mapOf(PRIORITY_TEMPERATURE to 0.92, PRIORITY_BALANCE to 0.95, PRIORITY_SMOOTH to 0.97)
        private val RATES = listOf(30, 40, 45, 50, 60, 90, 120, 144)
        private const val SNAP = 0.06
        private const val ON_TARGET = 0.95
        private const val STUTTER = 0.70
        private const val STEADY_LOW = 0.85

        private const val TICK_MS = 500L
        private const val WINDOW = 6            // 3 s
        private const val HOLD_MS = 4_000L      // steady this long before lowering
        private const val BLAME_MS = 6_000L     // a drop this soon after lowering is ours
        private const val COOLDOWN_MS = 15_000L
        private const val RETARGET_DOWN_MS = 10_000L
        private const val MIN_STAT_TICKS = 120  // 1 min

        fun isAvailable() = File(DEVICE).exists()

        private fun read(path: String): String? =
            try { File(path).readText() } catch (e: Exception) { null }
    }
}
