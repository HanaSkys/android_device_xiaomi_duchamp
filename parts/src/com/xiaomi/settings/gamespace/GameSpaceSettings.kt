/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.content.Context
import android.content.SharedPreferences
import com.xiaomi.settings.R

/**
 * Game Space options. Kept in device-protected storage so the service can read
 * them right after LOCKED_BOOT_COMPLETED, before the user unlocks.
 */
object GameSpaceSettings {
    private const val PREFS = "hanita_game_space"

    const val KEY_ENABLED = "enabled"
    const val KEY_GAMES = "games"
    const val KEY_AUTO_BYPASS = "auto_bypass"
    const val KEY_AUTO_TOUCH = "auto_touch"
    const val KEY_NO_HEADS_UP = "no_heads_up"
    const val KEY_LOCK_BRIGHTNESS = "lock_brightness"
    const val KEY_THERMAL = "thermal_profile"

    // In-game overlay
    const val KEY_PANEL = "overlay_panel"
    const val KEY_MINI = "overlay_mini"
    const val KEY_OPACITY = "overlay_opacity"
    const val KEY_MINI_POS = "overlay_mini_pos"
    const val KEY_MINI_SIZE = "overlay_mini_size"
    const val OPACITY_MIN = 20
    const val OPACITY_MAX = 100
    const val OPACITY_DEFAULT = 70
    const val POS_LEFT = 0
    const val POS_RIGHT = 1
    const val SIZE_SMALL = 0
    const val SIZE_MEDIUM = 1
    const val SIZE_LARGE = 2

    // Hanita FPS Engine (needs /dev/hanita_pacer from the Hanita kernel)
    const val KEY_ENGINE_MODE = "engine_mode"           // FpsEngine.MODE_OFF / MODE_AUTO / FPS
    const val KEY_ENGINE_PRIORITY = "engine_priority"   // FpsEngine.PRIORITY_*

    /** sconfig values, same ones the thermal profiles of XiaomiParts use. */
    const val THERMAL_KEEP = 0
    const val THERMAL_GAME = 19
    const val THERMAL_PERFORMANCE = 18

    // How things were before the session, so they can always be put back (even after a crash).
    const val KEY_SESSION_PKG = "session_pkg"
    const val KEY_ORIG_TOUCH = "session_orig_touch"
    const val KEY_ORIG_HEADS_UP = "session_orig_heads_up"
    const val KEY_ORIG_BRIGHTNESS = "session_orig_brightness"
    const val KEY_ORIG_THERMAL = "session_orig_thermal"
    val SESSION_KEYS = listOf(
        KEY_SESSION_PKG, KEY_ORIG_TOUCH, KEY_ORIG_HEADS_UP, KEY_ORIG_BRIGHTNESS, KEY_ORIG_THERMAL,
        // Phase 1 keys: still cleared so an old unfinished session cannot linger.
        "session_set_bypass", "session_set_touch", "session_prev_heads_up",
        "session_set_brightness", "session_prev_thermal",
    )

    // Last finished session
    const val KEY_LAST_PKG = "last_pkg"
    const val KEY_LAST_END = "last_end"
    const val KEY_LAST_DURATION = "last_duration_ms"
    const val KEY_LAST_BATTERY = "last_battery_delta"
    const val KEY_LAST_MAX_TEMP = "last_max_temp_tenths"
    const val KEY_LAST_FPS = "last_fps_avg"
    const val KEY_LAST_WATTS = "last_mw_avg"
    const val KEY_LAST_ENGINE_TARGET = "last_engine_target"
    const val KEY_LAST_ENGINE_STABLE = "last_engine_stable"
    const val KEY_LAST_ENGINE_CPU = "last_engine_cpu_mhz"

    fun prefs(context: Context): SharedPreferences =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context) = prefs(context).getBoolean(KEY_ENABLED, false)

    fun games(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_GAMES, null)?.toSet() ?: emptySet()

    fun setGames(context: Context, games: Set<String>) {
        prefs(context).edit().putStringSet(KEY_GAMES, HashSet(games)).apply()
    }

    fun option(context: Context, key: String) = prefs(context).getBoolean(key, defaultFor(key))

    fun defaultFor(key: String) = when (key) {
        KEY_AUTO_BYPASS, KEY_AUTO_TOUCH, KEY_NO_HEADS_UP, KEY_PANEL -> true
        else -> false
    }

    fun thermal(context: Context) = prefs(context).getInt(KEY_THERMAL, THERMAL_PERFORMANCE)

    fun opacity(context: Context) = prefs(context).getInt(KEY_OPACITY, OPACITY_DEFAULT)
        .coerceIn(OPACITY_MIN, OPACITY_MAX)

    fun miniPosition(context: Context) = prefs(context).getInt(KEY_MINI_POS, POS_LEFT)

    fun miniSize(context: Context) = prefs(context).getInt(KEY_MINI_SIZE, SIZE_MEDIUM)

    fun engineMode(context: Context) = prefs(context).getInt(KEY_ENGINE_MODE, FpsEngine.MODE_AUTO)

    fun enginePriority(context: Context) =
        prefs(context).getInt(KEY_ENGINE_PRIORITY, FpsEngine.PRIORITY_BALANCE)

    /** "On · 3 games" / "Off", for the Hub. */
    fun summary(context: Context): String {
        if (!isEnabled(context)) return context.getString(R.string.hub_off)
        val count = games(context).size
        if (count == 0) return context.getString(R.string.hub_gs_no_games)
        return context.getString(R.string.hub_on) + " · " +
            context.resources.getQuantityString(R.plurals.hub_gs_games_count, count, count)
    }
}
