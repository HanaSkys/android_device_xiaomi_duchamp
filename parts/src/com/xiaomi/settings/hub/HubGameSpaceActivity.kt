/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.hub

import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.xiaomi.settings.R
import com.xiaomi.settings.gamespace.FpsEngine
import com.xiaomi.settings.gamespace.GameLobbyActivity
import com.xiaomi.settings.gamespace.GameSpaceService
import com.xiaomi.settings.gamespace.GameSpaceSettings
import com.xiaomi.settings.gamespace.SessionHistory
import com.xiaomi.settings.touch.HighTouchPolling

/**
 * Hanita Mods > Game Space, in four tabs so nothing is buried in one long list:
 *  - Home: open the lobby, pick a mode, the "when a game opens" chips, last game
 *  - Games: this week's numbers and each game with its last session
 *  - Performance: the FPS Engine and what each mode does
 *  - Panel: in-game panel, mini monitor, opacity, position and size
 */
class HubGameSpaceActivity : HubPageActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var masterToggle: SakuraToggle
    private lateinit var masterState: TextView
    private val optionToggles = mutableMapOf<String, SakuraToggle>()
    private val chips = mutableMapOf<String, View>()
    private var tab = TAB_HOME
    private var sessions = emptyList<SessionHistory.Session>()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        handler.post { refresh() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupPage(R.layout.hanita_hub_game)
        prefs = GameSpaceSettings.prefs(this)

        masterToggle = findViewById(R.id.toggle_gs)
        masterState = findViewById(R.id.gs_master_state)
        tab = savedInstanceState?.getInt(STATE_TAB, TAB_HOME) ?: TAB_HOME
        TABS.forEachIndexed { i, id -> findViewById<View>(id).setOnClickListener { showTab(i) } }

        masterToggle.onUserToggle = { on ->
            prefs.edit().putBoolean(GameSpaceSettings.KEY_ENABLED, on).apply()
            if (on) GameSpaceService.start(this)
        }
        val master = findViewById<View>(R.id.card_gs_master)
        master.setOnClickListener { masterToggle.toggleByUser() }
        addPressFeedback(master)

        // "When a game opens": one chip per option, lit while on.
        CHIPS.forEach { (id, key) -> bindChip(id, key) }
        if (!HighTouchPolling.isSupported()) {
            // Keep the grid even: the chip stays but cannot be used.
            findViewById<View>(R.id.chip_gs_touch).apply { isEnabled = false; alpha = 0.4f }
        }
        findViewById<View>(R.id.gs_edit_games).apply {
            setOnClickListener { openPicker() }
            addPressFeedback(this)
        }

        // Performance mode: Eco / Balance / Extreme set the thermal profile and the
        // FPS Engine priority together, the same as the in-game panel and the lobby.
        (PROFILES + QUICK_PROFILES).forEach { (id, profile) ->
            val card = findViewById<View>(id)
            card.setOnClickListener { GameSpaceSettings.setProfile(this, profile) }
            addPressFeedback(card)
        }
        findViewById<View>(R.id.gs_open_lobby).apply {
            setOnClickListener { startActivity(Intent(this@HubGameSpaceActivity, GameLobbyActivity::class.java)) }
            addPressFeedback(this)
        }

        // In-game panel
        bindOption(R.id.row_gs_panel, R.id.toggle_gs_panel, GameSpaceSettings.KEY_PANEL)
        bindOption(R.id.row_gs_mini, R.id.toggle_gs_mini, GameSpaceSettings.KEY_MINI)
        val slider = findViewById<SakuraSlider>(R.id.gs_opacity_slider)
        slider.min = GameSpaceSettings.OPACITY_MIN
        slider.max = GameSpaceSettings.OPACITY_MAX
        slider.onValueChanging = { showOpacity(it) }
        slider.onValueCommitted = {
            prefs.edit().putInt(GameSpaceSettings.KEY_OPACITY, it).apply()
        }
        bindChoice(R.id.opt_pos_left, GameSpaceSettings.KEY_MINI_POS, GameSpaceSettings.POS_LEFT)
        bindChoice(R.id.opt_pos_right, GameSpaceSettings.KEY_MINI_POS, GameSpaceSettings.POS_RIGHT)
        bindChoice(R.id.opt_size_s, GameSpaceSettings.KEY_MINI_SIZE, GameSpaceSettings.SIZE_SMALL)
        bindChoice(R.id.opt_size_m, GameSpaceSettings.KEY_MINI_SIZE, GameSpaceSettings.SIZE_MEDIUM)
        bindChoice(R.id.opt_size_l, GameSpaceSettings.KEY_MINI_SIZE, GameSpaceSettings.SIZE_LARGE)

        // Hanita FPS Engine
        ENGINE_MODES.forEach { (id, mode) -> bindChoice(id, GameSpaceSettings.KEY_ENGINE_MODE, mode) }
        if (!FpsEngine.isAvailable()) {
            // Not the Hanita kernel: show it, but it cannot be used.
            findViewById<TextView>(R.id.gs_engine_body).setText(R.string.hub_gs_engine_missing)
            ENGINE_MODES.keys.forEach { id ->
                findViewById<View>(id).apply { isEnabled = false; isClickable = false }
            }
            findViewById<View>(R.id.gs_engine_options).alpha = 0.4f
        }
    }

    private fun bindChoice(id: Int, key: String, value: Int) {
        findViewById<View>(id).setOnClickListener { prefs.edit().putInt(key, value).apply() }
    }

    /** Updates the number and the live preview while the slider moves. */
    private fun showOpacity(percent: Int) {
        findViewById<TextView>(R.id.gs_opacity_value).text =
            getString(R.string.hub_gs_opacity_value, percent)
        val alpha = percent * 255 / 100
        listOf(R.id.gs_preview_panel, R.id.gs_preview_mini).forEach { id ->
            val v = findViewById<View>(id)
            val bg: Drawable = v.background ?: return@forEach
            v.background = bg.mutate().also { it.alpha = alpha }
        }
    }

    override fun onResume() {
        super.onResume()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        showTab(tab)
        refresh()
        // Session history is a small file, still read off the main thread.
        Thread({
            val all = SessionHistory.all(this)
            handler.post {
                if (isDestroyed) return@post
                sessions = all
                refreshGames()
            }
        }, "HanitaGsLoad").start()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, tab)
    }

    private fun showTab(index: Int) {
        tab = index
        TABS.forEachIndexed { i, id -> findViewById<View>(id).isSelected = i == index }
        PAGES.forEachIndexed { i, id ->
            findViewById<View>(id).visibility = if (i == index) View.VISIBLE else View.GONE
        }
    }

    private fun bindChip(id: Int, key: String) {
        val chip = findViewById<View>(id)
        chip.setOnClickListener {
            prefs.edit().putBoolean(key, !GameSpaceSettings.option(this, key)).apply()
        }
        addPressFeedback(chip)
        chips[key] = chip
    }

    override fun onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        super.onPause()
    }

    private fun bindOption(rowId: Int, toggleId: Int, key: String) {
        val toggle = findViewById<SakuraToggle>(toggleId)
        toggle.onUserToggle = { on -> prefs.edit().putBoolean(key, on).apply() }
        optionToggles[key] = toggle
        val row = findViewById<View>(rowId)
        row.setOnClickListener { toggle.toggleByUser() }
        addPressFeedback(row)
    }

    private fun refresh() {
        val enabled = GameSpaceSettings.isEnabled(this)
        masterToggle.setChecked(enabled, animate = true)
        findViewById<TextView>(R.id.gs_master_title).setText(if (enabled) R.string.gs4_active else R.string.gs4_off)
        masterState.text = heroSummary()

        optionToggles.forEach { (key, toggle) ->
            toggle.setChecked(GameSpaceSettings.option(this, key), animate = true)
        }
        chips.forEach { (key, chip) ->
            val on = GameSpaceSettings.option(this, key)
            chip.isSelected = on
            chip.stateDescription = getString(if (on) R.string.hub_on else R.string.hub_off)
        }
        val profile = GameSpaceSettings.profile(this)
        (PROFILES + QUICK_PROFILES).forEach { (id, p) -> findViewById<View>(id).isSelected = p == profile }
        findViewById<View>(R.id.gs_options).alpha = if (enabled) 1f else 0.55f

        val opacity = GameSpaceSettings.opacity(this)
        findViewById<SakuraSlider>(R.id.gs_opacity_slider).setValue(opacity)
        showOpacity(opacity)
        val pos = GameSpaceSettings.miniPosition(this)
        findViewById<View>(R.id.opt_pos_left).isSelected = pos == GameSpaceSettings.POS_LEFT
        findViewById<View>(R.id.opt_pos_right).isSelected = pos == GameSpaceSettings.POS_RIGHT
        val size = GameSpaceSettings.miniSize(this)
        findViewById<View>(R.id.opt_size_s).isSelected = size == GameSpaceSettings.SIZE_SMALL
        findViewById<View>(R.id.opt_size_m).isSelected = size == GameSpaceSettings.SIZE_MEDIUM
        findViewById<View>(R.id.opt_size_l).isSelected = size == GameSpaceSettings.SIZE_LARGE

        val engineMode = GameSpaceSettings.engineMode(this)
        ENGINE_MODES.forEach { (id, mode) -> findViewById<View>(id).isSelected = mode == engineMode }

        refreshGames()
        refreshLastSession()
    }

    /** Games tab: this week's numbers and each game with its last session. */
    private fun refreshGames() {
        val weekAgo = System.currentTimeMillis() - WEEK_MS
        val week = sessions.filter { it.start >= weekAgo }
        val minutes = (week.sumOf { it.durationMs } / 60_000L).toInt()
        findViewById<TextView>(R.id.gs_week_time).text =
            if (minutes >= 60) getString(R.string.lobby_h_min, minutes / 60, minutes % 60)
            else getString(R.string.lobby_min, minutes)
        findViewById<TextView>(R.id.gs_week_sessions).text = week.size.toString()
        val timed = week.filter { it.stablePercent >= 0 && it.durationMs > 0 }
        val time = timed.sumOf { it.durationMs }
        val stable = if (time > 0) (timed.sumOf { it.stablePercent.toLong() * it.durationMs } / time).toInt() else -1
        findViewById<TextView>(R.id.gs_week_stable).apply {
            text = if (stable >= 0) getString(R.string.lobby_percent, stable) else getString(R.string.lobby_dash)
            setTextColor(getColor(when {
                stable < 0 -> R.color.hub_text
                stable >= 80 -> R.color.hub_good
                stable >= 50 -> R.color.hub_fair
                else -> R.color.hub_poor
            }))
        }

        val totals = SessionHistory.totalsByGame(sessions)
        val list = findViewById<LinearLayout>(R.id.gs_game_list)
        list.removeAllViews()
        val inflater = LayoutInflater.from(this)
        val pm = packageManager
        GameSpaceSettings.games(this)
            .mapNotNull { pkg ->
                try { pm.getApplicationInfo(pkg, 0) } catch (e: PackageManager.NameNotFoundException) { null }
            }
            .sortedWith(compareByDescending<android.content.pm.ApplicationInfo> { totals[it.packageName]?.lastPlayed ?: 0L }
                .thenBy { it.loadLabel(pm).toString().lowercase() })
            .forEach { info ->
                val row = inflater.inflate(R.layout.hanita_gs_game_row, list, false)
                row.findViewById<ImageView>(R.id.gs_row_icon).setImageDrawable(info.loadIcon(pm))
                row.findViewById<TextView>(R.id.gs_row_name).text = info.loadLabel(pm)
                val t = totals[info.packageName]
                row.findViewById<TextView>(R.id.gs_row_last).text = t?.let {
                    val played = (it.playedMs / 60_000L).toInt()
                    DateUtils.getRelativeTimeSpanString(it.lastPlayed, System.currentTimeMillis(),
                        DateUtils.DAY_IN_MILLIS).toString() + " · " +
                        if (played >= 60) getString(R.string.lobby_h_min, played / 60, played % 60)
                        else getString(R.string.lobby_min, played)
                } ?: getString(R.string.lobby_never)
                row.findViewById<TextView>(R.id.gs_row_fps).text =
                    t?.avgFps?.takeIf { it > 0 }?.let { getString(R.string.gs5_fps, it) } ?: getString(R.string.lobby_dash)
                list.addView(row)
            }
    }

    private fun refreshLastSession() {
        val section = findViewById<View>(R.id.gs_section_last)
        val card = findViewById<View>(R.id.card_gs_last)
        val pkg = prefs.getString(GameSpaceSettings.KEY_LAST_PKG, null)
        val info = pkg?.let {
            try { packageManager.getApplicationInfo(it, 0) } catch (e: PackageManager.NameNotFoundException) { null }
        }
        if (info == null) {
            section.visibility = View.GONE
            card.visibility = View.GONE
            return
        }
        section.visibility = View.VISIBLE
        card.visibility = View.VISIBLE

        val minutes = (prefs.getLong(GameSpaceSettings.KEY_LAST_DURATION, 0L) / 60_000L).toInt()
        val end = prefs.getLong(GameSpaceSettings.KEY_LAST_END, 0L)
        val battery = prefs.getInt(GameSpaceSettings.KEY_LAST_BATTERY, 0)
        val maxTemp = prefs.getInt(GameSpaceSettings.KEY_LAST_MAX_TEMP, Int.MIN_VALUE)
        val fps = prefs.getInt(GameSpaceSettings.KEY_LAST_FPS, -1)
        findViewById<TextView>(R.id.gs_last_fps).text =
            if (fps > 0) fps.toString() else getString(R.string.hub_health_unknown)

        findViewById<ImageView>(R.id.gs_last_icon).setImageDrawable(info.loadIcon(packageManager))
        findViewById<TextView>(R.id.gs_last_name).text =
            getString(R.string.gs5_last_title, info.loadLabel(packageManager))
        findViewById<TextView>(R.id.gs_last_when).text = DateUtils.getRelativeTimeSpanString(
            end, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
        findViewById<TextView>(R.id.gs_last_duration).text =
            getString(R.string.hub_gs_minutes, minutes)
        findViewById<TextView>(R.id.gs_last_battery).text =
            getString(R.string.hub_gs_battery_delta, battery)
        findViewById<TextView>(R.id.gs_last_temp).text =
            if (maxTemp == Int.MIN_VALUE) getString(R.string.hub_health_unknown)
            else getString(R.string.hub_temp_short, maxTemp / 10f)

        val engineLine = findViewById<TextView>(R.id.gs_last_engine)
        val target = prefs.getInt(GameSpaceSettings.KEY_LAST_ENGINE_TARGET, -1)
        val mw = prefs.getInt(GameSpaceSettings.KEY_LAST_WATTS, -1)
        val parts = mutableListOf<String>()
        if (target > 0) {
            parts += getString(R.string.hub_gs_engine_last, target,
                prefs.getInt(GameSpaceSettings.KEY_LAST_ENGINE_STABLE, 0),
                prefs.getInt(GameSpaceSettings.KEY_LAST_ENGINE_CPU, 0) / 1000f)
        }
        if (mw > 0) parts += getString(R.string.hub_gs_watts_avg, mw / 1000f)
        engineLine.text = parts.joinToString(" · ")
        engineLine.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
    }

    /** "4 games · Profile Balance · FPS Engine Auto" */
    private fun heroSummary(): String {
        val count = GameSpaceSettings.games(this).size
        val games = if (count == 0) getString(R.string.hub_gs_no_games)
                    else resources.getQuantityString(R.plurals.hub_gs_games_count, count, count)
        val profile = getString(when (GameSpaceSettings.profile(this)) {
            GameSpaceSettings.PROFILE_ECO -> R.string.hub_ov2_p_eco
            GameSpaceSettings.PROFILE_EXTREME -> R.string.hub_ov2_p_extreme
            else -> R.string.hub_ov2_p_balance
        })
        val mode = GameSpaceSettings.engineMode(this)
        val engine = when {
            !FpsEngine.isAvailable() || mode == FpsEngine.MODE_OFF -> getString(R.string.gs4_engine_short_off)
            mode == FpsEngine.MODE_AUTO -> getString(R.string.gs4_engine_short, getString(R.string.hub_gs_engine_auto))
            else -> getString(R.string.gs4_engine_short, "$mode FPS")
        }
        return getString(R.string.gs4_summary, games, profile, engine)
    }

    private fun openPicker() {
        startActivity(Intent(this, GamePickerActivity::class.java))
    }

    private companion object {
        val ENGINE_MODES = linkedMapOf(
            R.id.opt_eng_off to FpsEngine.MODE_OFF,
            R.id.opt_eng_auto to FpsEngine.MODE_AUTO,
            R.id.opt_eng_30 to 30,
            R.id.opt_eng_60 to 60,
            R.id.opt_eng_90 to 90,
            R.id.opt_eng_120 to 120,
        )
        const val TAB_HOME = 0
        const val STATE_TAB = "tab"
        const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
        val TABS = listOf(R.id.gs_tab_home, R.id.gs_tab_games, R.id.gs_tab_perf, R.id.gs_tab_panel)
        val PAGES = listOf(R.id.gs_page_home, R.id.gs_page_games, R.id.gs_page_perf, R.id.gs_page_panel)
        val CHIPS = linkedMapOf(
            R.id.chip_gs_bypass to GameSpaceSettings.KEY_AUTO_BYPASS,
            R.id.chip_gs_touch to GameSpaceSettings.KEY_AUTO_TOUCH,
            R.id.chip_gs_quiet to GameSpaceSettings.KEY_NO_HEADS_UP,
            R.id.chip_gs_bright to GameSpaceSettings.KEY_LOCK_BRIGHTNESS,
            R.id.chip_gs_calls to GameSpaceSettings.KEY_REJECT_CALLS,
            R.id.chip_gs_mini to GameSpaceSettings.KEY_MINI,
        )
        val QUICK_PROFILES = linkedMapOf(
            R.id.gs_quick_eco to GameSpaceSettings.PROFILE_ECO,
            R.id.gs_quick_balance to GameSpaceSettings.PROFILE_BALANCE,
            R.id.gs_quick_extreme to GameSpaceSettings.PROFILE_EXTREME,
        )
        val PROFILES = linkedMapOf(
            R.id.gs_profile_eco to GameSpaceSettings.PROFILE_ECO,
            R.id.gs_profile_balance to GameSpaceSettings.PROFILE_BALANCE,
            R.id.gs_profile_extreme to GameSpaceSettings.PROFILE_EXTREME,
        )
    }
}
