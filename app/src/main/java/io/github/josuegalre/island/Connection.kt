package io.github.josuegalre.island

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Connection(context: Context) {
    val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    val configured get() = preferences.contains("hub")
    internal var focus: Focus?
        get() = preferences.getString("focus", null)?.let(::Focus)
        set(value) = preferences.edit { putString("focus", value?.key) }
    var privateMode: Boolean
        get() = preferences.getBoolean("private", false)
        set(value) = preferences.edit { putBoolean("private", value) }
    var pinned: String?
        get() = preferences.getString("pin", null)?.takeIf(identifier::matches)
        set(value) = preferences.edit { putString("pin", value) }
    var lockedAt: Long
        get() = preferences.getLong("lockedAt", 0)
        set(value) = preferences.edit { putLong("lockedAt", value) }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "island.hub"
        return store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    fun save(hub: Hub) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal("${hub.url}\n${hub.token}".toByteArray())
        check(preferences.edit().remove("pin").remove("lockedAt").remove("focus")
            .putString("hub", Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)).commit())
    }

    fun read(): Hub? {
        val bytes = Base64.decode(preferences.getString("hub", null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        val (url, token) = cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString().split('\n', limit = 2)
        return Hub(hubAddress(url), token)
    }

    fun clear() = preferences.edit { remove("hub"); remove("pin"); remove("lockedAt"); remove("focus") }
}
