package com.vibelight.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One PC the phone knows how to reach. USB endpoints are synthetic and never stored as rows. */
data class Endpoint(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val token: String,
    val usb: Boolean,
)

class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("vibelight", Context.MODE_PRIVATE)

    var flashOnTaskDone: Boolean
        get() = sp.getBoolean(KEY_FLASH, true)
        set(value) = sp.edit().putBoolean(KEY_FLASH, value).apply()

    var vibrateOnTaskDone: Boolean
        get() = sp.getBoolean(KEY_VIBRATE, true)
        set(value) = sp.edit().putBoolean(KEY_VIBRATE, value).apply()

    var usbEnabled: Boolean
        get() = sp.getBoolean(KEY_USB, true)
        set(value) = sp.edit().putBoolean(KEY_USB, value).apply()

    /** Highlight RGB, or 0 to follow the state's own highlight. */
    var highlightColor: Int
        get() = sp.getInt(KEY_HIGHLIGHT, 0)
        set(value) = sp.edit().putInt(KEY_HIGHLIGHT, value).apply()

    /** Overall exposure in percent. */
    var brightness: Int
        get() = sp.getInt(KEY_BRIGHTNESS, DEFAULT_BRIGHTNESS)
        set(value) = sp.edit().putInt(KEY_BRIGHTNESS, value.coerceIn(60, 170)).apply()

    /** Saturation boost in percent. */
    var saturation: Int
        get() = sp.getInt(KEY_SATURATION, DEFAULT_SATURATION)
        set(value) = sp.edit().putInt(KEY_SATURATION, value.coerceIn(80, 190)).apply()

    /** Look of the light: `flow` (liquid colour field) or `lamp` (dome lamps). */
    var theme: LightTheme
        get() = LightTheme.fromWire(sp.getString(KEY_THEME, null))
        set(value) = sp.edit().putString(KEY_THEME, value.wire).apply()

    val endpoints: List<Endpoint>
        get() {
            val raw = sp.getString(KEY_ENDPOINTS, null) ?: return emptyList()
            return try {
                val arr = JSONArray(raw)
                buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        add(
                            Endpoint(
                                id = o.optString("id", UUID.randomUUID().toString()),
                                name = o.optString("name", "PC"),
                                host = o.optString("host", ""),
                                port = o.optInt("port", DEFAULT_PORT),
                                token = o.optString("token", ""),
                                usb = false,
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

    fun addEndpoint(endpoint: Endpoint) {
        val existing = endpoints
        val deduped = existing.filterNot { it.host == endpoint.host && it.port == endpoint.port }
        save(deduped + endpoint.copy(id = endpoint.id.ifBlank { UUID.randomUUID().toString() }))
    }

    fun removeEndpoint(id: String) {
        save(endpoints.filterNot { it.id == id })
    }

    private fun save(list: List<Endpoint>) {
        val arr = JSONArray()
        for (e in list) {
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("name", e.name)
                    .put("host", e.host)
                    .put("port", e.port)
                    .put("token", e.token)
            )
        }
        sp.edit().putString(KEY_ENDPOINTS, arr.toString()).apply()
    }

    companion object {
        const val DEFAULT_PORT = 8791
        const val DEFAULT_BRIGHTNESS = 115
        const val DEFAULT_SATURATION = 130
        private const val KEY_FLASH = "flash_on_task_done"
        private const val KEY_VIBRATE = "vibrate_on_task_done"
        private const val KEY_USB = "usb_enabled"
        private const val KEY_ENDPOINTS = "endpoints"
        private const val KEY_HIGHLIGHT = "highlight_color"
        private const val KEY_BRIGHTNESS = "brightness"
        private const val KEY_SATURATION = "saturation"
        private const val KEY_THEME = "theme"
    }
}
