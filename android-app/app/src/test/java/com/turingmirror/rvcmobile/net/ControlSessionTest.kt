package com.turingmirror.rvcmobile.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ControlSessionTest {
    private var clock = 1000L
    private fun session() = ControlSession { clock }.also {
        it.ready(JSONObject().put("sessionId", "connection").put("bootId", "boot").put("renewIntervalMs", 2400))
    }
    private fun lease(generation: Long = 8) = JSONObject().put("lease", "lease-$generation").put("generation", generation)
        .put("expiresAt", clock + 10_000).put("mine", true)
        .put("holder", JSONObject().put("device_id", "phone").put("session_id", "connection"))
    private fun snapshot(control: JSONObject, revision: Long) = JSONObject().put("bootId", "boot").put("revision", revision)
        .put("generation", 900).put("control", control)

    @Test fun renewalUsesServerIntervalAndLeaseGeneration() {
        val session = session()
        session.granted(lease()); session.snapshot(snapshot(lease(), 4), true)
        clock += 2399
        assertFalse(session.renewalDue())
        clock++
        assertTrue(session.renewalDue())
        session.granted(lease())
        assertFalse(session.renewalDue())
        val first = session.writeParams(JSONObject())
        val second = session.writeParams(JSONObject())
        assertEquals(8, first.getLong("generation"))
        assertEquals(4, first.getLong("expectedRevision"))
        assertNotEquals(first.getString("requestId"), second.getString("requestId"))
        clock += 10_001
        assertFalse(session.canWrite())
    }
    @Test fun observationsAndLostLeaseNeverSilentlyAcquireControl() {
        val session = session()
        session.snapshot(snapshot(lease(), 1), true)
        assertFalse(session.canWrite())
        session.granted(lease())
        assertTrue(session.canWrite())
        session.lost(lease())
        session.snapshot(snapshot(lease(), 1), true)
        session.granted(lease()) // A delayed renewal response cannot undo control.lost.
        assertFalse(session.canWrite())
        session.granted(lease(9))
        assertTrue(session.canWrite())
        session.observe(lease(10).put("holder", JSONObject().put("session_id", "another-connection")))
        assertFalse(session.canWrite())
    }
    @Test fun conflictWaitsForFetchedSnapshotAndPreservesDraftRevision() {
        val session = session()
        session.granted(lease()); session.snapshot(snapshot(lease(), 3), true)
        session.conflict()
        assertFalse(session.canWrite())
        session.snapshot(snapshot(lease(), 4))
        assertFalse(session.canWrite())
        session.snapshot(snapshot(lease(), 4), true)
        assertTrue(session.canWrite())
        assertEquals(3, session.writeParams(JSONObject(), 3).getLong("expectedRevision"))
        assertFalse(session.snapshot(snapshot(lease(), 2), true))
        assertEquals(4, session.revision)
        session.conflict()
        session.snapshot(snapshot(lease(), 5))
        assertFalse(session.canWrite())
        assertFalse(session.snapshot(snapshot(lease(), 4), true))
        assertTrue(session.canWrite())
        assertEquals(5, session.revision)
    }
}
