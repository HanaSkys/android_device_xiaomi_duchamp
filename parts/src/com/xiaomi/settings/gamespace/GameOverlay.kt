/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Insets
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.xiaomi.settings.R
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The in-game windows of Game Space 2.0:
 *  - an edge handle that opens the panel;
 *  - the panel: two wings on the sides of the screen (live numbers and profile on
 *    the left, controls on the right) over a light scrim; a tap on the scrim closes it;
 *  - the always-on mini monitor and the crosshair.
 * They are system overlays owned by XiaomiParts and never take focus away from the game.
 */
class GameOverlay(private val service: GameSpaceService) {

    interface Actions {
        fun isBypassOn(): Boolean
        fun setBypass(on: Boolean)
        fun isTouchSupported(): Boolean
        fun isTouchOn(): Boolean
        fun setTouch(on: Boolean)
        fun isBrightnessLocked(): Boolean
        fun setBrightnessLocked(on: Boolean)
        /** Screen brightness 1–255; setting it also locks it (manual mode). */
        fun brightness(): Int
        fun setBrightness(value: Int)
        fun volume(): Int
        fun volumeMax(): Int
        fun setVolume(value: Int)
        fun profile(): Int
        fun setProfile(profile: Int)
        /** NOTIF_NORMAL / NOTIF_QUIET / NOTIF_DND */
        fun notificationMode(): Int
        fun setNotificationMode(mode: Int)
        /** Refresh rate the screen is held at, Hz (null if it cannot be read). */
        fun refreshRate(): Int?
        fun isTopRefreshRate(): Boolean
        fun nextRefreshRate()
        fun isRotationLocked(): Boolean
        fun setRotationLocked(on: Boolean)
        fun isRejectingCalls(): Boolean
        fun setRejectingCalls(on: Boolean)
        /** Frees memory in the background; [done] gets the MB freed, on the main thread. */
        fun clearRam(done: (Int) -> Unit)
        fun takeScreenshot()
        fun floatingApps(): List<String>
        fun openFloating(pkg: String): Boolean
    }

    private val context: Context =
        ContextThemeWrapper(service, android.R.style.Theme_DeviceDefault)
    private val wm = service.getSystemService(WindowManager::class.java)
    private val inflater = LayoutInflater.from(context)
    private val density = context.resources.displayMetrics.density
    private val prefs = GameSpaceSettings.prefs(service)
    private val handler = Handler(Looper.getMainLooper())

    private var handle: View? = null
    private var panel: View? = null
    private var mini: TextView? = null
    private var crosshair: View? = null
    private var gameLabel: CharSequence = ""
    private var lastMetrics: GameMetrics? = null

    private val tiles = mutableListOf<Pair<View, () -> Boolean>>()
    private val actions get() = service.overlayActions

    fun onSessionStart(label: CharSequence) {
        gameLabel = label
        applyStyle()
    }

    fun onSessionEnd() {
        removeAll()
    }

    /** Adds or removes windows to match the current options. */
    fun applyStyle() {
        val panelOn = GameSpaceSettings.option(service, GameSpaceSettings.KEY_PANEL)
        val miniOn = GameSpaceSettings.option(service, GameSpaceSettings.KEY_MINI)

        if (panelOn && handle == null) addHandle()
        if (!panelOn) {
            closePanel()
            remove(handle); handle = null
        }

        // Size and position changes need a new window.
        remove(mini); mini = null
        if (miniOn) addMini()

        panel?.let { styleBackgrounds(it) }
        lastMetrics?.let { update(it) }
    }

    fun update(m: GameMetrics) {
        lastMetrics = m
        mini?.text = miniText(m)
        val p = panel ?: return
        p.findViewById<TextView>(R.id.ov_fps).text = m.fps?.toString() ?: DASH
        m.fps?.let { p.findViewById<FpsGraphView>(R.id.ov_graph).push(it) }
        p.findViewById<RingView>(R.id.ov_ring_cpu).set(m.cpuPct,
            m.cpuGhz?.let { "%.1f".format(it) } ?: DASH, service.getString(R.string.hub_ov2_ghz))
        p.findViewById<RingView>(R.id.ov_ring_gpu).set(m.gpuLoadPct,
            m.gpuMhz?.toString() ?: DASH, service.getString(R.string.hub_ov2_mhz))
        p.findViewById<TextView>(R.id.ov_temp).text = m.tempC?.let { "%.0f°".format(it) } ?: DASH
        p.findViewById<TextView>(R.id.ov_watts).text = m.watts?.let { "%.1f W".format(it) } ?: DASH
        p.findViewById<TextView>(R.id.ov_battery).text = m.batteryPct?.let { "$it%" } ?: ""
        p.findViewById<TextView>(R.id.ov_net).text = m.netBytesPerSec?.let { netText(it) } ?: ""
    }

    // --- Handle --------------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun addHandle() {
        val view = inflater.inflate(R.layout.hanita_overlay_handle, null)
        var downX = 0f
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> downX = e.rawX
                MotionEvent.ACTION_UP -> {
                    // A tap or a swipe towards the screen opens the panel.
                    if (abs(e.rawX - downX) < 8 * density || e.rawX > downX) openPanel()
                }
            }
            true
        }
        view.contentDescription = service.getString(R.string.hub_ov_open_panel)
        // With gesture navigation the screen edges belong to "back". Reserve just the
        // handle's own strip so a swipe there reaches us; the rest of the edge keeps "back".
        view.addOnLayoutChangeListener { v, l, t, r, b, _, _, _, _ ->
            v.systemGestureExclusionRects = listOf(Rect(0, 0, r - l, b - t))
        }
        val lp = baseParams(touchable = true).apply {
            width = dp(HANDLE_WIDTH_DP)
            height = dp(HANDLE_HEIGHT_DP)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        if (add(view, lp)) handle = view
    }

    // --- Panel ---------------------------------------------------------------------------------

    private fun openPanel() {
        if (panel != null) return
        val root = FrameLayout(context)
        root.setBackgroundColor(context.getColor(R.color.hub_ov_scrim))
        root.setOnClickListener { closePanel() }   // the wings eat their own taps

        val left = inflater.inflate(R.layout.hanita_overlay_wing_left, root, false)
        val right = inflater.inflate(R.layout.hanita_overlay_wing_right, root, false)
        layoutWings(root, left, right)

        tiles.clear()
        bindLeft(left)
        bindRight(right)
        styleBackgrounds(root)

        val lp = baseParams(touchable = true).apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
        }
        if (add(root, lp)) {
            panel = root
            handle?.visibility = View.GONE
            lastMetrics?.let { update(it) }
            slideIn(left, fromLeft = true)
            slideIn(right, fromLeft = false)
        }
    }

    /** Landscape: one wing on each side, the game stays visible in the middle. Portrait: stacked. */
    private fun layoutWings(root: FrameLayout, left: View, right: View) {
        val bounds = wm.currentWindowMetrics.bounds
        val insets = systemInsets()
        val margin = dp(12)
        if (bounds.width() > bounds.height()) {
            root.addView(scroll(left), FrameLayout.LayoutParams(
                dp(300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.CENTER_VERTICAL,
            ).apply { setMargins(margin + insets.left, margin, 0, margin) })
            root.addView(scroll(right), FrameLayout.LayoutParams(
                dp(340), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL,
            ).apply { setMargins(0, margin, margin + insets.right, margin) })
        } else {
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(left, LinearLayout.LayoutParams(dp(340), ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(right, LinearLayout.LayoutParams(dp(340), ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(10) })
            }
            val sv = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                addView(column)
            }
            root.addView(sv, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
            ).apply { setMargins(margin, margin + insets.top, margin, margin) })
        }
    }

    /** Short screens (or big font sizes) can still reach everything. */
    private fun scroll(wing: View) = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        isFillViewport = false
        addView(wing)
    }

    private fun slideIn(wing: View, fromLeft: Boolean) {
        wing.alpha = 0f
        wing.translationX = dp(40).toFloat() * if (fromLeft) -1 else 1
        wing.animate().alpha(1f).translationX(0f).setDuration(180).start()
    }

    private fun bindLeft(v: View) {
        v.findViewById<TextView>(R.id.ov_game).text = gameLabel
        val segments = listOf(
            R.id.ov_p_eco to GameSpaceSettings.PROFILE_ECO,
            R.id.ov_p_balance to GameSpaceSettings.PROFILE_BALANCE,
            R.id.ov_p_extreme to GameSpaceSettings.PROFILE_EXTREME,
        )
        bindSegments(v, segments, actions::profile) { actions.setProfile(it) }
    }

    private fun bindRight(v: View) {
        val a = actions

        // Brightness: the slider follows a curve so the dark end is not all squeezed together.
        val lock = v.findViewById<ImageView>(R.id.ov_bright_lock)
        val bright = v.findViewById<SeekBar>(R.id.ov_bright)
        lock.isSelected = a.isBrightnessLocked()
        lock.setOnClickListener {
            a.setBrightnessLocked(!a.isBrightnessLocked())
            lock.isSelected = a.isBrightnessLocked()
        }
        bright.progress = brightnessToSlider(a.brightness())
        bright.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                a.setBrightness(sliderToBrightness(progress))
                lock.isSelected = true
            }
        })

        val volume = v.findViewById<SeekBar>(R.id.ov_volume)
        volume.max = a.volumeMax()
        volume.progress = a.volume()
        volume.setOnSeekBarChangeListener(object : SimpleSeek() {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) a.setVolume(progress)
            }
        })

        v.findViewById<View>(R.id.ov_shot).setOnClickListener {
            closePanel()
            // Let the panel leave the screen first, so it is not in the picture.
            handler.postDelayed({ a.takeScreenshot() }, SCREENSHOT_DELAY_MS)
        }

        bindSegments(v, listOf(
            R.id.ov_n_normal to NOTIF_NORMAL,
            R.id.ov_n_quiet to NOTIF_QUIET,
            R.id.ov_n_dnd to NOTIF_DND,
        ), a::notificationMode) { a.setNotificationMode(it) }

        // Tiles
        val hz = v.findViewById<View>(R.id.ov_t_hz)
        val hzText = v.findViewById<TextView>(R.id.ov_t_hz_text)
        fun showHz() {
            hzText.text = a.refreshRate()?.let { service.getString(R.string.hub_ov2_t_hz, it) } ?: DASH
            hz.isSelected = a.isTopRefreshRate()
        }
        showHz()
        hz.setOnClickListener {
            a.nextRefreshRate()
            // The display takes a moment to switch modes.
            handler.postDelayed({ if (panel != null) showHz() }, HZ_SETTLE_MS)
            showHz()
        }

        if (a.isTouchSupported()) {
            bindTile(v, R.id.ov_t_touch, a::isTouchOn) { a.setTouch(it) }
        } else {
            v.findViewById<View>(R.id.ov_t_touch).visibility = View.GONE
        }
        bindTile(v, R.id.ov_t_bypass, a::isBypassOn) { a.setBypass(it) }
        bindTile(v, R.id.ov_t_crosshair, { crosshair != null }) { setCrosshair(it) }
        bindTile(v, R.id.ov_t_rotation, a::isRotationLocked) { a.setRotationLocked(it) }
        bindTile(v, R.id.ov_t_calls, a::isRejectingCalls) { a.setRejectingCalls(it) }
        bindTile(v, R.id.ov_t_mini,
            { GameSpaceSettings.option(service, GameSpaceSettings.KEY_MINI) }) {
            prefs.edit().putBoolean(GameSpaceSettings.KEY_MINI, it).apply()
        }

        val ram = v.findViewById<View>(R.id.ov_t_ram)
        ram.setOnClickListener {
            if (ram.isSelected) return@setOnClickListener   // already working
            ram.isSelected = true
            a.clearRam { mb ->
                ram.isSelected = false
                toast(if (mb > 0) service.getString(R.string.hub_ov2_ram_freed, mb)
                      else service.getString(R.string.hub_ov2_ram_nothing))
            }
        }

        bindFloating(v)
    }

    private fun bindFloating(v: View) {
        val row = v.findViewById<LinearLayout>(R.id.ov_float)
        val apps = actions.floatingApps()
        val empty = v.findViewById<View>(R.id.ov_float_empty)
        if (apps.isEmpty()) {
            row.visibility = View.GONE
            empty.visibility = View.VISIBLE
            return
        }
        val pm = service.packageManager
        apps.forEachIndexed { i, pkg ->
            val icon = try { pm.getApplicationIcon(pkg) } catch (e: Exception) { return@forEachIndexed }
            val label = try { pm.getApplicationInfo(pkg, 0).loadLabel(pm) } catch (e: Exception) { pkg }
            val iv = ImageView(context).apply {
                setImageDrawable(icon)
                contentDescription = label
                setPadding(dp(3), dp(3), dp(3), dp(3))
                setBackgroundResource(R.drawable.bg_ov_round)
                setOnClickListener {
                    closePanel()
                    if (!actions.openFloating(pkg)) toast(service.getString(R.string.hub_ov2_float_failed))
                }
            }
            row.addView(iv, LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                if (i > 0) marginStart = dp(8)
            })
        }
    }

    private fun closePanel() {
        val p = panel ?: return
        remove(p)
        panel = null
        tiles.clear()
        handle?.visibility = View.VISIBLE
    }

    private fun bindTile(root: View, id: Int, state: () -> Boolean, set: (Boolean) -> Unit) {
        val tile = root.findViewById<View>(id)
        tile.isSelected = state()
        tile.setOnClickListener {
            set(!state())
            refreshTiles()
        }
        tiles += tile to state
    }

    private fun bindSegments(root: View, items: List<Pair<Int, Int>>, current: () -> Int, set: (Int) -> Unit) {
        val views = items.map { (id, value) -> root.findViewById<View>(id) to value }
        fun show() {
            val now = current()
            views.forEach { (view, value) -> view.isSelected = value == now }
        }
        views.forEach { (view, value) ->
            view.setOnClickListener {
                set(value)
                show()
            }
        }
        show()
    }

    fun refreshTiles() {
        tiles.forEach { (tile, state) -> tile.isSelected = state() }
        panel?.let { styleBackgrounds(it) }
    }

    // --- Crosshair -----------------------------------------------------------------------------

    private fun setCrosshair(on: Boolean) {
        if (!on) {
            remove(crosshair); crosshair = null
            return
        }
        if (crosshair != null) return
        val view = ImageView(context).apply { setImageResource(R.drawable.ov_crosshair) }
        val lp = baseParams(touchable = false).apply {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.CENTER
        }
        if (add(view, lp)) crosshair = view
    }

    // --- Mini monitor --------------------------------------------------------------------------

    private fun addMini() {
        val view = inflater.inflate(R.layout.hanita_overlay_mini, null) as TextView
        val size = GameSpaceSettings.miniSize(service)
        view.textSize = when (size) {
            GameSpaceSettings.SIZE_SMALL -> 11f
            GameSpaceSettings.SIZE_LARGE -> 16f
            else -> 13f
        }
        view.background = view.background.mutate().also { it.alpha = alphaByte() }
        val right = GameSpaceSettings.miniPosition(service) == GameSpaceSettings.POS_RIGHT
        val insets = systemInsets()
        val lp = baseParams(touchable = false).apply {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or if (right) Gravity.END else Gravity.START
            x = dp(12) + if (right) insets.right else insets.left
            y = dp(6) + insets.top
        }
        if (add(view, lp)) {
            mini = view
            view.text = lastMetrics?.let { miniText(it) } ?: DASH
        }
    }

    private fun miniText(m: GameMetrics): String {
        val parts = mutableListOf(service.getString(R.string.hub_ov_fps_value, m.fps?.toString() ?: DASH))
        m.tempC?.let { parts += "%.0f°C".format(it) }
        m.watts?.let { parts += "%.1f W".format(it) }
        return parts.joinToString("  ·  ")
    }

    // --- Helpers -------------------------------------------------------------------------------

    private fun netText(bytesPerSec: Long): String = when {
        bytesPerSec >= 1_000_000 -> "%.1f MB/s".format(bytesPerSec / 1_000_000f)
        else -> "${bytesPerSec / 1000} KB/s"
    }

    private fun brightnessToSlider(value: Int): Int =
        ((value.coerceIn(1, 255) / 255.0).pow(1 / GAMMA) * 1000).roundToInt()

    private fun sliderToBrightness(progress: Int): Int =
        ((progress / 1000.0).pow(GAMMA) * 255).roundToInt().coerceIn(1, 255)

    private fun toast(text: String) = Toast.makeText(service, text, Toast.LENGTH_SHORT).show()

    /**
     * Status bar and cutout, even while the game hides the bars, so the windows never
     * sit under the clock or the camera.
     */
    private fun systemInsets(): Insets = try {
        wm.currentWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
    } catch (e: Exception) {
        Insets.NONE
    }

    private fun alphaByte() = (GameSpaceSettings.opacity(service) * 255 / 100f).roundToInt()

    /** Opacity applies to the surfaces; text stays solid (with a shadow) so it is always readable. */
    private fun styleBackgrounds(root: View) {
        val a = alphaByte()
        fun tint(v: View?) {
            val bg: Drawable = v?.background ?: return
            v.background = bg.mutate().also { it.alpha = a }
        }
        tint(root.findViewById(R.id.ov_wing_left))
        tint(root.findViewById(R.id.ov_wing_right))
    }

    /**
     * Touchable windows (handle, panel) are application overlays: secure system overlays
     * are forced untouchable by the window manager. Windows from XiaomiParts are still
     * trusted overlays (INTERNAL_SYSTEM_WINDOW), so they never block the game's touches.
     * The mini monitor and the crosshair never take touches, so they use the secure
     * overlay above everything.
     */
    private fun baseParams(touchable: Boolean) = WindowManager.LayoutParams(
        if (touchable) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_SECURE_SYSTEM_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT,
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        title = "HanitaGameSpace"
    }

    private fun add(view: View, lp: WindowManager.LayoutParams): Boolean = try {
        wm.addView(view, lp)
        true
    } catch (e: Exception) {
        Log.e(TAG, "Cannot add overlay window", e)
        false
    }

    private fun remove(view: View?) {
        if (view == null) return
        try { wm.removeViewImmediate(view) } catch (e: Exception) { Log.w(TAG, "removeView", e) }
    }

    private fun removeAll() {
        handler.removeCallbacksAndMessages(null)
        closePanel()
        remove(handle); handle = null
        remove(mini); mini = null
        remove(crosshair); crosshair = null
        lastMetrics = null
    }

    private fun dp(v: Int) = (v * density).roundToInt()

    private abstract class SimpleSeek : SeekBar.OnSeekBarChangeListener {
        override fun onStartTrackingTouch(sb: SeekBar) {}
        override fun onStopTrackingTouch(sb: SeekBar) {}
    }

    companion object {
        private const val TAG = "HanitaGameOverlay"
        private const val DASH = "—"
        private const val HANDLE_WIDTH_DP = 36
        private const val HANDLE_HEIGHT_DP = 160
        private const val SCREENSHOT_DELAY_MS = 350L
        private const val HZ_SETTLE_MS = 600L
        private const val GAMMA = 2.2

        const val NOTIF_NORMAL = 0
        const val NOTIF_QUIET = 1
        const val NOTIF_DND = 2
    }
}
