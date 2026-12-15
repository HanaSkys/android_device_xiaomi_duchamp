/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.ActivityTaskManager
import android.app.NotificationManager
import android.app.Service
import android.app.TaskStackListener
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Display
import android.widget.Toast
import com.xiaomi.settings.R
import com.android.internal.util.ScreenshotHelper
import com.xiaomi.settings.batteryhealth.ChargeControlService
import com.xiaomi.settings.corecontrol.CoreControlProfilePolicy
import com.xiaomi.settings.hub.BatteryInfo
import com.xiaomi.settings.thermal.ThermalProfileFragment
import com.xiaomi.settings.touch.HighTouchPolling
import com.xiaomi.settings.utils.FileUtils

/**
 * Watches which app is in the foreground and, while one of the user's games is
 * there, applies the Game Space automations and shows the in-game overlay.
 * How everything was before the session is recorded first, so it is always put
 * back when the game closes, and also on the next start if the process died in
 * the middle of a session.
 */
class GameSpaceService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var overlay: GameOverlay
    private var listenerRegistered = false

    private var sessionPkg: String? = null
    private var sessionStart = 0L
    private var startLevel = -1
    private var maxTempTenths = Int.MIN_VALUE
    private var fpsSum = 0L
    private var fpsCount = 0
    private var wattsSum = 0.0
    private var wattsCount = 0
    private var engine: FpsEngine? = null
    private var sessionWallStart = 0L
    /** One reading per second, for the stability figure (up to MAX_FPS_SAMPLES). */
    private val fpsSamples = IntArray(MAX_FPS_SAMPLES)
    private var fpsSampleCount = 0
    /** The game left the screen a moment ago; the session waits MERGE_MS for it to come back. */
    private var paused = false
    private var pausedAt = 0L
    private var pausedTotal = 0L
    private var callGuard: TelephonyCallback? = null
    private val floating by lazy { FloatingWindow(this) }

    private val evaluate = Runnable { evaluateForeground() }
    private val endSession = Runnable { stopSession() }
    private val pauseLater = Runnable { pauseSession() }
    private val reapplyThermal = Runnable { applyThermalIfNeeded() }
    private val poll = object : Runnable {
        override fun run() {
            if (sessionPkg == null) return
            val m = GameMetrics.read(this@GameSpaceService)
            m.fps?.let {
                fpsSum += it
                fpsCount++
                if (fpsSampleCount < MAX_FPS_SAMPLES) fpsSamples[fpsSampleCount++] = it
            }
            // Only on battery: while charging the current says nothing about the game.
            if (m.watts != null && !isPlugged()) { wattsSum += m.watts; wattsCount++ }
            val tenths = m.tempC?.let { (it * 10).toInt() }
                ?: BatteryInfo.Snapshot(batteryIntent()).takeIf { it.hasTemp }?.tempTenths
            tenths?.let { maxTempTenths = maxOf(maxTempTenths, it) }
            overlay.update(m)
            handler.postDelayed(this, POLL_MS)
        }
    }

    private val taskListener = object : TaskStackListener() {
        override fun onTaskStackChanged() {
            handler.post(evaluate)
            handler.post { floating.onTaskStackChanged() }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The thermal auto mode restores its own profile on screen on.
            if (intent.action == Intent.ACTION_SCREEN_ON && sessionPkg != null) {
                handler.removeCallbacks(reapplyThermal)
                handler.postDelayed(reapplyThermal, THERMAL_REAPPLY_DELAY_MS)
            }
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            GameSpaceSettings.KEY_ENABLED, GameSpaceSettings.KEY_GAMES -> handler.post(evaluate)
            GameSpaceSettings.KEY_PANEL, GameSpaceSettings.KEY_MINI,
            GameSpaceSettings.KEY_OPACITY, GameSpaceSettings.KEY_MINI_POS,
            GameSpaceSettings.KEY_MINI_SIZE -> handler.post {
                if (sessionPkg != null && !paused) {
                    overlay.applyStyle()
                    overlay.refreshTiles()
                }
            }
            GameSpaceSettings.KEY_ENGINE_MODE, GameSpaceSettings.KEY_ENGINE_PRIORITY ->
                handler.post { restartEngine() }
            GameSpaceSettings.KEY_THERMAL -> handler.post { applyThermalSetting() }
            GameSpaceSettings.KEY_REJECT_CALLS -> handler.post { updateCallGuard() }
        }
    }

    /** What the panel changes, live. Anything not ours to keep is put back when the session ends. */
    val overlayActions = object : GameOverlay.Actions {
        override fun isBypassOn() =
            Settings.Secure.getInt(contentResolver, ChargeControlService.KEY_BYPASS_GAME, 0) == 1
        override fun setBypass(on: Boolean) {
            Settings.Secure.putInt(contentResolver, ChargeControlService.KEY_BYPASS_GAME, if (on) 1 else 0)
        }
        override fun isTouchSupported() = HighTouchPolling.isSupported()
        override fun isTouchOn() = HighTouchPolling.isEnabled(this@GameSpaceService)
        override fun setTouch(on: Boolean) {
            HighTouchPolling.setEnabled(this@GameSpaceService, on)
        }

        override fun isBrightnessLocked() = brightnessMode() ==
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        override fun setBrightnessLocked(on: Boolean) {
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                if (on) Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                else Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
        }
        override fun brightness() =
            Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        override fun setBrightness(value: Int) {
            if (!isBrightnessLocked()) setBrightnessLocked(true)
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, value.coerceIn(1, 255))
        }

        private val audio get() = getSystemService(AudioManager::class.java)
        override fun volume() = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        override fun volumeMax() = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        override fun setVolume(value: Int) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
        }

        override fun profile() = GameSpaceSettings.profile(this@GameSpaceService)
        override fun setProfile(profile: Int) {
            // The preference listener applies the thermal profile and restarts the engine.
            GameSpaceSettings.setProfile(this@GameSpaceService, profile)
        }

        override fun notificationMode(): Int = when {
            notifications.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL ->
                GameOverlay.NOTIF_DND
            Settings.Global.getInt(contentResolver, HEADS_UP, 1) == 0 -> GameOverlay.NOTIF_QUIET
            else -> GameOverlay.NOTIF_NORMAL
        }
        override fun setNotificationMode(mode: Int) {
            Settings.Global.putInt(contentResolver, HEADS_UP, if (mode == GameOverlay.NOTIF_NORMAL) 1 else 0)
            setInterruptionFilter(if (mode == GameOverlay.NOTIF_DND)
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL)
        }

        override fun refreshRate(): Int? {
            val forced = Settings.System.getString(contentResolver, MIN_HZ)?.toFloatOrNull()
            if (forced != null && forced > 0f) return forced.roundToIntSafe()
            return display()?.refreshRate?.roundToIntSafe()
        }
        override fun isTopRefreshRate(): Boolean {
            val rates = refreshRates()
            return rates.isNotEmpty() && refreshRate() == rates.last()
        }
        override fun nextRefreshRate() {
            val rates = refreshRates()
            if (rates.isEmpty()) return
            if (!prefs.contains(GameSpaceSettings.KEY_ORIG_PEAK_HZ)) {
                prefs.edit()
                    .putString(GameSpaceSettings.KEY_ORIG_PEAK_HZ, Settings.System.getString(contentResolver, PEAK_HZ) ?: "")
                    .putString(GameSpaceSettings.KEY_ORIG_MIN_HZ, Settings.System.getString(contentResolver, MIN_HZ) ?: "")
                    .commit()
            }
            val now = refreshRate()
            val next = rates.firstOrNull { now == null || it > now } ?: rates.first()
            // Same value for both ends holds the screen at that rate.
            Settings.System.putFloat(contentResolver, PEAK_HZ, next.toFloat())
            Settings.System.putFloat(contentResolver, MIN_HZ, next.toFloat())
            Log.i(TAG, "Refresh rate held at $next Hz")
        }

        override fun isRotationLocked() =
            Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 1) == 0
        override fun setRotationLocked(on: Boolean) {
            val cr = contentResolver
            if (!prefs.contains(GameSpaceSettings.KEY_ORIG_AUTO_ROTATE)) {
                prefs.edit()
                    .putInt(GameSpaceSettings.KEY_ORIG_AUTO_ROTATE,
                        Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1))
                    .putInt(GameSpaceSettings.KEY_ORIG_USER_ROTATION,
                        Settings.System.getInt(cr, Settings.System.USER_ROTATION, 0))
                    .commit()
            }
            if (on) {
                // Lock to the side the game is on right now.
                Settings.System.putInt(cr, Settings.System.USER_ROTATION, display()?.rotation ?: 0)
            }
            Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, if (on) 0 else 1)
        }

        override fun isRejectingCalls() = GameSpaceSettings.option(this@GameSpaceService,
            GameSpaceSettings.KEY_REJECT_CALLS)
        override fun setRejectingCalls(on: Boolean) {
            // The preference listener starts or stops the call guard.
            prefs.edit().putBoolean(GameSpaceSettings.KEY_REJECT_CALLS, on).apply()
        }

        override fun clearRam(done: (Int) -> Unit) = clearMemory(done)
        override fun takeScreenshot() = screenshot()
        override fun floatingApps() = floatingCandidates().map { it.first }
        override fun openFloating(pkg: String) = launchFloating(pkg)
    }

    private val notifications get() = getSystemService(NotificationManager::class.java)

    private fun setInterruptionFilter(filter: Int) {
        if (notifications.currentInterruptionFilter == filter) return
        try {
            notifications.setInterruptionFilter(filter)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot change Do not disturb", e)
        }
    }

    private fun display(): Display? =
        getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)

    /** Rates the panel offers at the current resolution, lowest first. */
    private fun refreshRates(): List<Int> {
        val d = display() ?: return emptyList()
        val mode = d.mode
        return d.supportedModes
            .filter { it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight }
            .map { it.refreshRate.roundToIntSafe() }
            .filter { it >= 60 }
            .distinct()
            .sorted()
    }

    private fun Float.roundToIntSafe() = Math.round(this)

    override fun onCreate() {
        super.onCreate()
        prefs = GameSpaceSettings.prefs(this)
        overlay = GameOverlay(this)
        // A previous session that never ended (crash, reboot): put everything back.
        if (prefs.contains(GameSpaceSettings.KEY_SESSION_PKG)) {
            Log.i(TAG, "Restoring settings left by an unfinished session")
            restoreOriginals()
        }
        prefs.registerOnSharedPreferenceChangeListener(prefListener)

        try {
            ActivityTaskManager.getService().registerTaskStackListener(taskListener)
            listenerRegistered = true
        } catch (e: Exception) {
            Log.e(TAG, "Cannot watch the foreground app", e)
        }

        registerReceiver(receiver, IntentFilter(Intent.ACTION_SCREEN_ON), Context.RECEIVER_NOT_EXPORTED)
        evaluateForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        handler.post(evaluate)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (sessionPkg != null) stopSession()
        floating.detach()
        if (listenerRegistered) {
            try {
                ActivityTaskManager.getService().unregisterTaskStackListener(taskListener)
            } catch (e: Exception) {
                Log.w(TAG, "unregisterTaskStackListener failed", e)
            }
        }
        unregisterReceiver(receiver)
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun foregroundPackage(): String? = try {
        ActivityTaskManager.getService().getFocusedRootTaskInfo()?.topActivity?.packageName
    } catch (e: Exception) {
        Log.w(TAG, "Cannot read the foreground app", e)
        null
    }

    private fun evaluateForeground() {
        val enabled = GameSpaceSettings.isEnabled(this)
        val fg = if (enabled) foregroundPackage() else null
        val isGame = fg != null && fg in GameSpaceSettings.games(this)

        if (isGame) {
            handler.removeCallbacks(pauseLater)
            when (sessionPkg) {
                null -> startSession(fg!!)
                fg -> if (paused) resumeSession()
                else -> switchGame(fg!!)
            }
        } else if (sessionPkg != null) {
            if (!enabled) {
                handler.removeCallbacks(pauseLater)
                handler.removeCallbacks(endSession)
                stopSession()
            } else if (!paused && !isFloatingOnTop()) {
                // Short grace period: login dialogs or ads should not even pause the session.
                handler.removeCallbacks(pauseLater)
                handler.postDelayed(pauseLater, EXIT_DELAY_MS)
            }
        }
    }

    /** An app opened in a floating window from the panel: the game is still on screen behind it. */
    private fun isFloatingOnTop(): Boolean = try {
        ActivityTaskManager.getService().getFocusedRootTaskInfo()
            ?.configuration?.windowConfiguration?.windowingMode == WINDOWING_MODE_FREEFORM
    } catch (e: Exception) {
        false
    }

    /**
     * The game left the screen (home, another app): drop the overlay and the engine
     * ceilings, but keep the session for MERGE_MS so a quick look at a message does not
     * split one match into two sessions or make the engine learn again.
     */
    private fun pauseSession() {
        if (sessionPkg == null || paused) return
        Log.i(TAG, "Game paused: $sessionPkg")
        paused = true
        pausedAt = SystemClock.elapsedRealtime()
        handler.removeCallbacks(poll)
        overlay.onSessionEnd()
        engine?.pause()
        updateCallGuard()
        handler.removeCallbacks(endSession)
        handler.postDelayed(endSession, MERGE_MS)
    }

    private fun resumeSession() {
        if (!paused) return
        Log.i(TAG, "Game resumed: $sessionPkg")
        handler.removeCallbacks(endSession)
        paused = false
        pausedTotal += SystemClock.elapsedRealtime() - pausedAt
        if (engine?.resume() == false) engine = null
        applyThermalIfNeeded()
        updateCallGuard()
        overlay.onSessionStart(labelOf(sessionPkg!!))
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    private fun startSession(pkg: String) {
        Log.i(TAG, "Game started: $pkg")
        sessionPkg = pkg
        recordOriginals(pkg)
        applyTweaks()
        resetStats()
        startEngine(pkg)
        updateCallGuard()
        overlay.onSessionStart(labelOf(pkg))
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    private fun switchGame(pkg: String) {
        Log.i(TAG, "Game switched: $sessionPkg -> $pkg")
        handler.removeCallbacks(endSession)
        saveStats()
        stopEngine()
        sessionPkg = pkg
        prefs.edit().putString(GameSpaceSettings.KEY_SESSION_PKG, pkg).commit()
        resetStats()
        startEngine(pkg)
        if (paused) {
            paused = false
            applyThermalIfNeeded()
            handler.removeCallbacks(poll)
            handler.post(poll)
        }
        updateCallGuard()
        overlay.onSessionStart(labelOf(pkg))
    }

    private fun stopSession() {
        if (sessionPkg == null) return
        Log.i(TAG, "Game closed: $sessionPkg")
        handler.removeCallbacks(poll)
        handler.removeCallbacks(endSession)
        handler.removeCallbacks(pauseLater)
        overlay.onSessionEnd()
        saveStats()
        stopEngine()
        sessionPkg = null
        paused = false
        updateCallGuard()
        restoreOriginals()
    }

    private fun labelOf(pkg: String): CharSequence = try {
        packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager)
    } catch (e: Exception) {
        pkg
    }

    // --- Automations ---------------------------------------------------------------------------

    private fun brightnessMode() = Settings.System.getInt(contentResolver,
        Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)

    /** Saved synchronously before anything is changed. */
    private fun recordOriginals(pkg: String) {
        val e = prefs.edit()
            .putString(GameSpaceSettings.KEY_SESSION_PKG, pkg)
            .putInt(GameSpaceSettings.KEY_ORIG_HEADS_UP,
                Settings.Global.getInt(contentResolver, HEADS_UP, 1))
            .putInt(GameSpaceSettings.KEY_ORIG_BRIGHTNESS, brightnessMode())
            .putInt(GameSpaceSettings.KEY_ORIG_ZEN, notifications.currentInterruptionFilter)
        if (HighTouchPolling.isSupported()) {
            e.putBoolean(GameSpaceSettings.KEY_ORIG_TOUCH, HighTouchPolling.isEnabled(this))
        }
        readThermal()?.let { e.putInt(GameSpaceSettings.KEY_ORIG_THERMAL, it) }
        e.commit()
    }

    private fun applyTweaks() {
        val a = overlayActions
        if (GameSpaceSettings.option(this, GameSpaceSettings.KEY_AUTO_BYPASS)) a.setBypass(true)
        if (GameSpaceSettings.option(this, GameSpaceSettings.KEY_AUTO_TOUCH) &&
            a.isTouchSupported() && !a.isTouchOn()) a.setTouch(true)
        if (GameSpaceSettings.option(this, GameSpaceSettings.KEY_NO_HEADS_UP) &&
            a.notificationMode() == GameOverlay.NOTIF_NORMAL) a.setNotificationMode(GameOverlay.NOTIF_QUIET)
        if (GameSpaceSettings.option(this, GameSpaceSettings.KEY_LOCK_BRIGHTNESS) &&
            !a.isBrightnessLocked()) a.setBrightnessLocked(true)
        applyThermalIfNeeded()
    }

    private fun applyThermalIfNeeded() {
        if (sessionPkg == null) return
        val thermal = GameSpaceSettings.thermal(this)
        if (thermal != GameSpaceSettings.THERMAL_KEEP && readThermal() != thermal) {
            writeThermal(thermal)
        }
    }

    /** Profile changed (panel or settings) in the middle of a session. */
    private fun applyThermalSetting() {
        if (sessionPkg == null) return
        if (GameSpaceSettings.thermal(this) == GameSpaceSettings.THERMAL_KEEP) {
            val orig = prefs.getInt(GameSpaceSettings.KEY_ORIG_THERMAL, -1)
            if (orig > 0 && readThermal() != orig) writeThermal(orig)
        } else {
            applyThermalIfNeeded()
        }
    }

    /** Puts back what recordOriginals() saved, then forgets it. */
    private fun restoreOriginals() {
        handler.removeCallbacks(reapplyThermal)
        val cr = contentResolver

        // Bypass for games is only ever ours: always off outside a session.
        Settings.Secure.putInt(cr, ChargeControlService.KEY_BYPASS_GAME, 0)

        if (prefs.contains(GameSpaceSettings.KEY_ORIG_TOUCH)) {
            val orig = prefs.getBoolean(GameSpaceSettings.KEY_ORIG_TOUCH, false)
            if (HighTouchPolling.isSupported() && HighTouchPolling.isEnabled(this) != orig) {
                HighTouchPolling.setEnabled(this, orig)
            }
        } else if (prefs.getBoolean("session_set_touch", false)) {
            HighTouchPolling.setEnabled(this, false) // left by a phase 1 session
        }

        val headsUp = prefs.getInt(GameSpaceSettings.KEY_ORIG_HEADS_UP,
            prefs.getInt("session_prev_heads_up", -1))
        if (headsUp >= 0) Settings.Global.putInt(cr, HEADS_UP, headsUp)

        if (prefs.contains(GameSpaceSettings.KEY_ORIG_BRIGHTNESS)) {
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                prefs.getInt(GameSpaceSettings.KEY_ORIG_BRIGHTNESS,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
        } else if (prefs.getBoolean("session_set_brightness", false)) {
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
        }

        val thermal = prefs.getInt(GameSpaceSettings.KEY_ORIG_THERMAL,
            prefs.getInt("session_prev_thermal", -1))
        if (thermal > 0 && readThermal() != thermal) writeThermal(thermal)

        val zen = prefs.getInt(GameSpaceSettings.KEY_ORIG_ZEN, -1)
        if (zen in NotificationManager.INTERRUPTION_FILTER_ALL..NotificationManager.INTERRUPTION_FILTER_ALARMS) {
            setInterruptionFilter(zen)
        }

        // Only there if the panel changed them.
        if (prefs.contains(GameSpaceSettings.KEY_ORIG_AUTO_ROTATE)) {
            Settings.System.putInt(cr, Settings.System.USER_ROTATION,
                prefs.getInt(GameSpaceSettings.KEY_ORIG_USER_ROTATION, 0))
            Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION,
                prefs.getInt(GameSpaceSettings.KEY_ORIG_AUTO_ROTATE, 1))
        }
        if (prefs.contains(GameSpaceSettings.KEY_ORIG_PEAK_HZ)) {
            // "" = the setting did not exist; null makes readers use their default again.
            Settings.System.putString(cr, PEAK_HZ,
                prefs.getString(GameSpaceSettings.KEY_ORIG_PEAK_HZ, "")?.ifEmpty { null })
            Settings.System.putString(cr, MIN_HZ,
                prefs.getString(GameSpaceSettings.KEY_ORIG_MIN_HZ, "")?.ifEmpty { null })
        }

        val editor = prefs.edit()
        GameSpaceSettings.SESSION_KEYS.forEach { editor.remove(it) }
        editor.commit()
    }

    /** Same path and core policy the thermal profiles of XiaomiParts use. */
    private fun readThermal(): Int? = try {
        val value: Int? = FileUtils.readLineInt(ThermalProfileFragment.THERMAL_PROFILE_PATH)
        value?.takeIf { it > 0 }
    } catch (e: Exception) {
        Log.w(TAG, "Cannot read the thermal profile", e)
        null
    }

    private fun writeThermal(profile: Int) {
        try {
            FileUtils.writeLine(ThermalProfileFragment.THERMAL_PROFILE_PATH, profile)
            CoreControlProfilePolicy.applyForProfile(this, profile)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot set thermal profile $profile", e)
        }
    }

    // --- Hanita FPS Engine ----------------------------------------------------------------------

    private fun startEngine(pkg: String) {
        val mode = GameSpaceSettings.engineMode(this)
        if (mode == FpsEngine.MODE_OFF || !FpsEngine.isAvailable()) return
        engine = FpsEngine(prefs, pkg, mode, GameSpaceSettings.enginePriority(this))
            .takeIf { it.start() }
    }

    /** Closing the engine makes the kernel drop all of its ceilings. */
    private fun stopEngine() {
        engine?.stop()
        engine = null
    }

    private fun restartEngine() {
        val pkg = sessionPkg ?: return
        stopEngine()
        startEngine(pkg)
        if (paused) engine?.pause()
    }

    // --- Session summary -----------------------------------------------------------------------

    private fun batteryIntent() = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    private fun isPlugged() =
        (batteryIntent()?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    private fun resetStats() {
        val b = BatteryInfo.Snapshot(batteryIntent())
        sessionStart = SystemClock.elapsedRealtime()
        sessionWallStart = System.currentTimeMillis()
        fpsSampleCount = 0
        pausedTotal = 0L
        startLevel = b.level
        maxTempTenths = Int.MIN_VALUE
        fpsSum = 0L
        fpsCount = 0
        wattsSum = 0.0
        wattsCount = 0
    }

    private fun saveStats() {
        val pkg = sessionPkg ?: return
        // Time actually spent in the game: pauses (home, other apps) do not count.
        val now = SystemClock.elapsedRealtime()
        val duration = now - sessionStart - pausedTotal - (if (paused) now - pausedAt else 0L)
        if (duration < MIN_SESSION_MS) return
        val b = BatteryInfo.Snapshot(batteryIntent())
        val e = engine?.summary()
        val session = SessionHistory.Session(
            pkg = pkg,
            start = sessionWallStart,
            durationMs = duration,
            avgFps = if (fpsCount > 0) (fpsSum / fpsCount).toInt() else -1,
            stablePercent = e?.stablePercent ?: SessionHistory.stablePercent(fpsSamples, fpsSampleCount),
            maxTempTenths = maxTempTenths,
            avgMilliwatts = if (wattsCount > 0) (wattsSum / wattsCount * 1000).toInt() else -1,
            batteryDelta = b.level - startLevel,
            engineTarget = e?.target ?: -1,
            engineCpuMhz = e?.bigCeilingMhz ?: -1,
        )
        // Off the main thread: the history file grows to a few dozen KB.
        val app = applicationContext
        Thread({ SessionHistory.add(app, session) }, "HanitaSessionSave").start()
        prefs.edit()
            .putString(GameSpaceSettings.KEY_LAST_PKG, pkg)
            .putLong(GameSpaceSettings.KEY_LAST_END, System.currentTimeMillis())
            .putLong(GameSpaceSettings.KEY_LAST_DURATION, duration)
            .putInt(GameSpaceSettings.KEY_LAST_BATTERY, b.level - startLevel)
            .putInt(GameSpaceSettings.KEY_LAST_MAX_TEMP, maxTempTenths)
            .putInt(GameSpaceSettings.KEY_LAST_FPS, if (fpsCount > 0) (fpsSum / fpsCount).toInt() else -1)
            .putInt(GameSpaceSettings.KEY_LAST_WATTS,
                if (wattsCount > 0) (wattsSum / wattsCount * 1000).toInt() else -1)
            .also { editor ->
                editor.putInt(GameSpaceSettings.KEY_LAST_ENGINE_TARGET, e?.target ?: -1)
                editor.putInt(GameSpaceSettings.KEY_LAST_ENGINE_STABLE, e?.stablePercent ?: -1)
                editor.putInt(GameSpaceSettings.KEY_LAST_ENGINE_CPU, e?.bigCeilingMhz ?: -1)
            }
            .apply()
    }

    // --- Panel tools ---------------------------------------------------------------------------

    /** Rejects incoming calls while a game is on screen, if the user turned it on. */
    private fun updateCallGuard() {
        val want = sessionPkg != null && !paused &&
            GameSpaceSettings.option(this, GameSpaceSettings.KEY_REJECT_CALLS)
        val tm = getSystemService(TelephonyManager::class.java) ?: return
        if (want && callGuard == null) {
            val guard = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    if (state != TelephonyManager.CALL_STATE_RINGING) return
                    try {
                        @Suppress("DEPRECATION")
                        val ended = getSystemService(TelecomManager::class.java)?.endCall() == true
                        Log.i(TAG, "Incoming call during the game, rejected=$ended")
                        if (ended) {
                            Toast.makeText(this@GameSpaceService, R.string.hub_ov2_call_rejected,
                                Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Cannot reject the call", e)
                    }
                }
            }
            try {
                tm.registerTelephonyCallback(mainExecutor, guard)
                callGuard = guard
            } catch (e: Exception) {
                Log.e(TAG, "Cannot watch calls", e)
            }
        } else if (!want && callGuard != null) {
            try { tm.unregisterTelephonyCallback(callGuard!!) } catch (e: Exception) { }
            callGuard = null
        }
    }

    /**
     * Stops background apps (the same thing the system does when memory runs low, so
     * nothing in use is touched) and reports how much memory came back.
     */
    private fun clearMemory(done: (Int) -> Unit) {
        val keep = setOfNotNull(sessionPkg, packageName, homePackage(), "com.android.systemui")
        Thread({
            val am = getSystemService(ActivityManager::class.java)
            val before = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
            val killed = mutableSetOf<String>()
            try {
                am.runningAppProcesses?.forEach { proc ->
                    if (proc.importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE) return@forEach
                    proc.pkgList?.forEach { pkg ->
                        if (pkg !in keep && killed.add(pkg)) am.killBackgroundProcesses(pkg)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Clear RAM failed", e)
            }
            Thread.sleep(RAM_SETTLE_MS)
            val after = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
            val freed = ((after - before) / MB).toInt().coerceAtLeast(0)
            Log.i(TAG, "Clear RAM: ${killed.size} packages, $freed MB")
            handler.post { done(freed) }
        }, "HanitaClearRam").start()
    }

    /**
     * Asks SystemUI for a normal screenshot (sound, preview, saved to the gallery), the
     * same request the power menu sends.
     */
    private fun screenshot() {
        try {
            ScreenshotHelper(this).takeScreenshot(SCREENSHOT_OTHER, handler) { uri ->
                Log.i(TAG, "Screenshot: ${uri ?: "not saved"}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Screenshot failed", e)
        }
    }

    private fun homePackage(): String? = try {
        packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
    } catch (e: Exception) {
        null
    }

    /**
     * Apps for the floating row: the ones opened from it before, then recent apps.
     * Each comes with its recent task id when it has one (-1 otherwise).
     */
    private fun floatingCandidates(): List<Pair<String, Int>> {
        val skip = setOfNotNull(sessionPkg, packageName, homePackage(), "com.android.systemui")
        val recents = mutableListOf<Pair<String, Int>>()
        try {
            @Suppress("DEPRECATION")
            getSystemService(ActivityManager::class.java)
                .getRecentTasks(MAX_RECENTS, ActivityManager.RECENT_IGNORE_UNAVAILABLE)
                .forEach { t ->
                    val pkg = t.baseIntent?.component?.packageName ?: t.baseActivity?.packageName
                    if (pkg != null) recents += pkg to t.taskId
                }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read recent apps", e)
        }
        val taskOf = recents.groupBy({ it.first }, { it.second }).mapValues { it.value.first() }
        val order = GameSpaceSettings.floatApps(this) + recents.map { it.first }
        return order.distinct()
            .filter { it !in skip && packageManager.getLaunchIntentForPackage(it) != null }
            .take(GameSpaceSettings.MAX_FLOAT_APPS)
            .map { it to (taskOf[it] ?: -1) }
    }

    /** Opens [pkg] in a freeform window over the game (needs freeform window support). */
    private fun launchFloating(pkg: String): Boolean {
        val bounds = getSystemService(android.view.WindowManager::class.java).currentWindowMetrics.bounds
        val w = (bounds.width() * if (bounds.width() > bounds.height()) 0.42 else 0.80).toInt()
        val h = (bounds.height() * if (bounds.width() > bounds.height()) 0.80 else 0.45).toInt()
        val left = bounds.centerX() - w / 2
        val top = bounds.centerY() - h / 2
        val options = ActivityOptions.makeBasic()
        options.setLaunchWindowingMode(WINDOWING_MODE_FREEFORM)
        options.setLaunchBounds(Rect(left, top, left + w, top + h))
        val taskId = floatingCandidates().firstOrNull { it.first == pkg }?.second ?: -1
        return try {
            if (taskId >= 0) {
                ActivityTaskManager.getService().startActivityFromRecents(taskId, options.toBundle())
            } else {
                val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent, options.toBundle())
            }
            GameSpaceSettings.rememberFloatApp(this, pkg)
            floating.attach(pkg)
            Log.i(TAG, "Floating window: $pkg (task $taskId)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Cannot open $pkg in a floating window", e)
            false
        }
    }

    companion object {
        private const val TAG = "HanitaGameSpace"
        private const val HEADS_UP = "heads_up_notifications_enabled"
        private const val EXIT_DELAY_MS = 2_000L
        private const val THERMAL_REAPPLY_DELAY_MS = 1_500L
        private const val MIN_SESSION_MS = 60_000L
        private const val POLL_MS = 1_000L
        private const val MAX_FPS_SAMPLES = 4 * 60 * 60
        private const val MERGE_MS = 60_000L
        private const val WINDOWING_MODE_FREEFORM = 5   // WindowConfiguration.WINDOWING_MODE_FREEFORM
        private const val PEAK_HZ = "peak_refresh_rate"
        private const val MIN_HZ = "min_refresh_rate"
        private const val MB = 1024L * 1024L
        private const val SCREENSHOT_OTHER = 5   // WindowManager.ScreenshotSource
        private const val RAM_SETTLE_MS = 1_000L
        private const val MAX_RECENTS = 15

        fun start(context: Context) {
            context.startService(Intent(context, GameSpaceService::class.java))
        }
    }
}
