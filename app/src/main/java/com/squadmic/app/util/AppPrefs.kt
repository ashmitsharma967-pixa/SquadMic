package com.squadmic.app.util

import android.content.Context
import java.security.SecureRandom

object AppPrefs {
    private const val PREFS_NAME = "squadmic_prefs"
    private const val KEY_DISPLAY_NAME = "display_name"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_LAST_MODE = "last_mode"
    private const val KEY_AUTO_OVERLAY = "auto_overlay"
    private const val KEY_MIGRATED_V2 = "migrated_v2_lan_default"
    private const val LEGACY_EMULATOR_URL = "ws://10.0.2.2:8080"

    private const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private val random = SecureRandom()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).also { p ->
            if (!p.getBoolean(KEY_MIGRATED_V2, false)) {
                val editor = p.edit().putBoolean(KEY_MIGRATED_V2, true)
                val oldUrl = p.getString(KEY_SERVER_URL, null)
                if (oldUrl == null || oldUrl.trim() == LEGACY_EMULATOR_URL) {
                    editor.putString(KEY_SERVER_URL, "")
                    editor.putString(KEY_LAST_MODE, "LAN")
                }
                editor.apply()
            }
        }

    fun getDisplayName(context: Context): String {
        val p = prefs(context)
        val saved = p.getString(KEY_DISPLAY_NAME, null)
        if (!saved.isNullOrBlank()) return saved
        val generated = "Gamer${100 + random.nextInt(900)}"
        p.edit().putString(KEY_DISPLAY_NAME, generated).apply()
        return generated
    }

    fun setDisplayName(context: Context, name: String) {
        val clean = name.trim().take(20).ifEmpty { "Player" }
        prefs(context).edit().putString(KEY_DISPLAY_NAME, clean).apply()
    }

    fun getServerUrl(context: Context): String {
        return prefs(context).getString(KEY_SERVER_URL, "") ?: ""
    }

    fun setServerUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_SERVER_URL, url.trim()).apply()
    }

    fun getLastMode(context: Context): String {
        return prefs(context).getString(KEY_LAST_MODE, "LAN") ?: "LAN"
    }

    fun setLastMode(context: Context, mode: String) {
        prefs(context).edit().putString(KEY_LAST_MODE, mode).apply()
    }

    fun isAutoOverlayEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_OVERLAY, true)
    }

    fun setAutoOverlayEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_OVERLAY, enabled).apply()
    }

    fun generatePartyCode(length: Int = 6): String {
        val sb = StringBuilder(length)
        repeat(length) {
            sb.append(CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)])
        }
        return sb.toString()
    }

    fun normalizeCode(raw: String): String {
        return raw.uppercase().filter { it.isLetterOrDigit() }.take(8)
    }

    fun generatePeerId(): String {
        val bytes = ByteArray(8)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
