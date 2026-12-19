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
 *
 * v3.3: games dip on their own every few seconds, so one dip after lowering is
 * not proof. A level is only blamed (learned limit) when arrivals there come out
 * short far more often than arrivals below; a level that fails on arrival is
 * just not retried for a while. While the cap is well above what the game
 * shows, a short probe without ceilings each minute keeps the base honest.
 *
 * v2 (needs hanita_pacer v2 for the touch part):
 *  - GPU aware: when frames come up short because the GPU is the one that is
 *    full, the CPU ceilings are not blamed. If the GPU is busy but still clocked
 *    low, a short GPU floor helps its DVFS catch up instead.
 *  - Touch boost: the kernel lifts the CPU ceilings for a few milliseconds each
 *    time a finger lands on the screen, so taps get full speed.
 */
class FpsEngine(
    private val prefs: SharedPreferences,
    private val pkg: String,
    private val mode: Int,
    priority: Int,
    /** PID of the game's main process, for the render boost (null if not running). */
    private val gamePid: () -> Int? = { null },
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
    private val touchMs = TOUCH_MS[priority] ?: 0
    private val renderPct = RENDER_PCT[priority] ?: 0
    /** Process the kernel is boosting now (0 = none); re-sent if the game restarts. */
    private var renderPid = 0
    private var renderCheckAt = 0L
    private val maxSlack = MAX_SLACK[priority] ?: MAX_SLACK.getValue(PRIORITY_BALANCE)
    private val window = ArrayDeque<Int>()
    private val gpuWindow = ArrayDeque<Double>()
    private var gpuFloor = -1
    private var gpuFloorUntil = 0L
    private var gpuLimitedLogged = 0L
    private val learnedKey = "engine_v33_max_level_$pkg"

    private var dev: FileOutputStream? = null
    private var target = if (mode >= MIN_TARGET) mode else 0
    /** What the game reaches without our ceilings (EMA, only measured at level 0). */
    private var base = 0.0
    private var jitter = 0.0
    private var baseSamples = 0
    private var shortStreak = 0
    /**
     * Games like Nikke dip every few seconds on their own, so a dip after lowering
     * proves nothing. What does: the first judgment after arriving at a level
     * (fresh frames, a random moment of the game). A natural dip lands there as
     * often at any level; a ceiling that hurts makes it short almost every time.
     * Per level: arrivals by stepping down the ceiling (those after backing off
     * land inside the same dip), and how many of them were judged short.
     */
    private val visits = IntArray(RATIOS.size)
    private val shortVisits = IntArray(RATIOS.size)
    private var fresh = false
    /**
     * Per-session, per-scene memory: a level judged short on arrival is not tried
     * again for a while (doubling up to [RETRY_MAX_MS]); one that works resets it.
     * Unlike the learned limit this forgets on its own, so a level that only
     * hurts in one scene (the lobby) is not given up for the rest (battles).
     */
    private val retryAt = LongArray(RATIOS.size)
    private val retryWait = LongArray(RATIOS.size)
    /** Since when the frame rate sits under half the goal (0 = it does not). */
    private var collapsedSince = 0L

    /**
     * Probe: with ceilings on, the base can only be seen going up when the game
     * reaches more anyway. A scene that could run faster (lobby at 120 after a
     * battle at 60) but is held down by a ceiling looks just like "at the goal".
     * While the cap is well above the base, drop every ceiling for one window
     * every [PROBE_EVERY_MS] to measure it (one window), then go back.
     */
    private var probeReturn = -1
    private var probeBase = 0.0
    private var nextProbeAt = 0L
    private var level = 0
    private var learnedMax = maxLevel
    private var lastChange = 0L
    private var cooldownUntil = 0L
    private var raiseRate = 0
    private var raiseTicks = 0
    private var ticks = 0
    /** No learning until then: the game is still loading after coming back. */
    private var settleUntil = 0L

    /**
     * What the engine has learned, one copy per tick for the last [ROLLBACK_TICKS]
     * seconds. The game service notices a closed or hidden game a few seconds late,
     * and in those seconds the frame rate is another app's (the launcher runs at
     * 120): pause() goes back to the copy from before them.
     */
    private class Learned(
        val target: Int, val base: Double, val jitter: Double, val baseSamples: Int,
        val visits: IntArray, val shortVisits: IntArray, val level: Int, val learnedMax: Int,
    )
    private val history = ArrayDeque<Learned>()

    private fun remember() {
        history.addLast(Learned(target, base, jitter, baseSamples, visits.copyOf(), shortVisits.copyOf(), level, learnedMax))
        while (history.size > ROLLBACK_TICKS) history.removeFirst()
    }

    private fun rollBack() {
        val old = history.firstOrNull() ?: return
        history.clear()
        if (old.target != target || old.level != level || old.learnedMax != learnedMax) {
            Log.i(TAG, "Rolled back the last ${ROLLBACK_TICKS}s for $pkg: target $target->${old.target} " +
                "level $level->${old.level} limit $learnedMax->${old.learnedMax}")
        }
        target = old.target
        base = old.base
        jitter = old.jitter
        baseSamples = old.baseSamples
        old.visits.copyInto(visits)
        old.shortVisits.copyInto(shortVisits)
        level = old.level
        learnedMax = old.learnedMax
        raiseTicks = 0
        shortStreak = 0
        fresh = false
        probeReturn = -1
    }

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
        val touch = pacerVersion() >= 2 && touchMs > 0 && writeOptional("touch $touchMs")
        renderPid = 0
        val render = applyRender()
        Log.i(TAG, "Started for $pkg: mode=$mode target=$target maxLevel=$learnedMax " +
            "touch=${if (touch) "${touchMs}ms" else "off"} render=${if (render) "$renderPct%" else "off"}")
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
        rollBack() // the last seconds may be another app's frames (no-op after pause)
        prefs.edit().putInt(learnedKey, learnedMax).apply()
        Log.i(TAG, "Stopped for $pkg at level $level")
    }

    /**
     * The game left the screen for a moment: drop every ceiling (closing the device
     * does it) but keep what was learned, so resume() carries on where it was.
     */
    fun pause() {
        if (dev == null) return
        handler.removeCallbacks(tick)
        try {
            dev?.close()
        } catch (e: IOException) {
            Log.w(TAG, "close failed", e)
        }
        dev = null
        gpuFloor = -1
        rollBack()
        Log.i(TAG, "Paused for $pkg at level $level")
    }

    fun resume(): Boolean {
        if (dev != null) return true
        dev = try {
            FileOutputStream(DEVICE)
        } catch (e: IOException) {
            Log.w(TAG, "Cannot reopen $DEVICE: ${e.message}")
            null
        } ?: return false
        if (pacerVersion() >= 2 && touchMs > 0) writeOptional("touch $touchMs")
        renderPid = 0
        applyRender()
        // The kernel forgot our ceilings when the device closed: put the current level back.
        val keep = level
        level = 0
        if (keep > 0) setLevel(keep, SystemClock.elapsedRealtime())
        lastChange = SystemClock.elapsedRealtime()
        settleUntil = lastChange + SETTLE_MS
        window.clear()
        gpuWindow.clear()
        history.clear()
        Log.i(TAG, "Resumed for $pkg at level $level")
        handler.post(tick)
        return dev != null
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
            readKpi()?.let { (fps, gpuBusy) -> step(fps, gpuBusy, readGpuIdx()) }
            val now = SystemClock.elapsedRealtime()
            if (renderPct > 0 && now >= renderCheckAt) {
                renderCheckAt = now + RENDER_CHECK_MS
                applyRender()
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun step(fps: Int, gpuBusy: Double?, gpuIdx: Int?) {
        window.addLast(fps)
        while (window.size > WINDOW) window.removeFirst()
        gpuWindow.addLast(gpuBusy ?: 0.0)
        while (gpuWindow.size > WINDOW) gpuWindow.removeFirst()
        if (window.size < WINDOW) return

        val med = window.sorted()[WINDOW / 2].toDouble()
        val now = SystemClock.elapsedRealtime()
        if (now < settleUntil) return
        remember()

        detectTarget(med)
        // Base: what the game reaches without ceilings (loading dips excluded).
        // Jitter is the spread inside the window, so a scene that runs at another
        // rate (lobby at 120, battle at 60) moves the base, not the tolerance.
        if (level == 0 && med >= base * TRANSITION) {
            val spread = (window.max() - window.min()) / 2.0
            // A loading dip inside the window is not the game's jitter.
            val clean = window.min() >= base * TRANSITION
            when {
                baseSamples == 0 -> { base = med; jitter = spread }
                // Pinned on one rate: that is what this scene runs at, take it now.
                spread <= PINNED -> base = med
                else -> base += (med - base) * BASE_ALPHA
            }
            if (baseSamples > 0 && clean) jitter += (spread - jitter) * BASE_ALPHA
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
        if (probeReturn >= 0) {
            // A full window without ceilings: what the game reaches right now.
            val rose = med > probeBase + 2 * jitter + 1
            if (rose) base = med
            nextProbeAt = now + PROBE_EVERY_MS
            if (rose) Log.i(TAG, "Probe for $pkg: base ${probeBase.toInt()} -> ${base.toInt()}")
            val back = probeReturn
            probeReturn = -1
            setLevel(back, now)
            return
        }
        if (target > 0 && level > 0 && base < target * (1 - SNAP) && now >= cooldownUntil) {
            if (nextProbeAt == 0L) nextProbeAt = now + PROBE_EVERY_MS
            else if (now >= nextProbeAt) {
                probeReturn = level
                probeBase = base
                setLevel(0, now)
                return
            }
        }
        // No cap found (yet, or an uncapped game): what it reaches is the goal.
        val goal = if (target > 0) minOf(target.toDouble(), base) else base
        // Under half the goal is usually a loading screen, menu or cutscene: ignored.
        // With our ceilings on, though, it can be them halving the game (a frame
        // limited scene that misses its rate drops to half): right on arriving at a
        // level, or for longer than [COLLAPSE_MS], it counts as short.
        val collapsed = med < goal * TRANSITION
        if (!collapsed) collapsedSince = 0L else if (collapsedSince == 0L) collapsedSince = now
        val collapseIsOurs = collapsed && level > 0 && (fresh || now - collapsedSince >= COLLAPSE_MS)
        if (collapsed && !collapseIsOurs) return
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
                "big<=${big.ceilingKhz(level) / 1000}MHz " +
                "gpu=${(gpuWindow.sorted()[WINDOW / 2] * 100).toInt()}%@${gpuIdx ?: "?"}" +
                (if (gpuFloor >= 0) " gpuFloor=$gpuFloor" else ""))
        }

        if (fresh) {
            fresh = false
            visits[level]++
            if (med < shortBelow || collapseIsOurs) {
                shortVisits[level]++
                retryWait[level] = (retryWait[level] * 2).coerceIn(RETRY_MIN_MS, RETRY_MAX_MS)
                retryAt[level] = now + retryWait[level]
            } else {
                retryWait[level] = 0
            }
        }

        shortStreak = if (collapseIsOurs) shortsToBackOff
            else if (med < shortBelow) shortStreak + 1 else 0
        val gpuBound = gpuIdx != null && gpuWindow.sorted()[WINDOW / 2] >= GPU_BUSY
        if (gpuFloor >= 0 && now >= gpuFloorUntil && med >= shortBelow) setGpuFloor(-1)
        when {
            shortStreak >= shortsToBackOff && gpuBound && gpuIdx!! <= GPU_TOP_IDX -> {
                // The GPU is full at its top clock: our CPU ceilings are not the cause.
                shortStreak = 0
                if (now - gpuLimitedLogged > GPU_LOG_MS) {
                    gpuLimitedLogged = now
                    Log.i(TAG, "GPU at its limit for $pkg (fps=${med.toInt()}), CPU not blamed")
                }
            }
            shortStreak >= shortsToBackOff && gpuBound && gpuFloor < 0 -> {
                // GPU full but still clocked low: help its DVFS for a moment.
                shortStreak = 0
                setGpuFloor(maxOf(0, gpuIdx!! - GPU_FLOOR_STEP))
                gpuFloorUntil = now + GPU_FLOOR_MS
            }
            shortStreak >= shortsToBackOff && level > 0 -> {
                shortStreak = 0
                judge(level)
                setLevel((level - 2).coerceAtLeast(0), now)
                cooldownUntil = now + COOLDOWN_MS
            }
            med >= shortBelow + 1 && now - lastChange >= HOLD_MS &&
                now >= cooldownUntil && level < minOf(maxLevel, learnedMax) &&
                now >= retryAt[level + 1] -> {
                setLevel(level + 1, now)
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

    /**
     * Blames [l] when arrivals there are judged short far more often than
     * arrivals at the levels below (the game's own dips, measured the same way).
     */
    private fun judge(l: Int) {
        if (l - 1 >= learnedMax || visits[l] < MIN_VISITS) return
        var v0 = 0
        var s0 = 0
        for (i in 0 until l) {
            v0 += visits[i]
            s0 += shortVisits[i]
        }
        val frac = shortVisits[l].toDouble() / visits[l]
        val ref = (s0 + 1.0) / (v0 + 2.0) // no arrivals below yet: assume one in two
        if (frac >= BLAME_FRACTION && frac >= ref + BLAME_MARGIN) {
            learnedMax = l - 1
            Log.i(TAG, "Level $l too low for $pkg: short on ${shortVisits[l]} of ${visits[l]} " +
                "arrivals vs $s0 of $v0 below, limit now $learnedMax")
        }
    }

    private fun setLevel(newLevel: Int, now: Long) {
        if (newLevel == level) return
        for (c in clusters) {
            if (!write("cpu ${c.cpu} 0 ${c.ceilingKhz(newLevel)}")) return
        }
        fresh = newLevel > level
        level = newLevel
        lastChange = now
        collapsedSince = 0L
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

    /** A write the engine can live without (older pacer, unsupported command). */
    private fun writeOptional(cmd: String): Boolean = try {
        dev?.write(cmd.toByteArray())
        true
    } catch (e: IOException) {
        Log.w(TAG, "'$cmd' not applied: ${e.message}")
        false
    }

    /**
     * Render boost (hanita_pacer v3): the kernel gives a uclamp floor to the game's
     * heaviest threads. Sent again only when the game's process changes.
     */
    private fun applyRender(): Boolean {
        if (renderPct <= 0 || pacerVersion() < 3) return false
        val pid = gamePid() ?: return false
        if (pid == renderPid) return true
        return writeOptional("render $pid $renderPct").also { if (it) renderPid = pid }
    }

    private fun setGpuFloor(idx: Int) {
        if (writeOptional("gpu $idx -1")) gpuFloor = idx
    }

    /** FPS and how busy the GPU is (its time per frame over the frame budget). */
    private fun readKpi(): Pair<Int, Double?>? {
        val f = read(GED_KPI)?.trim()?.split(',') ?: return null
        val fps = f.getOrNull(0)?.trim()?.toIntOrNull()?.takeIf { it in 1..240 } ?: return null
        val gpuNs = f.getOrNull(2)?.trim()?.toLongOrNull()
        val busy = gpuNs?.let { (it * fps / 1e9).coerceIn(0.0, 2.0) }
        return fps to busy
    }

    /** Current GPU OPP index (0 = fastest). */
    private fun readGpuIdx(): Int? =
        read(GPU_FREQ)?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()

    private fun pacerVersion(): Int =
        read(DEVICE)?.lineSequence()?.firstOrNull()?.substringAfter(" v", "")?.trim()?.toIntOrNull() ?: 1

    companion object {
        private const val TAG = "HanitaFpsEngine"
        const val DEVICE = "/dev/hanita_pacer"
        private const val GED_KPI = "/sys/kernel/ged/hal/ged_kpi"
        private const val GPU_FREQ = "/sys/kernel/ged/hal/current_freqency"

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
        /** Touch boost length per priority (needs hanita_pacer v2). */
        /** uclamp.min for the game's heaviest threads; Android already gives the whole game 40%. */
        private val RENDER_PCT = mapOf(PRIORITY_TEMPERATURE to 0, PRIORITY_BALANCE to 55, PRIORITY_SMOOTH to 70)
        private const val RENDER_CHECK_MS = 10_000L
        private val TOUCH_MS = mapOf(PRIORITY_TEMPERATURE to 50, PRIORITY_BALANCE to 100, PRIORITY_SMOOTH to 150)
        private const val GPU_BUSY = 0.92       // GPU time per frame over the budget
        private const val GPU_TOP_IDX = 4       // OPP index counted as "top clock"
        private const val GPU_FLOOR_STEP = 8    // OPP steps up when helping its DVFS
        private const val GPU_FLOOR_MS = 6_000L
        private const val GPU_LOG_MS = 30_000L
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
        private const val ROLLBACK_TICKS = 8    // seconds undone on pause (another app's frames)
        private const val SETTLE_MS = 8_000L    // no learning right after resuming
        private const val HOLD_MS = 8_000L      // steady this long before lowering
        private const val COOLDOWN_MS = 20_000L
        private const val MIN_VISITS = 4        // arrivals at a level before it can be blamed
        private const val BLAME_FRACTION = 0.8  // short on at least this share of them...
        private const val BLAME_MARGIN = 0.3    // ...and clearly more than the levels below
        private const val RETRY_MIN_MS = 30_000L
        private const val RETRY_MAX_MS = 240_000L
        private const val PROBE_EVERY_MS = 60_000L
        private const val COLLAPSE_MS = 10_000L // under half the goal this long with ceilings: ours
        private const val CALIBRATION = 10      // seconds without ceilings before the first step
        private const val MIN_STAT_TICKS = 60   // 1 min
        private const val STATUS_EVERY = 15

        fun isAvailable() = File(DEVICE).exists()

        private fun read(path: String): String? =
            try { File(path).readText() } catch (e: Exception) { null }
    }
}
