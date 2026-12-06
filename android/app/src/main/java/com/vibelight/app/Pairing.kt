package com.vibelight.app

import android.net.Uri
import java.util.UUID

/**
 * Pairing payload carried by the QR code the PC plugin displays:
 *
 * `vibelight://pair?v=1&host=192.168.3.18&port=8791&token=...&name=DESKTOP-XXXX`
 */
object Pairing {

    const val SCHEME = "vibelight"
    private const val HOST = "pair"

    fun encode(endpoint: Endpoint): String =
        "vibelight://pair?v=1&host=${endpoint.host}&port=${endpoint.port}" +
            "&token=${endpoint.token}&name=${Uri.encode(endpoint.name)}"

    fun parse(raw: String?): Endpoint? {
        if (raw.isNullOrBlank()) return null
        val uri = try {
            Uri.parse(raw.trim())
        } catch (_: Exception) {
            return null
        }
        if (!SCHEME.equals(uri.scheme, ignoreCase = true)) return null
        if (!HOST.equals(uri.host, ignoreCase = true)) return null
        val host = uri.getQueryParameter("host")?.trim().orEmpty()
        if (host.isEmpty()) return null
        val port = uri.getQueryParameter("port")?.toIntOrNull() ?: Prefs.DEFAULT_PORT
        val token = uri.getQueryParameter("token").orEmpty()
        val name = uri.getQueryParameter("name").orEmpty().ifBlank { host }
        return Endpoint(
            id = UUID.randomUUID().toString(),
            name = name,
            host = host,
            port = port,
            token = token,
            usb = false,
        )
    }
}
