package com.turingmirror.rvcmobile.net

import android.content.SharedPreferences
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class PairingInvitation(val endpoint: String, val instance: String, val name: String, val ticket: String,
                             val version: Int = 1, val fingerprint: String = "") {
    companion object {
        fun parse(raw: String, now: Long = System.currentTimeMillis()): PairingInvitation {
            require(raw.length <= 8192) { "pairing_invalid" }
            val text = raw.trim()
            val payload = if (text.startsWith("{")) text else {
                val uri = URI(text)
                require(uri.scheme == "rvcfabric" && uri.host == "pair" && uri.fragment == null) { "pairing_invalid" }
                val values = uri.rawQuery.orEmpty().split('&').filter { it.startsWith("data=") }
                require(values.size == 1) { "pairing_invalid" }
                URLDecoder.decode(values.single().substringAfter('='), "UTF-8")
            }
            val value = JSONObject(payload)
            val version = value.optInt("version")
            require(value.optString("kind") == "rvc-fabric-pairing" && version in 1..2) { "pairing_invalid" }
            require(value.optLong("expires_at") > now) { "pairing_expired" }
            val instance = value.getString("instance")
            val ticket = value.getString("ticket")
            require(instance.matches(Regex("[a-f0-9]{64}")) && ticket.matches(Regex("[a-f0-9]{64}"))) { "pairing_invalid" }
            val endpoint = bridgeAddress(value.getString("endpoint")).toString().trimEnd('/')
            val fingerprint = if (version == 2) value.getString("fingerprint") else ""
            if (version == 2) {
                require(value.optBoolean("tls") && URI(endpoint).scheme == "https") { "pairing_invalid" }
                InstanceTrustManager.decodeFingerprint(fingerprint)
            }
            return PairingInvitation(endpoint, instance,
                value.optString("name").take(80).ifBlank { "RVC Fabric" }, ticket, version, fingerprint)
        }
    }
}
data class SavedComputer(val id: String, val name: String, val endpoint: String, val token: String,
                         val version: Int = 1, val fingerprint: String = "")
class PairingStore(private val prefs: SharedPreferences) {
    fun computers(): List<SavedComputer> = runCatching {
        val array = JSONArray(prefs.getString("computers", "[]"))
        (0 until array.length()).map { array.getJSONObject(it) }.map {
            SavedComputer(it.getString("id"), it.getString("name"), it.getString("endpoint"), it.getString("token"),
                it.optInt("version", 1), it.optString("fingerprint"))
        }
    }.getOrDefault(emptyList())
    private fun save(values: List<SavedComputer>) {
        val array = JSONArray()
        values.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name).put("endpoint", it.endpoint).put("token", it.token)
            .put("version", it.version).put("fingerprint", it.fingerprint)) }
        check(prefs.edit().putString("computers", array.toString()).commit()) { "pairing_failed" }
    }
    fun forget(id: String) { save(computers().filter { it.id != id }) }
    fun deviceId(): String = prefs.getString("device_id", null) ?: UUID.randomUUID().toString().also {
            check(prefs.edit().putString("device_id", it).commit()) { "pairing_failed" }
        }
    fun pair(invitation: PairingInvitation, phoneName: String): SavedComputer {
        val json = JSONObject().put("ticket", invitation.ticket).put("device_id", deviceId()).put("name", phoneName)
        val request = Request.Builder().url(invitation.endpoint + "/v1/pair")
            .post(json.toString().toRequestBody("application/json".toMediaType())).build()
        val client = InstanceTransport.client(invitation.instance, invitation.version, invitation.fingerprint)
        val call = client.newCall(request).apply { timeout().timeout(15, TimeUnit.SECONDS) }
        val computer = call.execute().use { response ->
            check(response.isSuccessful) { if (response.code == 400) "pairing_expired" else "pairing_failed" }
            val result = JSONObject(requireNotNull(response.body).string())
            require(result.optInt("protocol") == invitation.version && result.optString("instance") == invitation.instance) { "pairing_invalid" }
            val token = result.getString("token")
            require(token.matches(Regex("[a-f0-9]{64}"))) { "pairing_invalid" }
            SavedComputer(invitation.instance, result.optString("name", invitation.name).take(80), invitation.endpoint, token,
                invitation.version, invitation.fingerprint)
        }
        save(listOf(computer) + computers().filter { it.id != computer.id })
        return computer
    }
}
