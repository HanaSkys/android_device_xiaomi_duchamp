/*
 * SPDX-FileCopyrightText: 2026 HanaSkys
 * SPDX-License-Identifier: Apache-2.0
 */

package com.xiaomi.settings.gamespace

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.SystemClock
import java.io.File
import kotlin.math.abs

/**
 * One reading of the numbers shown in the game panel. Every value is optional:
 * a node that cannot be read just shows "—" instead of breaking the panel.
 */
data class GameMetrics(
    val fps: Int?,
    val cpuGhz: Float?,
    val gpuMhz: Int?,
    val tempC: Float?,
    val watts: Float?,
    /** Battery level, %. */
    val batteryPct: Int? = null,
    /** Download + upload of the whole device, bytes per second. */
    val netBytesPerSec: Long? = null,
    /** Big-core clock as a share of its top clock, %. */
    val cpuPct: Int? = null,
    /** GPU time per frame over the frame budget, %. */
    val gpuLoadPct: Int? = null,
) {
    companion object {
        /** First field of the GED KPI line is the frame rate GED is tracking. */
        private const val GED_KPI = "/sys/kernel/ged/hal/ged_kpi"
        /** "<opp index> <kHz>" */
        private const val GPU_FREQ = "/sys/kernel/ged/hal/current_freqency"
        /** Skin temperature in millidegrees, what the hand feels. */
        private const val BOARD_TEMP = "/sys/class/thermal/thermal_message/board_sensor_temp"
        private val CPU_FREQS = listOf(7, 4, 0).map {
            "/sys/devices/system/cpu/cpu$it/cpufreq/scaling_cur_freq"
        }

        /** Top clock of the fastest cluster, read once. */
        private val cpuMaxKhz: Long? by lazy {
            listOf(7, 4, 0).firstNotNullOfOrNull {
                readText("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq")?.trim()?.toLongOrNull()
            }
        }

        fun read(context: Context): GameMetrics {
            val kpi = readText(GED_KPI)?.trim()?.split(',')
            val fps = kpi?.getOrNull(0)?.trim()?.toIntOrNull()?.takeIf { it in 1..240 }
            // Same reading the FPS Engine uses: GPU ns per frame, against the frame time.
            val gpuNs = kpi?.getOrNull(2)?.trim()?.toLongOrNull()
            val gpuLoad = if (fps != null && gpuNs != null && gpuNs > 0) {
                (gpuNs * fps / 1e7).toInt().coerceIn(0, 100)
            } else null
            val cpuKhz = CPU_FREQS.mapNotNull { readText(it)?.trim()?.toLongOrNull() }.maxOrNull()
            val gpuKhz = readText(GPU_FREQ)?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
            val temp = readText(BOARD_TEMP)?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            val bm = context.getSystemService(BatteryManager::class.java)
            return GameMetrics(
                fps = fps,
                cpuGhz = cpuKhz?.let { it / 1_000_000f },
                gpuMhz = gpuKhz?.let { it / 1000 },
                tempC = temp?.let { it / 1000f },
                watts = readWatts(context),
                batteryPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    ?.takeIf { it in 0..100 },
                netBytesPerSec = netSpeed(),
                cpuPct = cpuKhz?.let { khz ->
                    cpuMaxKhz?.takeIf { it > 0 }?.let { (khz * 100 / it).toInt().coerceIn(0, 100) }
                },
                gpuLoadPct = gpuLoad,
            )
        }

        private var lastNetBytes = -1L
        private var lastNetTime = 0L

        /** Speed since the previous reading (the service reads once a second). */
        private fun netSpeed(): Long? {
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) return null
            val now = SystemClock.elapsedRealtime()
            val total = rx + tx
            val prevBytes = lastNetBytes
            val prevTime = lastNetTime
            lastNetBytes = total
            lastNetTime = now
            if (prevBytes < 0 || now <= prevTime || total < prevBytes) return null
            return (total - prevBytes) * 1000 / (now - prevTime)
        }

        private fun readWatts(context: Context): Float? {
            val bm = context.getSystemService(BatteryManager::class.java) ?: return null
            val microAmps = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (microAmps == Int.MIN_VALUE || microAmps == 0) return null
            val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val milliVolts = status?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
            if (milliVolts <= 0) return null
            return abs(microAmps / 1_000_000f) * (milliVolts / 1000f)
        }

        private fun readText(path: String): String? =
            try { File(path).readText() } catch (e: Exception) { null }
    }
}
