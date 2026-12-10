package dev.agyremote.app.data

import android.content.SharedPreferences
import androidx.core.content.edit
import dev.agyremote.app.client.ConnectionConfig

class SettingsStore(private val prefs: SharedPreferences, private val cipher: TokenCipher) {
    /** 三项齐全且 token 能解开才算已配置。 */
    fun load(): ConnectionConfig? {
        val host = prefs.getString(KEY_HOST, null)?.takeIf { it.isNotBlank() } ?: return null
        val port = prefs.getInt(KEY_PORT, 0).takeIf { it in 1..65535 } ?: return null
        val token = prefs.getString(KEY_TOKEN, null)?.let(cipher::decrypt)?.takeIf { it.isNotBlank() } ?: return null
        return ConnectionConfig(host, port, token)
    }

    fun save(config: ConnectionConfig) {
        prefs.edit {
            putString(KEY_HOST, config.host.trim())
            putInt(KEY_PORT, config.port)
            putString(KEY_TOKEN, cipher.encrypt(config.token))
        }
    }

    fun clear() {
        prefs.edit {
            remove(KEY_HOST)
            remove(KEY_PORT)
            remove(KEY_TOKEN)
        }
    }

    var lastCwd: String
        get() = prefs.getString(KEY_CWD, null) ?: ""
        set(value) = prefs.edit { putString(KEY_CWD, value) }

    private companion object {
        const val KEY_HOST = "host"
        const val KEY_PORT = "port"
        const val KEY_TOKEN = "token_enc"
        const val KEY_CWD = "last_cwd"
    }
}
