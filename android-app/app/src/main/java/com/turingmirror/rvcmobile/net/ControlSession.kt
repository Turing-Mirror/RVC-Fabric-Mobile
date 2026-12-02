package com.turingmirror.rvcmobile.net

import org.json.JSONObject
import java.util.UUID

/** Connection-local authority. An observed lease is never an acquired lease. */
class ControlSession(private val now: () -> Long = System::currentTimeMillis) {
    var sessionId = ""; private set
    var bootId = ""; private set
    var renewIntervalMs = 0L; private set
    var revision = -1L; private set
    var refreshing = false; private set
    var control = JSONObject(); private set
    private var acquired: Pair<String, Long>? = null
    private val lost = mutableSetOf<Pair<String, Long>>()
    private var nextRenewal = Long.MAX_VALUE

    @Synchronized fun ready(value: JSONObject) {
        sessionId = value.getString("sessionId")
        bootId = value.getString("bootId")
        renewIntervalMs = value.getLong("renewIntervalMs")
        require(sessionId.isNotEmpty() && renewIntervalMs > 0) { "protocol_mismatch" }
    }
    private fun identity(value: JSONObject) = value.optString("lease", "") to value.optLong("generation", -1)
    @Synchronized fun observe(value: JSONObject) {
        control = JSONObject(value.toString())
        if (value.optJSONObject("holder")?.optString("session_id") != sessionId || identity(value) != acquired) {
            acquired?.let { lost.add(it) }
            acquired = null
        }
    }
    @Synchronized fun granted(value: JSONObject) {
        val key = identity(value)
        if (key in lost || value.optJSONObject("holder")?.optString("session_id") != sessionId) return
        control = JSONObject(value.toString())
        acquired = key
        nextRenewal = now() + renewIntervalMs
    }
    @Synchronized fun lost(value: JSONObject? = null) {
        val key = value?.let(::identity) ?: acquired
        if (key != null) lost.add(key)
        if (value == null || acquired == key) acquired = null
    }
    @Synchronized fun snapshot(value: JSONObject, fetched: Boolean = false): Boolean {
        require(value.getString("bootId") == bootId) { "protocol_mismatch" }
        val next = value.getLong("revision")
        if (next < revision) {
            // A notification may already have delivered a newer state while GET was in flight.
            if (fetched) refreshing = false
            return false
        }
        revision = next
        observe(value.getJSONObject("control"))
        if (fetched) refreshing = false
        return true
    }
    @Synchronized fun conflict() { refreshing = true }
    @Synchronized fun owns(): Boolean = acquired != null && identity(control) == acquired &&
        control.optJSONObject("holder")?.optString("session_id") == sessionId && control.optLong("expiresAt") > now()
    @Synchronized fun canWrite(): Boolean = owns() && revision >= 0 && !refreshing
    @Synchronized fun renewalDue(): Boolean = owns() && now() >= nextRenewal
    @Synchronized fun leaseParams(): JSONObject {
        check(owns()) { "control_required" }
        return JSONObject().put("lease", acquired!!.first).put("generation", acquired!!.second)
    }
    @Synchronized fun writeParams(data: JSONObject, expectedRevision: Long = revision): JSONObject {
        check(canWrite()) { if (refreshing) "revision_conflict" else "control_required" }
        val result = JSONObject(data.toString())
        val lease = leaseParams()
        return result.put("lease", lease.getString("lease")).put("generation", lease.getLong("generation"))
            .put("requestId", UUID.randomUUID().toString()).put("expectedRevision", expectedRevision)
    }
}
