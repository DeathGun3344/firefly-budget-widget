package dev.fireflybudget.widget

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.net.URI
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

class Store(context: Context) {
    companion object { private val snapshotLock = Any() }
    private val prefs = context.getSharedPreferences("budget_widget", Context.MODE_PRIVATE)
    val endpoint: String? get() = prefs.getString("endpoint", null)
    val snapshot: Snapshot? get() = runCatching { prefs.getString("snapshot", null)?.let(Snapshot::parse) }.getOrNull()
    val error: Boolean get() = prefs.getBoolean("error", false)
    val errorReason: String? get() = prefs.getString("error_reason", null)
    val pushConfig: String? get() = prefs.getString("push_config", null)
    val pushRegistered: Boolean get() = prefs.getBoolean("push_registered", false)
    val pushDelivered: Boolean get() = prefs.getBoolean("push_delivered", false)
    fun setPushDelivered() { prefs.edit().putBoolean("push_delivered", true).apply() }
    val periodicHours: Long get() = prefs.getLong("periodic_hours", 0)
    fun setPeriodicHours(value: Long) { prefs.edit().putLong("periodic_hours",value).apply() }
    fun setPushConfig(value: String) { prefs.edit().putString("push_config",value).apply() }
    fun setPushRegistered(value: Boolean) { prefs.edit().putBoolean("push_registered",value).apply() }
    fun clearPush() { prefs.edit().remove("push_config").remove("push_registered").remove("push_delivered").apply() }
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("firefly-widget-credential", null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder("firefly-widget-credential",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun token(): String? = runCatching {
        val packed = prefs.getString("token", null) ?: return null
        val parts = packed.split(":")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }.getOrNull()
    fun configure(raw: String, token: String) {
        val uri = URI(raw.trim())
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.fragment == null && uri.query == null) { "Enter an HTTPS endpoint without credentials or query." }
        require(token.length in 24..512 && !token.any { it.isWhitespace() }) { "Enter the widget access token." }
        val changed = endpoint != uri.toASCIIString() || this.token() != token
        if (changed) clearPush()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val encoded = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(token.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        check(prefs.edit().putString("endpoint", uri.toASCIIString()).putString("token", encoded).remove("snapshot").remove("error_reason").putBoolean("error", false).commit())
    }
    fun store(raw: String) = synchronized(snapshotLock) {
        val incoming = Snapshot.parse(raw)
        if (snapshot?.updated?.isAfter(incoming.updated) == true) return
        prefs.edit().putString("snapshot", raw).remove("error_reason").putBoolean("error", false).apply()
    }
    fun markError(reason: String, started: java.time.Instant) = synchronized(snapshotLock) {
        if (snapshot?.updated?.isAfter(started) == true) return@synchronized
        prefs.edit().putBoolean("error", true).putString("error_reason", reason).apply()
    }
    fun observe() = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Triple(snapshot, error, errorReason)) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Triple(snapshot, error, errorReason))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun clear() { prefs.edit().clear().commit() }
}
