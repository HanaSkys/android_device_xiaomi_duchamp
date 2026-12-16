/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Outline
import android.os.BatteryManager
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.xiaomi.settings.R
import com.xiaomi.settings.hub.GamePickerActivity
import com.xiaomi.settings.hub.HubGameSpaceActivity
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Game Space lobby (landscape, full screen): your games with what you have played,
 * a big Play button, and a Stats tab with play time per day and the latest sessions.
 * Everything comes from SessionHistory; nothing here is made up.
 */
class GameLobbyActivity : Activity() {

    private val prefs by lazy { GameSpaceSettings.prefs(this) }
    private val inflater by lazy { LayoutInflater.from(this) }

    private var sessions = emptyList<SessionHistory.Session>()
    private var totals = emptyMap<String, SessionHistory.GameTotals>()
    private var games = emptyList<String>()
    private var selected: String? = null
    private var statsTab = false
    private var monthRange = false

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        runOnUiThread { refreshLobby() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.hanita_lobby)
        selected = savedInstanceState?.getString(STATE_SELECTED)
        statsTab = savedInstanceState?.getBoolean(STATE_STATS) ?: false
        monthRange = savedInstanceState?.getBoolean(STATE_MONTH) ?: false

        immersive()
        // Keep clear of the camera cutout on the side the phone is turned to.
        findViewById<View>(R.id.lobby_root).setOnApplyWindowInsetsListener { v, insets ->
            val cut = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
            v.setPadding(cut.left, 0, cut.right, 0)
            insets
        }

        findViewById<View>(R.id.tab_lobby).setOnClickListener { showTab(stats = false) }
        findViewById<View>(R.id.tab_stats).setOnClickListener { showTab(stats = true) }
        findViewById<View>(R.id.stats_week).setOnClickListener { monthRange = false; refreshStats() }
        findViewById<View>(R.id.stats_month).setOnClickListener { monthRange = true; refreshStats() }
        findViewById<View>(R.id.lobby_profile).setOnClickListener {
            // Eco → Balance → Extreme → Eco
            GameSpaceSettings.setProfile(this, (GameSpaceSettings.profile(this) + 1) % 3)
        }
        findViewById<View>(R.id.lobby_settings).setOnClickListener {
            startActivity(Intent(this, HubGameSpaceActivity::class.java))
        }
        findViewById<View>(R.id.lobby_dnd).setOnClickListener { toggleDnd() }
        findViewById<View>(R.id.lobby_play).setOnClickListener { play() }
    }

    override fun onResume() {
        super.onResume()
        immersive()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        showBattery()
        refreshDnd()
        // The history file is small, but keep disk reads off the main thread.
        Thread({
            val all = SessionHistory.all(this)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                sessions = all
                totals = SessionHistory.totalsByGame(all)
                showTab(statsTab)
            }
        }, "HanitaLobbyLoad").start()
        showTab(statsTab)
    }

    override fun onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SELECTED, selected)
        outState.putBoolean(STATE_STATS, statsTab)
        outState.putBoolean(STATE_MONTH, monthRange)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    private fun immersive() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun showTab(stats: Boolean) {
        statsTab = stats
        findViewById<View>(R.id.tab_lobby).isSelected = !stats
        findViewById<View>(R.id.tab_stats).isSelected = stats
        findViewById<View>(R.id.lobby_page).visibility = if (stats) View.GONE else View.VISIBLE
        findViewById<View>(R.id.stats_page).visibility = if (stats) View.VISIBLE else View.GONE
        findViewById<View>(R.id.lobby_emblem).visibility = if (stats) View.GONE else View.VISIBLE
        findViewById<View>(R.id.lobby_profile).visibility = if (stats) View.GONE else View.VISIBLE
        findViewById<View>(R.id.stats_ranges).visibility = if (stats) View.VISIBLE else View.GONE
        updateHeading()
        if (stats) refreshStats() else refreshLobby()
    }

    private fun updateHeading() {
        val tv = findViewById<TextView>(R.id.lobby_heading)
        tv.text = SpannableStringBuilder().apply {
            append(getString(R.string.lobby_brand))
            append(getString(R.string.lobby_dot), ForegroundColorSpan(getColor(R.color.hub_ov_accent)),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val start = length
            append(getString(if (statsTab) R.string.stats_title else R.string.lobby_title))
            setSpan(ForegroundColorSpan(0xFFFFB3C9.toInt()), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            setSpan(RelativeSizeSpan(0.75f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    // --- Lobby ---------------------------------------------------------------------------------

    private fun refreshLobby() {
        val profile = when (GameSpaceSettings.profile(this)) {
            GameSpaceSettings.PROFILE_ECO -> getString(R.string.hub_ov2_p_eco)
            GameSpaceSettings.PROFILE_EXTREME -> getString(R.string.hub_ov2_p_extreme)
            else -> getString(R.string.hub_ov2_p_balance)
        }
        findViewById<TextView>(R.id.lobby_profile).text =
            getString(R.string.lobby_profile, profile.uppercase(Locale.getDefault()))

        // Most recently played first, then by name.
        val pm = packageManager
        val installed = GameSpaceSettings.games(this).filter { pm.getLaunchIntentForPackage(it) != null }
        games = installed.sortedWith(compareByDescending<String> { totals[it]?.lastPlayed ?: 0L }
            .thenBy { labelOf(it).toString().lowercase(Locale.getDefault()) })
        if (selected !in games) selected = games.firstOrNull()

        val list = findViewById<LinearLayout>(R.id.lobby_games)
        list.removeAllViews()
        games.forEach { pkg -> list.addView(gameRow(pkg, list)) }
        val add = inflater.inflate(R.layout.hanita_lobby_add_row, list, false)
        add.setOnClickListener { startActivity(Intent(this, GamePickerActivity::class.java)) }
        list.addView(add)

        showSelected()
    }

    private fun gameRow(pkg: String, parent: LinearLayout): View {
        val row = inflater.inflate(R.layout.hanita_lobby_game_row, parent, false)
        val icon = row.findViewById<ImageView>(R.id.row_icon)
        try { icon.setImageDrawable(packageManager.getApplicationIcon(pkg)) } catch (e: Exception) { }
        icon.clipToOutline = true
        icon.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, 10 * resources.displayMetrics.density)
            }
        }
        row.findViewById<TextView>(R.id.row_name).text = labelOf(pkg)
        row.findViewById<TextView>(R.id.row_last).text = totals[pkg]?.let {
            getString(R.string.lobby_last_format, whenText(it.lastPlayed), durationText(it.playedMs))
        } ?: getString(R.string.lobby_never)
        row.tag = pkg
        row.isSelected = pkg == selected
        row.setOnClickListener {
            selected = pkg
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i)
                child.isSelected = child.tag == pkg
            }
            showSelected()
        }
        // Long press: straight into the game.
        row.setOnLongClickListener { selected = pkg; play(); true }
        return row
    }

    private fun showSelected() {
        val enabled = GameSpaceSettings.isEnabled(this)
        val pkg = selected
        val title = findViewById<TextView>(R.id.lobby_game_title)
        val ready = findViewById<TextView>(R.id.lobby_ready)
        val play = findViewById<TextView>(R.id.lobby_play)
        val stats = findViewById<View>(R.id.lobby_stats)
        val engine = findViewById<TextView>(R.id.lobby_engine)

        when {
            !enabled -> {
                ready.text = getString(R.string.lobby_off_title)
                title.text = pkg?.let { labelOf(it).toString().uppercase(Locale.getDefault()) } ?: ""
                play.text = getString(R.string.lobby_turn_on)
            }
            pkg == null -> {
                ready.text = ""
                title.text = getString(R.string.lobby_empty_title)
                play.text = getString(R.string.lobby_add_game)
            }
            else -> {
                ready.text = getString(R.string.lobby_ready)
                title.text = labelOf(pkg).toString().uppercase(Locale.getDefault())
                play.text = getString(R.string.lobby_play)
            }
        }

        val t = pkg?.let { totals[it] }
        stats.visibility = if (pkg != null) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.lobby_hours).text = t?.let { hoursText(it.playedMs) } ?: dash()
        findViewById<TextView>(R.id.lobby_fps).text =
            t?.avgFps?.takeIf { it > 0 }?.let { getString(R.string.lobby_fps_value, it) } ?: dash()
        findViewById<TextView>(R.id.lobby_temp).text =
            t?.maxTempTenths?.takeIf { it > 0 }?.let { getString(R.string.lobby_temp_value, (it + 5) / 10) } ?: dash()

        val mode = GameSpaceSettings.engineMode(this)
        engine.visibility = if (pkg != null) View.VISIBLE else View.GONE
        engine.text = if (mode == FpsEngine.MODE_OFF) getString(R.string.lobby_engine_off) else {
            val modeText = if (mode == FpsEngine.MODE_AUTO) getString(R.string.hub_gs_engine_auto)
                           else getString(R.string.lobby_engine_fixed, mode)
            val priority = when (GameSpaceSettings.enginePriority(this)) {
                FpsEngine.PRIORITY_TEMPERATURE -> getString(R.string.hub_gs_engine_temp)
                FpsEngine.PRIORITY_SMOOTH -> getString(R.string.hub_gs_engine_smooth)
                else -> getString(R.string.hub_gs_engine_balance)
            }
            getString(R.string.lobby_engine, modeText, priority)
        }
    }

    private fun play() {
        if (!GameSpaceSettings.isEnabled(this)) {
            prefs.edit().putBoolean(GameSpaceSettings.KEY_ENABLED, true).apply()
            GameSpaceService.start(this)
            return
        }
        val pkg = selected
        if (pkg == null) {
            startActivity(Intent(this, GamePickerActivity::class.java))
            return
        }
        val launch = packageManager.getLaunchIntentForPackage(pkg) ?: return
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // --- Stats ---------------------------------------------------------------------------------

    private fun refreshStats() {
        findViewById<View>(R.id.stats_week).isSelected = !monthRange
        findViewById<View>(R.id.stats_month).isSelected = monthRange

        val days = if (monthRange) 28 else 7
        val since = startOfDay(days - 1)
        val inRange = sessions.filter { it.start >= since }

        val playedMs = inRange.sumOf { it.durationMs }
        findViewById<TextView>(R.id.stats_total).text = durationText(playedMs)
        findViewById<TextView>(R.id.stats_count).text = inRange.size.toString()
        val withStable = inRange.filter { it.stablePercent >= 0 && it.durationMs > 0 }
        val stableTime = withStable.sumOf { it.durationMs }
        val avgStable = if (stableTime > 0) {
            (withStable.sumOf { it.stablePercent.toLong() * it.durationMs } / stableTime).toInt()
        } else -1
        findViewById<TextView>(R.id.stats_stable).apply {
            text = if (avgStable >= 0) getString(R.string.lobby_percent, avgStable) else dash()
            setTextColor(stableColor(avgStable))
        }

        val perDay = SessionHistory.minutesPerDay(sessions, days)
        val chart = findViewById<PlayTimeChartView>(R.id.stats_chart)
        if (monthRange) {
            // Four weeks, oldest first.
            val weeks = IntArray(4) { w -> (0 until 7).sumOf { d -> perDay[w * 7 + d] } }
            chart.set(weeks, (1..4).map { getString(R.string.stats_week_label, it) })
        } else {
            // Two letters ("Lu", "Ma", "Mi"…): one letter repeats in Spanish (M = martes and miércoles).
            val fmt = SimpleDateFormat("EEE", Locale.getDefault())
            val labels = (6 downTo 0).map { back ->
                fmt.format(Date(startOfDay(back))).replace(".", "").take(2)
                    .replaceFirstChar { it.titlecase(Locale.getDefault()) }
            }
            chart.set(perDay, labels)
        }

        val list = findViewById<LinearLayout>(R.id.stats_sessions)
        list.removeAllViews()
        inRange.take(MAX_ROWS).forEach { s ->
            val row = inflater.inflate(R.layout.hanita_lobby_session_row, list, false)
            row.findViewById<TextView>(R.id.s_game).text = labelOf(s.pkg)
            row.findViewById<TextView>(R.id.s_when).text = sessionWhen(s.start)
            row.findViewById<TextView>(R.id.s_time).text = shortDuration(s.durationMs)
            row.findViewById<TextView>(R.id.s_fps).text =
                s.avgFps.takeIf { it > 0 }?.let { getString(R.string.lobby_fps_value, it) } ?: dash()
            row.findViewById<TextView>(R.id.s_stable).apply {
                text = s.stablePercent.takeIf { it >= 0 }?.let { getString(R.string.lobby_percent, it) } ?: dash()
                setTextColor(stableColor(s.stablePercent))
            }
            row.findViewById<TextView>(R.id.s_temp).text =
                s.maxTempTenths.takeIf { it > 0 }?.let { getString(R.string.lobby_temp_value, (it + 5) / 10) } ?: dash()
            // Power is only measured on battery (it reads -1 while charging).
            row.findViewById<TextView>(R.id.s_power).text =
                s.avgMilliwatts.takeIf { it > 0 }?.let { getString(R.string.lobby_watts, it / 1000f) } ?: dash()
            list.addView(row)
        }
        findViewById<View>(R.id.stats_empty).visibility = if (inRange.isEmpty()) View.VISIBLE else View.GONE
    }

    // --- Quick buttons -------------------------------------------------------------------------

    private val notifications get() = getSystemService(NotificationManager::class.java)

    private fun toggleDnd() {
        val on = notifications.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL
        try {
            notifications.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_ALL
                                                else NotificationManager.INTERRUPTION_FILTER_PRIORITY)
        } catch (e: Exception) { }
        refreshDnd()
    }

    private fun refreshDnd() {
        findViewById<View>(R.id.lobby_dnd).isSelected =
            notifications.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL
    }

    private fun showBattery() {
        val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        findViewById<TextView>(R.id.lobby_battery).text =
            if (level >= 0 && scale > 0) getString(R.string.lobby_battery, level * 100 / scale) else ""
    }

    // --- Text helpers --------------------------------------------------------------------------

    private fun labelOf(pkg: String): CharSequence = try {
        packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager)
    } catch (e: Exception) {
        pkg
    }

    private fun dash() = getString(R.string.lobby_dash)

    private fun durationText(ms: Long): String {
        val minutes = TimeUnit.MILLISECONDS.toMinutes(ms).toInt()
        return if (minutes >= 60) getString(R.string.lobby_h_min, minutes / 60, minutes % 60)
               else getString(R.string.lobby_min, minutes)
    }

    /** Table cell: "12 min" or "1 h 05". */
    private fun shortDuration(ms: Long): String {
        val minutes = TimeUnit.MILLISECONDS.toMinutes(ms).toInt()
        return if (minutes >= 60) getString(R.string.lobby_h_short, minutes / 60, minutes % 60)
               else getString(R.string.lobby_min, minutes)
    }

    /** Green when the game held its rate, amber when so-so, red when it kept dropping. */
    private fun stableColor(percent: Int): Int = when {
        percent < 0 -> 0xFFB9A6B0.toInt()
        percent >= 80 -> 0xFF7EDC8C.toInt()
        percent >= 50 -> 0xFFFFC46B.toInt()
        else -> 0xFFFF7A7A.toInt()
    }

    private fun hoursText(ms: Long): String {
        val minutes = TimeUnit.MILLISECONDS.toMinutes(ms).toInt()
        return if (minutes >= 60) getString(R.string.lobby_hours_short, minutes / 60)
               else getString(R.string.lobby_min, minutes)
    }

    /** "Today", "Yesterday" or "N days ago". */
    private fun whenText(time: Long): String {
        val days = ((startOfDay(0) - startOfDay(0, time)) / TimeUnit.DAYS.toMillis(1)).toInt()
        return when {
            days <= 0 -> getString(R.string.lobby_today)
            days == 1 -> getString(R.string.lobby_yesterday)
            else -> getString(R.string.lobby_days_ago, days)
        }
    }

    /** "Today, 20:02" / "Thu, 21:10". */
    private fun sessionWhen(time: Long): String {
        val clock = android.text.format.DateFormat.getTimeFormat(this).format(Date(time))
        val days = ((startOfDay(0) - startOfDay(0, time)) / TimeUnit.DAYS.toMillis(1)).toInt()
        val day = when {
            days <= 0 -> getString(R.string.lobby_today)
            days == 1 -> getString(R.string.lobby_yesterday)
            else -> SimpleDateFormat("EEE d", Locale.getDefault()).format(Date(time))
        }
        return "$day, $clock"
    }

    /** Midnight [daysBack] days before the day of [from]. */
    private fun startOfDay(daysBack: Int, from: Long = System.currentTimeMillis()): Long =
        Calendar.getInstance().apply {
            timeInMillis = from
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -daysBack)
        }.timeInMillis

    companion object {
        private const val STATE_SELECTED = "selected"
        private const val STATE_STATS = "stats"
        private const val STATE_MONTH = "month"
        private const val MAX_ROWS = 30
    }
}
