/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.hub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import com.xiaomi.settings.R
import com.xiaomi.settings.batteryhealth.ChargeControlService
import com.xiaomi.settings.gamespace.GameSpaceSettings
import com.xiaomi.settings.touch.HighTouchPolling

/**
 * 🌸 Hanita Mods home: a battery ring with the phone's state, one tip when one
 * applies, quick toggles that say whether they are on, and the categories with
 * their live value.
 */
class HanitaHubActivity : HubPageActivity() {

    private var batteryIntent: Intent? = null
    private var soh: Int? = null

    private lateinit var petals: SakuraPetalsView
    private lateinit var ring: HubRingView
    private lateinit var statProfile: TextView
    private lateinit var statNetwork: TextView
    private val tipPrefs by lazy { getSharedPreferences(TIP_PREFS, MODE_PRIVATE) }
    private lateinit var statBattery: TextView
    private lateinit var statBatteryLabel: TextView
    private lateinit var statHealth: TextView
    private lateinit var statTemp: TextView
    private lateinit var quickBypass: View
    private lateinit var quickTouch: View
    private lateinit var quickBbr: View
    private lateinit var quickSmart: View
    private lateinit var catBattery: TextView
    private lateinit var catDisplay: TextView
    private lateinit var catPerformance: TextView
    private lateinit var catGame: TextView

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            batteryIntent = intent
            refresh()
        }
    }

    private val settingsObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupPage(R.layout.hanita_hub)

        petals = findViewById(R.id.hub_petals)
        ring = findViewById(R.id.hub_ring)
        ring.setStrokeWidthDp(10f)
        statProfile = findViewById(R.id.stat_profile)
        statNetwork = findViewById(R.id.stat_network)
        statBattery = findViewById(R.id.stat_battery)
        statBatteryLabel = findViewById(R.id.stat_battery_label)
        statHealth = findViewById(R.id.stat_health)
        statTemp = findViewById(R.id.stat_temp)
        quickBypass = findViewById(R.id.quick_bypass)
        quickTouch = findViewById(R.id.quick_touch)
        quickBbr = findViewById(R.id.quick_bbr)
        quickSmart = findViewById(R.id.quick_smart)
        catBattery = findViewById(R.id.cat_battery_status)
        catDisplay = findViewById(R.id.cat_display_status)
        catPerformance = findViewById(R.id.cat_performance_status)
        catGame = findViewById(R.id.cat_game_status)

        bindQuick(quickBypass) { putSecure(ChargeControlService.KEY_BYPASS, it) }
        bindQuick(quickSmart) { putSecure(ChargeControlService.KEY_SMART, it) }
        bindQuick(quickBbr) {
            PerformanceTuning.setTcp(if (it) PerformanceTuning.TCP_BBR else PerformanceTuning.TCP_CUBIC)
        }
        if (HighTouchPolling.isSupported()) {
            bindQuick(quickTouch) { HighTouchPolling.setEnabled(this, it) }
        } else {
            quickTouch.visibility = View.GONE
        }

        bindCategory(R.id.cat_battery, HubBatteryActivity::class.java)
        bindCategory(R.id.cat_display, HubDisplayActivity::class.java)
        bindCategory(R.id.cat_performance, HubPerformanceActivity::class.java)
        bindCategory(R.id.cat_game, HubGameSpaceActivity::class.java)

        findViewById<View>(R.id.hub_tip_close).setOnClickListener {
            shownTip?.let { tipPrefs.edit().putLong(it.id, System.currentTimeMillis()).apply() }
            refresh()
        }
        findViewById<View>(R.id.hub_tip).apply {
            setOnClickListener { shownTip?.let { openTip(it) } }
            addPressFeedback(this)
        }
    }

    override fun onResume() {
        super.onResume()
        batteryIntent = registerReceiver(batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        BatteryInfo.SECURE_KEYS.forEach {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(it), false, settingsObserver)
        }
        contentResolver.registerContentObserver(
            HighTouchPolling.SYSTEM_TABLE_URI, true, settingsObserver)
        // State of health changes slowly; read it once per resume.
        soh = BatteryInfo.stateOfHealth(this)
        refresh()
        petals.start()
    }

    override fun onPause() {
        petals.stop()
        unregisterReceiver(batteryReceiver)
        contentResolver.unregisterContentObserver(settingsObserver)
        super.onPause()
    }

    /** A quick toggle flips its option in place; [apply] returns false if it failed. */
    private fun bindQuick(view: View, apply: (Boolean) -> Boolean) {
        view.setOnClickListener {
            if (!apply(!view.isSelected)) {
                Toast.makeText(this, R.string.hub_option_error, Toast.LENGTH_SHORT).show()
            }
            refresh()
        }
        addPressFeedback(view)
    }

    private fun setQuick(view: View, on: Boolean) {
        view.isSelected = on
        view.stateDescription = getString(if (on) R.string.hub_on else R.string.hub_off)
        stateOf(view)?.setText(if (on) R.string.hub3_active else R.string.hub3_inactive)
    }

    private fun stateOf(view: View): TextView? = when (view.id) {
        R.id.quick_bypass -> findViewById(R.id.quick_bypass_state)
        R.id.quick_touch -> findViewById(R.id.quick_touch_state)
        R.id.quick_bbr -> findViewById(R.id.quick_bbr_state)
        R.id.quick_smart -> findViewById(R.id.quick_smart_state)
        else -> null
    }

    // --- Tips ----------------------------------------------------------------------------------

    private enum class Tip(val id: String) { HOT("tip_hot"), SMART("tip_smart"), GAME_SPACE("tip_gs"), TOUCH("tip_touch") }

    private var shownTip: Tip? = null

    /** The first tip that applies and was not hidden in the last week. */
    private fun pickTip(b: BatteryInfo.Snapshot, c: BatteryInfo.Charging, touch: Boolean): Tip? {
        val hasGames = GameSpaceSettings.games(this).isNotEmpty()
        val candidates = buildList {
            if (b.hasTemp && b.tempTenths >= HOT_TENTHS) add(Tip.HOT)
            if (!c.smart) add(Tip.SMART)
            if (hasGames && !GameSpaceSettings.isEnabled(this@HanitaHubActivity)) add(Tip.GAME_SPACE)
            if (hasGames && HighTouchPolling.isSupported() && !touch) add(Tip.TOUCH)
        }
        val now = System.currentTimeMillis()
        // The heat warning is about right now: never hidden for long.
        return candidates.firstOrNull { tip ->
            val hiddenAt = tipPrefs.getLong(tip.id, 0L)
            val hideFor = if (tip == Tip.HOT) HOT_HIDE_MS else TIP_HIDE_MS
            now - hiddenAt > hideFor
        }
    }

    private fun showTip(tip: Tip?, b: BatteryInfo.Snapshot) {
        shownTip = tip
        val card = findViewById<View>(R.id.hub_tip)
        if (tip == null) {
            card.visibility = View.GONE
            return
        }
        card.visibility = View.VISIBLE
        val (icon, title, body) = when (tip) {
            Tip.HOT -> Triple(R.drawable.ic_hub_thermal,
                getString(R.string.hub3_tip_hot_title, b.tempTenths / 10f), getString(R.string.hub3_tip_hot_body))
            Tip.SMART -> Triple(R.drawable.ic_bh_smart_charging, getString(R.string.hub3_tip_smart_title),
                soh?.let { getString(R.string.hub3_tip_smart_body, it) } ?: getString(R.string.hub3_tip_smart_body_plain))
            Tip.GAME_SPACE -> Triple(R.drawable.ic_hub_game, getString(R.string.hub3_tip_gs_title),
                getString(R.string.hub3_tip_gs_body))
            Tip.TOUCH -> Triple(R.drawable.ic_hub_touch, getString(R.string.hub3_tip_touch_title),
                getString(R.string.hub3_tip_touch_body))
        }
        findViewById<ImageView>(R.id.hub_tip_icon).setImageResource(icon)
        findViewById<TextView>(R.id.hub_tip_title).text = title
        findViewById<TextView>(R.id.hub_tip_body).text = body
    }

    /** A tip opens the page where it can be done; the change itself stays the user's choice. */
    private fun openTip(tip: Tip) {
        val page = when (tip) {
            Tip.HOT, Tip.GAME_SPACE -> HubGameSpaceActivity::class.java
            Tip.SMART -> HubBatteryActivity::class.java
            Tip.TOUCH -> HubDisplayActivity::class.java
        }
        startActivity(Intent(this, page))
    }

    private fun bindCategory(id: Int, page: Class<*>) {
        val card = findViewById<View>(id)
        card.setOnClickListener { startActivity(Intent(this, page)) }
        addPressFeedback(card)
    }

    private fun refresh() {
        val b = BatteryInfo.Snapshot(batteryIntent)
        val c = BatteryInfo.Charging(contentResolver)
        val touch = HighTouchPolling.isSupported() && HighTouchPolling.isEnabled(this)
        val tcp = PerformanceTuning.tcp()

        // Hero: ring and the phone's state
        ring.setProgress(b.level, getColor(when {
            b.level <= LOW_LEVEL -> R.color.hub_poor
            else -> R.color.hub_accent
        }))
        findViewById<View>(R.id.hub_ring_box).contentDescription =
            getString(R.string.hub_stat_level, b.level) + " " + getString(BatteryInfo.state(b, c).shortRes)
        statBattery.text = getString(
            if (b.charging) R.string.hub_stat_level_charging else R.string.hub_stat_level, b.level)
        statProfile.text = getString(when (GameSpaceSettings.profile(this)) {
            GameSpaceSettings.PROFILE_ECO -> R.string.hub_ov2_p_eco
            GameSpaceSettings.PROFILE_EXTREME -> R.string.hub_ov2_p_extreme
            else -> R.string.hub_ov2_p_balance
        })
        statNetwork.text = tcp.uppercase()
        statBatteryLabel.text = getString(BatteryInfo.state(b, c).shortRes)
        statHealth.text = soh?.let { getString(R.string.hub_capacity_value, it) }
            ?: getString(R.string.hub_health_unknown)
        statTemp.text = if (b.hasTemp) getString(R.string.hub_temp_short, b.tempTenths / 10f)
            else getString(R.string.hub_health_unknown)

        // Quick toggles
        setQuick(quickBypass, c.bypass)
        setQuick(quickSmart, c.smart)
        setQuick(quickBbr, tcp == PerformanceTuning.TCP_BBR)
        setQuick(quickTouch, touch)

        // Category summaries
        // The big number is the health, so the line under it names it and adds the charge mode.
        val battery = buildList {
            if (soh != null) add(getString(R.string.hub_stat_health))
            when {
                c.bypassActive -> add(getString(R.string.hub_cat_bypass))
                c.limitActive -> add(getString(R.string.hub_cat_limit, c.limit))
                c.smart -> add(getString(R.string.hub_smart_title))
            }
        }
        catBattery.text = if (battery.isEmpty()) getString(R.string.hub_cat_battery_summary)
            else battery.joinToString(SEPARATOR)
        findViewById<TextView>(R.id.cat_battery_big).text =
            getString(R.string.hub_capacity_value, soh ?: b.level)

        val res = DisplayResolution.current()
        findViewById<TextView>(R.id.cat_display_big).text = getString(res.labelRes)
        catDisplay.text = getString(if (touch) R.string.hub_cat_touch_on else R.string.hub_quick_touch) +
            if (touch) "" else " · " + getString(R.string.hub3_inactive)

        findViewById<TextView>(R.id.cat_performance_big).text = tcp.uppercase()
        catPerformance.text = PerformanceTuning.zram().uppercase()

        findViewById<TextView>(R.id.cat_game_big).text = GameSpaceSettings.games(this).size.toString()
        // The big number is the game count: the line under it says on/off and the mode.
        catGame.text = if (GameSpaceSettings.isEnabled(this)) {
            getString(R.string.hub_on) + SEPARATOR + statProfile.text
        } else getString(R.string.hub_off)

        showTip(pickTip(b, c, touch), b)
    }

    companion object {
        private const val SEPARATOR = " · "
        private const val TIP_PREFS = "hub_tips"
        private const val TIP_HIDE_MS = 7L * 24 * 60 * 60 * 1000
        private const val HOT_HIDE_MS = 2L * 60 * 60 * 1000
        private const val HOT_TENTHS = 400
        private const val LOW_LEVEL = 15
    }
}
