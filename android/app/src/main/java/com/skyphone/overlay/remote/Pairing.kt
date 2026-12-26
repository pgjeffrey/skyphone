package com.skyphone.overlay.remote

import org.json.JSONObject
import java.net.URI
import java.util.Base64

/** Where the backend is, how to sign in to it, and (for a self-signed server) which certificate to expect. */
data class Pairing(val url: String, val token: String, val pin: String?) {
    val host: String get() = URI(url).host

    // The token must never reach a log through string interpolation.
    override fun toString() = "Pairing($host)"

    fun encode(): String = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(
        JSONObject().put("u", url).put("t", token).apply { pin?.let { put("p", it) } }.toString().toByteArray())

    companion object {
        private const val PREFIX = "skyphone1."

        /** Reads the code printed by `skyphone_server.py --pair`. Null when it is damaged or not encrypted (wss). */
        fun parse(raw: String): Pairing? = runCatching {
            val code = raw.filterNot(Char::isWhitespace)
            require(code.startsWith(PREFIX))
            val json = JSONObject(String(Base64.getUrlDecoder().decode(code.removePrefix(PREFIX))))
            val uri = URI(json.getString("u"))
            require(uri.scheme == "wss" && !uri.host.isNullOrEmpty() && uri.userInfo == null && uri.fragment == null)
            val token = json.getString("t")
            require(token.matches(Regex("[A-Za-z0-9_-]{32,128}")))
            val pin = json.optString("p").ifEmpty { null }
            require(pin == null || pin.matches(Regex("[0-9a-f]{64}")))
            Pairing(uri.toString(), token, pin)
        }.getOrNull()
    }
}
