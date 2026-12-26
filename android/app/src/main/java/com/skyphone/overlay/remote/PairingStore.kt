package com.skyphone.overlay.remote

import android.content.Context
import com.skyphone.overlay.net.KeyStoreTokenCipher
import java.util.Base64

/** The pairing code, encrypted with a key that stays in the Android keystore. */
class PairingStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("skyphone.remote.vault", Context.MODE_PRIVATE)
    private val cipher = KeyStoreTokenCipher("skyphone.remote.pairing")

    fun load(): Pairing? = prefs.getString(KEY, null)?.let { saved ->
        runCatching { Pairing.parse(String(cipher.decrypt(Base64.getDecoder().decode(saved), AAD))) }.getOrNull()
    }

    fun save(pairing: Pairing): Boolean = runCatching {
        val sealed = Base64.getEncoder().encodeToString(cipher.encrypt(pairing.encode().toByteArray(), AAD))
        prefs.edit().putString(KEY, sealed).commit()
    }.getOrDefault(false)

    fun clear() {
        prefs.edit().remove(KEY).commit()
        runCatching { cipher.clear() }
    }

    private companion object {
        const val KEY = "pairing"
        val AAD = "skyphone.remote:pairing".toByteArray()
    }
}
