package com.turingmirror.rvcmobile.net

import org.json.JSONArray
import org.json.JSONObject

data class RouteInput(val kind: String = "computer", val id: String = "") {
    fun json() = JSONObject().put("kind", kind).put(if (kind == "mobile") "deviceId" else "endpointId", id)
}
data class RouteOutput(val kind: String, val id: String, val enabled: Boolean, val gain: Float, val available: Boolean = false) {
    fun json() = JSONObject().put("kind", kind).put(if (kind.startsWith("mobile")) "deviceId" else "endpointId", id)
        .put("enabled", enabled).put("gain", gain.toDouble())
}
data class LanRoute(val input: RouteInput = RouteInput(), val outputs: List<RouteOutput> = emptyList()) {
    fun json() = JSONObject().put("input", input.json()).put("outputs", JSONArray().apply { outputs.forEach { put(it.json()) } })
    fun output(kind: String, deviceId: String) = outputs.find { it.kind == kind && (!kind.startsWith("mobile") || it.id == deviceId) }
    fun withOutput(value: RouteOutput): LanRoute {
        val index = outputs.indexOfFirst { it.kind == value.kind && (!value.kind.startsWith("mobile") || it.id == value.id) }
        return copy(outputs = outputs.toMutableList().apply { if (index < 0) add(value) else set(index, value) })
    }
    companion object {
        fun from(value: JSONObject): LanRoute {
            val input = value.optJSONObject("input") ?: JSONObject()
            val kind = input.optString("kind", "computer")
            val outputs = value.optJSONArray("outputs") ?: JSONArray()
            return LanRoute(RouteInput(kind, input.optString(if (kind == "mobile") "deviceId" else "endpointId")),
                (0 until outputs.length()).map { outputs.getJSONObject(it) }.map {
                    val type = it.getString("kind")
                    RouteOutput(type, it.optString(if (type.startsWith("mobile")) "deviceId" else "endpointId"),
                        it.optBoolean("enabled"), it.optDouble("gain", 1.0).toFloat(), it.optBoolean("available"))
                })
        }
    }
}
