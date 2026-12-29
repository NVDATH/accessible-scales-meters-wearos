package com.nvdath.scalesmeters

import android.content.Context
import android.os.Environment
import org.json.JSONObject
import java.io.File

data class DeviceConfig(
    val name: String,
    val profile: String,
    val mac: String,
    val bindKey: String? = null
)

object ConfigLoader {
    private const val CONFIG_FILENAME = "devices.json"

    fun loadDevices(context: Context): List<DeviceConfig> {
        // 1. Internal App Storage: /data/data/com.nvdath.scalesmeters/files/devices.json (เสถียรสุดสำหรับ adb run-as)
        val internalFile = File(context.filesDir, CONFIG_FILENAME)

        // 2. External App Storage: /sdcard/Android/data/com.nvdath.scalesmeters/files/devices.json
        val externalFile = File(context.getExternalFilesDir(null), CONFIG_FILENAME)
        
        // 3. Fallback Path: /sdcard/devices.json
        val fallbackFile = File(Environment.getExternalStorageDirectory(), CONFIG_FILENAME)

        val targetFile = when {
            internalFile.exists() && internalFile.canRead() -> internalFile
            externalFile.exists() && externalFile.canRead() -> externalFile
            fallbackFile.exists() && fallbackFile.canRead() -> fallbackFile
            else -> null
        } ?: return emptyList()

        return try {
            val content = targetFile.readText(Charsets.UTF_8)
            val json = JSONObject(content)
            val devicesArray = json.optJSONArray("devices") ?: return emptyList()
            val list = mutableListOf<DeviceConfig>()

            for (i in 0 until devicesArray.length()) {
                val obj = devicesArray.getJSONObject(i)
                val mac = (obj.optString("mac").ifBlank { obj.optString("address") })
                    .uppercase()
                    .trim()
                val bindKey = (obj.optString("bindkey").ifBlank { obj.optString("bind_key") })
                    .trim()
                    .takeIf { it.isNotBlank() }

                if (mac.isNotEmpty()) {
                    list.add(
                        DeviceConfig(
                            name = obj.optString("name", "Unknown Device"),
                            profile = obj.optString("profile", "xiaomiScale"),
                            mac = mac,
                            bindKey = bindKey
                        )
                    )
                }
            }
            list
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }
}
