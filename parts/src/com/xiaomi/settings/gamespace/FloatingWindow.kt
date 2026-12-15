/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.ActivityTaskManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.xiaomi.settings.R
import kotlin.math.roundToInt

/**
 * Window controls for an app opened from the panel in a freeform window. Without
 * desktop mode the system draws no title bar on freeform windows, so the app could
 * not be moved, resized or closed. This adds a sakura title bar above the window
 * (drag it to move; full screen and close buttons) and a handle on its bottom-right
 * corner to resize it. Both follow the task and go away when it closes or is hidden.
 */
class FloatingWindow(private val base: Context) {

    private val context = ContextThemeWrapper(base, android.R.style.Theme_DeviceDefault)
    private val wm = base.getSystemService(WindowManager::class.java)
    private val density = base.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val atm get() = ActivityTaskManager.getService()

    private var taskId = -1
    private var pkg: String? = null
    private val bounds = Rect()
    private var caption: View? = null
    private var corner: View? = null
    private var lastResize = 0L
    private var pendingResize = false

    private val captionHeight get() = dp(CAPTION_DP)

    /** Called right after the app was asked to open freeform; finds its task once it is there. */
    fun attach(pkg: String) {
        detach()
        this.pkg = pkg
        var tries = 0
        val find = object : Runnable {
            override fun run() {
                val info = freeformTaskOf(pkg)
                if (info != null) {
                    taskId = info.taskId
                    bounds.set(info.bounds)
                    show()
                } else if (++tries < FIND_TRIES) {
                    handler.postDelayed(this, FIND_STEP_MS)
                } else {
                    Log.w(TAG, "$pkg did not open in a freeform window")
                }
            }
        }
        handler.postDelayed(find, FIND_STEP_MS)
    }

    /** Task changes: follow the window, hide the controls while it is hidden, drop them when it is gone. */
    fun onTaskStackChanged() {
        if (taskId < 0) return
        val info = rootTask(taskId)
        if (info == null || info.configuration.windowConfiguration.windowingMode != WINDOWING_MODE_FREEFORM) {
            detach()
            return
        }
        val visible = info.visible
        caption?.visibility = if (visible) View.VISIBLE else View.GONE
        corner?.visibility = if (visible) View.VISIBLE else View.GONE
        if (caption == null && visible) {
            bounds.set(info.bounds)
            show()
        } else if (visible && info.bounds != bounds && !pendingResize) {
            bounds.set(info.bounds)
            place()
        }
    }

    fun detach() {
        handler.removeCallbacksAndMessages(null)
        remove(caption); caption = null
        remove(corner); corner = null
        taskId = -1
    }

    // --- Windows -------------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun show() {
        if (caption != null) return
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_ov_caption)
            setPadding(dp(10), 0, dp(4), 0)
        }
        val pm = base.packageManager
        val p = pkg
        if (p != null) {
            try {
                bar.addView(ImageView(context).apply { setImageDrawable(pm.getApplicationIcon(p)) },
                    LinearLayout.LayoutParams(dp(20), dp(20)))
            } catch (e: Exception) { }
        }
        bar.addView(TextView(context).apply {
            text = p?.let { try { pm.getApplicationInfo(it, 0).loadLabel(pm) } catch (e: Exception) { it } }
            setTextColor(base.getColor(R.color.hub_ov_text))
            textSize = 13f
            typeface = base.resources.getFont(R.font.hanita_rajdhani)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
        })
        bar.addView(button(R.drawable.ic_ov_fullscreen, R.string.hub_ov2_float_full) { toFullscreen() })
        bar.addView(button(R.drawable.ic_ov_close, R.string.hub_ov2_float_close) { close() })

        // Drag the bar to move the window.
        var downX = 0f
        var downY = 0f
        val start = Rect()
        bar.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; start.set(bounds)
                    focusTask()
                }
                MotionEvent.ACTION_MOVE -> {
                    val r = Rect(start).apply { offset((e.rawX - downX).toInt(), (e.rawY - downY).toInt()) }
                    clampMove(r)
                    bounds.set(r)
                    place()
                    resizeTask(final = false)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resizeTask(final = true)
            }
            true
        }

        val handle = FrameLayout(context).apply {
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_ov_resize) },
                FrameLayout.LayoutParams(dp(18), dp(18), Gravity.END or Gravity.BOTTOM))
            contentDescription = base.getString(R.string.hub_ov2_float_resize)
        }
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; start.set(bounds)
                    focusTask()
                }
                MotionEvent.ACTION_MOVE -> {
                    val r = Rect(start).apply {
                        right += (e.rawX - downX).toInt()
                        bottom += (e.rawY - downY).toInt()
                    }
                    clampSize(r)
                    bounds.set(r)
                    place()
                    resizeTask(final = false)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> resizeTask(final = true)
            }
            true
        }

        if (add(bar, params()) && add(handle, params())) {
            caption = bar
            corner = handle
            place()
        } else {
            remove(bar); remove(handle)
        }
    }

    private fun button(icon: Int, label: Int, onClick: () -> Unit) = ImageView(context).apply {
        setImageResource(icon)
        imageTintList = base.getColorStateList(R.color.hub_ov_tile_fg)
        setPadding(dp(7), dp(7), dp(7), dp(7))
        contentDescription = base.getString(label)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(dp(CAPTION_DP), dp(CAPTION_DP))
    }

    /** The bar sits right on top of the window, the handle on its bottom-right corner. */
    private fun place() {
        caption?.let { v ->
            val lp = v.layoutParams as WindowManager.LayoutParams
            lp.x = bounds.left
            lp.y = bounds.top - captionHeight
            lp.width = bounds.width()
            lp.height = captionHeight
            update(v, lp)
        }
        corner?.let { v ->
            val lp = v.layoutParams as WindowManager.LayoutParams
            val size = dp(HANDLE_DP)
            lp.x = bounds.right - size + dp(6)
            lp.y = bounds.bottom - size + dp(6)
            lp.width = size
            lp.height = size
            update(v, lp)
        }
    }

    private fun screen(): Rect = wm.currentWindowMetrics.bounds

    private fun clampMove(r: Rect) {
        val s = screen()
        val dx = when {
            r.left < s.left -> s.left - r.left
            r.right > s.right -> s.right - r.right
            else -> 0
        }
        val minTop = s.top + captionHeight
        val dy = when {
            r.top < minTop -> minTop - r.top
            r.bottom > s.bottom -> s.bottom - r.bottom
            else -> 0
        }
        r.offset(dx, dy)
    }

    private fun clampSize(r: Rect) {
        val s = screen()
        r.right = r.right.coerceIn(r.left + dp(MIN_W_DP), s.right)
        r.bottom = r.bottom.coerceIn(r.top + dp(MIN_H_DP), s.bottom)
    }

    // --- Task ----------------------------------------------------------------------------------

    /** Resizing a task is not free: at most every RESIZE_STEP_MS while dragging, always at the end. */
    private fun resizeTask(final: Boolean) {
        if (taskId < 0) return
        val now = SystemClock.uptimeMillis()
        if (!final && now - lastResize < RESIZE_STEP_MS) {
            pendingResize = true
            return
        }
        lastResize = now
        pendingResize = false
        try {
            atm.resizeTask(taskId, Rect(bounds), RESIZE_MODE_USER)
        } catch (e: Exception) {
            Log.w(TAG, "resizeTask failed", e)
        }
    }

    private fun focusTask() {
        try { atm.setFocusedTask(taskId) } catch (e: Exception) { }
    }

    private fun toFullscreen() {
        val id = taskId
        detach()
        try {
            val options = ActivityOptions.makeBasic()
            options.setLaunchWindowingMode(WINDOWING_MODE_FULLSCREEN)
            atm.startActivityFromRecents(id, options.toBundle())
        } catch (e: Exception) {
            Log.e(TAG, "Cannot make task $id full screen", e)
        }
    }

    private fun close() {
        val id = taskId
        detach()
        try { atm.removeTask(id) } catch (e: Exception) { Log.e(TAG, "Cannot close task $id", e) }
    }

    private fun rootTask(id: Int): ActivityTaskManager.RootTaskInfo? = try {
        atm.getAllRootTaskInfos().firstOrNull { it.taskId == id || it.childTaskIds?.contains(id) == true }
    } catch (e: Exception) {
        null
    }

    private fun freeformTaskOf(pkg: String): ActivityTaskManager.RootTaskInfo? = try {
        atm.getAllRootTaskInfos().firstOrNull {
            it.configuration.windowConfiguration.windowingMode == WINDOWING_MODE_FREEFORM &&
                (it.topActivity?.packageName == pkg || it.baseActivity?.packageName == pkg)
        }
    } catch (e: Exception) {
        null
    }

    // --- Window helpers ------------------------------------------------------------------------

    private fun params() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        title = "HanitaGameSpace"
        width = 1
        height = 1
    }

    private fun add(view: View, lp: WindowManager.LayoutParams): Boolean = try {
        wm.addView(view, lp)
        true
    } catch (e: Exception) {
        Log.e(TAG, "Cannot add window controls", e)
        false
    }

    private fun update(view: View, lp: WindowManager.LayoutParams) {
        try { wm.updateViewLayout(view, lp) } catch (e: Exception) { }
    }

    private fun remove(view: View?) {
        if (view == null) return
        try { wm.removeViewImmediate(view) } catch (e: Exception) { }
    }

    private fun dp(v: Int) = (v * density).roundToInt()

    companion object {
        private const val TAG = "HanitaFloating"
        private const val WINDOWING_MODE_FULLSCREEN = 1   // WindowConfiguration
        private const val WINDOWING_MODE_FREEFORM = 5
        private const val RESIZE_MODE_USER = 1            // ActivityTaskManager
        private const val CAPTION_DP = 34
        private const val HANDLE_DP = 30
        private const val MIN_W_DP = 260
        private const val MIN_H_DP = 200
        private const val FIND_STEP_MS = 150L
        private const val FIND_TRIES = 14
        private const val RESIZE_STEP_MS = 32L
    }
}
