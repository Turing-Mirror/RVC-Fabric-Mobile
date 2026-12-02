package com.turingmirror.rvcmobile.ui

import org.json.JSONArray
import org.json.JSONObject

fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

data class ConversionResult(val name: String, val file: String)
data class ConversionState(
    val id: String = "", val state: String = "ready", val progress: Float = 0f,
    val original: String = "", val results: List<ConversionResult> = emptyList()
) {
    companion object {
        fun from(json: JSONObject) = ConversionState(json.optString("id"), json.optString("state", "ready"),
            json.optDouble("progress", 0.0).toFloat().coerceIn(0f, 1f), json.optString("original"),
            (json.optJSONArray("results") ?: JSONArray()).objects().map {
                ConversionResult(it.optString("name"), it.optString("file"))
            })
    }
}

data class TargetApp(val id: String, val name: String)
data class AccessCheck(val checked: Boolean = false, val root: Boolean = false, val framework: Boolean = false,
                       val shizuku: Boolean = false, val shizukuGranted: Boolean = false)

interface MobileActions {
    fun toggleEngine()
    fun setRoute(route: com.turingmirror.rvcmobile.net.LanRoute, revision: Long)
    fun connect(host: String, token: String)
    fun disconnect()
    fun scanPairing()
    fun importPairing()
    fun pair(payload: String)
    fun forgetComputer(id: String)
    fun microphone(enabled: Boolean)
    fun chooseFile()
    fun record()
    fun convert(voices: List<String>, pitch: Int)
    fun cancelConversion()
    fun play(file: String)
    fun stopPlayback()
    fun share(file: String)
    fun save(file: String)
    fun checkAccess()
    fun setLanguage(tag: String)
}

object MobileUiConfig {
    const val DEFAULT_PAGE_SIZE = 10
    val pageSizes = listOf(10, 20, 30)
    const val MAX_COMPARISON_VOICES = 8
    const val RECENT_LIMIT = 20
    val languages = listOf("" to "", "zh-Hans" to "简体中文", "zh-Hant" to "繁體中文", "en" to "English",
        "ja" to "日本語", "ko" to "한국어", "es" to "Español", "fr" to "Français", "ru" to "Русский")
}
