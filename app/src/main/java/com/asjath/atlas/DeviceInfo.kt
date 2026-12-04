package com.asjath.atlas

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import java.util.Locale

object DeviceInfo {

    data class Snap(
        val batteryPct: Int,
        val charging: Boolean,
        val tempC: Float,
        val storageUsed: Long,
        val storageTotal: Long,
        val ramUsed: Long,
        val ramTotal: Long,
    )

    fun snap(ctx: Context): Snap {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val sticky: Intent? = try {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (e: Exception) { null }
        val temp = (sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f

        val fs = StatFs(Environment.getDataDirectory().path)
        val total = fs.totalBytes
        val used = total - fs.availableBytes

        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)

        return Snap(pct, bm.isCharging, temp, used, total, mi.totalMem - mi.availMem, mi.totalMem)
    }

    fun size(bytes: Long): String {
        val b = bytes.toDouble()
        return when {
            b >= 1e9 -> String.format(Locale.US, "%.1f GB", b / 1e9)
            b >= 1e6 -> String.format(Locale.US, "%.1f MB", b / 1e6)
            b >= 1e3 -> String.format(Locale.US, "%.0f KB", b / 1e3)
            else -> "${bytes} B"
        }
    }
}
