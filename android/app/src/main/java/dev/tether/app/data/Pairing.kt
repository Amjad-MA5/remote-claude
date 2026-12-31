package dev.tether.app.data

import android.content.Context
import androidx.core.content.edit
import kotlinx.serialization.Serializable
import java.net.URLDecoder

/** Everything needed to reach one computer and to know it is the right one. */
@Serializable
data class Pairing(
    val name: String,
    val hosts: List<String>,
    val port: Int,
    val token: String,
    /** SHA-256 of the computer's certificate, in lowercase hex. */
    val fingerprint: String,
) {
    companion object {
        /** Reads the link in the QR code, or returns null if it is something else. */
        fun parse(link: String): Pairing? {
            val query = link.trim().takeIf { it.startsWith("tether://pair?") }?.substringAfter('?') ?: return null
            val values = query.split('&').mapNotNull { part ->
                val (key, value) = part.split('=', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
                key to runCatching { URLDecoder.decode(value, "UTF-8") }.getOrElse { return null }
            }
            fun one(key: String) = values.firstOrNull { it.first == key }?.second
            val hosts = values.filter { it.first == "h" && it.second.isNotBlank() }.map { it.second }
            return Pairing(
                name = one("n") ?: "Computer",
                hosts = hosts.ifEmpty { return null },
                port = one("p")?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null,
                token = one("t")?.takeIf { it.length >= 32 } ?: return null,
                fingerprint = one("f")?.lowercase()?.takeIf { Regex("[0-9a-f]{64}").matches(it) } ?: return null,
            )
        }
    }
}

/** Settings kept on the phone. Private to the app and left out of backups (see the manifest). */
class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("tether", Context.MODE_PRIVATE)

    var pairing: Pairing?
        get() = prefs.getString("pairing", null)?.let { runCatching { BridgeJson.decodeFromString<Pairing>(it) }.getOrNull() }
        set(value) = prefs.edit {
            if (value == null) remove("pairing") else putString("pairing", BridgeJson.encodeToString(value))
        }

    var notify: Boolean
        get() = prefs.getBoolean("notify", false)
        set(value) = prefs.edit { putBoolean("notify", value) }
}
