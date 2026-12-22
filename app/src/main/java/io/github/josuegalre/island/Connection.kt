package io.github.josuegalre.island

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class HubRoutes(val primary: Hub, val tailscale: HttpUrl? = null, val serverId: String? = null) {
    // Check for reused LAN addresses before attaching credentials. HTTP still requires a trusted network.
    suspend fun select(): Hub {
        if (tailscale == null) return primary
        val expected = requireNotNull(serverId)
        val url = when (expected) {
            Hub.serverId(primary.url) -> primary.url
            Hub.serverId(tailscale) -> tailscale
            else -> throw IOException()
        }
        return Hub(url, primary.token)
    }

    fun encode(): ByteArray {
        val fields = mutableListOf(primary.url.toString(), primary.token)
        if (tailscale != null) fields.addAll(listOf(tailscale.toString(), requireNotNull(serverId)))
        require(fields.none { '\n' in it })
        return fields.joinToString("\n").toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): HubRoutes {
            val fields = bytes.decodeToString().split('\n')
            require(fields.size == 2 || fields.size == 4)
            val primary = Hub(hubAddress(fields[0]), fields[1])
            if (fields.size == 2) return HubRoutes(primary)
            require(identifier.matches(fields[3]))
            return HubRoutes(primary, tailscaleAddress(fields[2], primary.url), fields[3])
        }
    }
}

internal class Connection(context: Context) {
    val preferences = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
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

    fun save(routes: HubRoutes, replaceHub: Boolean = false) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(routes.encode())
        val edit = preferences.edit()
        if (replaceHub) edit.remove("pin").remove("lockedAt").remove("focus")
        check(edit.putString("hub", Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)).commit())
    }

    fun read(): HubRoutes? {
        val bytes = Base64.decode(preferences.getString("hub", null) ?: return null, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return HubRoutes.decode(cipher.doFinal(bytes, 12, bytes.size - 12))
    }

    fun networks(routes: HubRoutes) = if (routes.tailscale == null) flowOf(true) else callbackFlow<Pair<Network, Boolean>?> {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                // A VPN can keep the same Network when moving between Wi-Fi and mobile.
                trySend(network to capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            }

            override fun onLost(network: Network) { trySend(null) }
        }
        if (connectivity.activeNetwork == null) trySend(null)
        connectivity.registerDefaultNetworkCallback(callback)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged().map { it != null }

    fun clear() = preferences.edit { remove("hub"); remove("pin"); remove("lockedAt"); remove("focus") }
}
