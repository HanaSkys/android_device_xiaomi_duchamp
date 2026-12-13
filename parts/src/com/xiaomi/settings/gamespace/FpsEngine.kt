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
 * Control loop, every [TICK_MS] (GED updates its frame rate once a second):
 *  - The goal is the target (the game's own cap in Auto, or the chosen one),
 *    but never above what the game really reaches without our ceilings: many
 *    games never hold their nominal cap, and asking for it would only keep
 *    the engine from ever doing anything.
 *  - Decisions use the median of the last [WINDOW] seconds, so single dips do
 *    not count; loading screens and menus (far below the goal) are ignored.
 *    "Short" also allows for the game's own jitter, measured without ceilings.
 *  - Short twice in a row (once with Smoothness): two steps back at once, then
 *    [COOLDOWN_MS] before lowering again. If that happens twice right after
 *    stepping down to the same level, it is too low for this game: remember it.
 *  - Median at the goal for [HOLD_MS]: lower the ceiling one step.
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
    private val shortsToBackOff = if (priority == PRIORITY_SMOOTH) 1 else 2
    private val maxSlack = MAX_SLACK[priority] ?: MAX_SLACK.getValue(PRIORITY_BALANCE)
    private val window = ArrayDeque<Int>()
    private val learnedKey = "engine_v2_max_level_$pkg"

    private var dev: FileOutputStream? = null
    private var target = if (mode >= MIN_TARGET) mode else 0
    /** What the game reaches without our ceilings (EMA, only measured at level 0). */
    private var base = 0.0
    private var jitter = 0.0
    private var baseSamples = 0
    private var shortStreak = 0
    private val strikes = IntArray(RATIOS.size)
    private var level = 0
    private var learnedMax = maxLevel
    private var lastChange = 0L
    private var lastStepDown = 0L
    private var cooldownUntil = 0L
    private var raiseRate = 0
    private var raiseTicks = 0
    private var ticks = 0

    // Session numbers
    private var statTicks = 0
    private var statOnTarget = 0
    private var goalSum = 0L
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
        learnedMax = (prefs.getInt(learnedKey, maxLevel) + 1).coerceIn(0, maxLevel)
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
        if (statTicks < MIN_STAT_TICKS) return null
        return Summary(
            target = (goalSum / statTicks).toInt(),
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

        val med = window.sorted()[WINDOW / 2].toDouble()
        val now = SystemClock.elapsedRealtime()

        detectTarget(med)
        // Base: what the game reaches without ceilings (loading dips excluded).
        // Jitter is the spread inside the window, so a scene that runs at another
        // rate (lobby at 120, battle at 60) moves the base, not the tolerance.
        if (level == 0 && med >= base * TRANSITION) {
            val spread = (window.max() - window.min()) / 2.0
            when {
                baseSamples == 0 -> { base = med; jitter = spread }
                // Pinned on one rate: that is what this scene runs at, take it now.
                spread <= PINNED -> base = med
                else -> base += (med - base) * BASE_ALPHA
            }
            if (baseSamples > 0) jitter += (spread - jitter) * BASE_ALPHA
            baseSamples++
        } else if (level > 0 && baseSamples > 0 && med > base) {
            // Reached even with our ceilings, so the game can do at least this:
            // never keep judging it against a base measured in a slower scene.
            // Only a pinned rate or a rise clearly above the jitter counts.
            val spread = (window.max() - window.min()) / 2.0
            if (spread <= PINNED) base = med
            else if (med > base + 2 * jitter + 1) base += (med - base) * BASE_ALPHA
        }
        if (baseSamples < CALIBRATION) return
        // No cap found (yet, or an uncapped game): what it reaches is the goal.
        val goal = if (target > 0) minOf(target.toDouble(), base) else base
        if (med < goal * TRANSITION) return // loading screen, menu, cutscene
        // The game's own jitter widens the tolerance, but never past maxSlack.
        val slack = (2 * jitter + 1).coerceIn(goal * (1 - tolerance), goal * maxSlack)
        val shortBelow = goal - slack

        statTicks++
        goalSum += goal.toLong()
        if (fps >= shortBelow) statOnTarget++ // within the game's normal range
        val big = clusters.last()
        bigCeilingSum += big.ceilingKhz(level).takeIf { it > 0 } ?: big.hwMaxKhz

        if (++ticks % STATUS_EVERY == 0) {
            Log.i(TAG, "fps=${med.toInt()} goal=${goal.toInt()} target=$target " +
                "jitter=${"%.1f".format(jitter)} level=$level/${minOf(maxLevel, learnedMax)} " +
                "big<=${big.ceilingKhz(level) / 1000}MHz")
        }

        shortStreak = if (med < shortBelow) shortStreak + 1 else 0
        when {
            shortStreak >= shortsToBackOff && level > 0 -> {
                shortStreak = 0
                // Twice at the same level right after lowering: not just the game's jitter.
                if (now - lastStepDown < BLAME_MS && ++strikes[level] >= STRIKES) {
                    learnedMax = level - 1
                    Log.i(TAG, "Level $level too low for $pkg (fps=${med.toInt()} " +
                        "goal=${goal.toInt()}), limit now $learnedMax")
                }
                setLevel((level - 2).coerceAtLeast(0), now)
                cooldownUntil = now + COOLDOWN_MS
            }
            med >= shortBelow + 1 && now - lastChange >= HOLD_MS &&
                now >= cooldownUntil && level < minOf(maxLevel, learnedMax) -> {
                setLevel(level + 1, now)
                lastStepDown = now
            }
        }
    }

    /**
     * Auto mode: the game's own cap is the standard rate the frame rate sits on
     * for [AUTO_CONFIRM] seconds. It only goes up: when a scene or setting runs
     * lower, the measured base (what the game really reaches) brings the goal
     * down by itself.
     */
    private fun detectTarget(med: Double) {
        if (mode != MODE_AUTO) return
        val rate = RATES.firstOrNull { kotlin.math.abs(med - it) <= it * SNAP }
        if (rate == null || rate <= target) {
            raiseTicks = 0
            return
        }
        if (rate == raiseRate) raiseTicks++ else {
            raiseRate = rate
            raiseTicks = 1
        }
        if (raiseTicks >= AUTO_CONFIRM) {
            target = rate
            raiseTicks = 0
            Log.i(TAG, "Target for $pkg: $target FPS")
        }
    }

    private fun setLevel(newLevel: Int, now: Long) {
        if (newLevel == level) return
        for (c in clusters) {
            if (!write("cpu ${c.cpu} 0 ${c.ceilingKhz(newLevel)}")) return
        }
        level = newLevel
        lastChange = now
        window.clear() // judge the new level on fresh frames only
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
        /** Largest drop below the goal ever accepted, whatever the game's jitter. */
        private val MAX_SLACK = mapOf(PRIORITY_TEMPERATURE to 0.15, PRIORITY_BALANCE to 0.10, PRIORITY_SMOOTH to 0.06)
        private const val PINNED = 1.0          // half-spread (fps) of a frame-limited scene
        private val TOLERANCE = mapOf(PRIORITY_TEMPERATURE to 0.92, PRIORITY_BALANCE to 0.95, PRIORITY_SMOOTH to 0.97)
        private val RATES = listOf(30, 60, 90, 120, 144)
        private const val SNAP = 0.08
        private const val TRANSITION = 0.5   // below half the goal: loading/menu, ignore
        private const val BASE_ALPHA = 0.1

        private const val TICK_MS = 1_000L
        private const val WINDOW = 5            // seconds, median
        private const val AUTO_CONFIRM = 3      // seconds on a new cap before taking it
        private const val HOLD_MS = 8_000L      // steady this long before lowering
        private const val BLAME_MS = 10_000L    // a drop this soon after lowering is ours
        private const val COOLDOWN_MS = 20_000L
        private const val STRIKES = 2
        private const val CALIBRATION = 10      // seconds without ceilings before the first step
        private const val MIN_STAT_TICKS = 60   // 1 min
        private const val STATUS_EVERY = 15

        fun isAvailable() = File(DEVICE).exists()

        private fun read(path: String): String? =
            try { File(path).readText() } catch (e: Exception) { null }
    }
}
