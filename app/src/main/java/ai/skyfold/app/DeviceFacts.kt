package ai.skyfold.app

import ai.skyfold.core.FactKind
import android.app.usage.StorageStatsManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.storage.StorageManager
import java.text.DateFormat
import java.util.Date

/** Answers the phone can give about itself, without a screen or the model. */
class DeviceFacts(private val context: Context) {
    fun answer(kind: FactKind): String = when (kind) {
        FactKind.ANDROID_VERSION -> "Android ${Build.VERSION.RELEASE}" + (oneUi()?.let { ", One UI $it" } ?: "")
        FactKind.BATTERY -> battery()
        FactKind.STORAGE -> storage()
        FactKind.TIME -> "It's ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())}"
        FactKind.DATE -> "It's ${DateFormat.getDateInstance(DateFormat.FULL).format(Date())}"
    }

    private fun battery(): String {
        val b = context.getSystemService(BatteryManager::class.java)
        val level = b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return "The battery is at $level%" + if (b.isCharging) ", charging" else ""
    }

    private fun storage(): String {
        val stats = context.getSystemService(StorageStatsManager::class.java)
        val gb = 1_000_000_000L // the way the storage page in Settings counts
        val free = stats.getFreeBytes(StorageManager.UUID_DEFAULT) / gb
        val total = stats.getTotalBytes(StorageManager.UUID_DEFAULT) / gb
        return "$free GB free of $total GB"
    }

    /** Samsung's version number, such as 80500 for One UI 8.5. Null on other phones. */
    private fun oneUi(): String? = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", "ro.build.version.oneui"))
        val v = p.inputStream.bufferedReader().use { it.readText() }.trim().toInt()
        "${v / 10000}.${v % 10000 / 100}"
    }.getOrNull()
}
