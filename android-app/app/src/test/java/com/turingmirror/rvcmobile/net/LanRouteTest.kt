package com.turingmirror.rvcmobile.net

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LanRouteTest {
    @Test fun writesCompleteRouteWithoutReadOnlyFieldsOrChangingOtherPhones() {
        val original = LanRoute.from(JSONObject("""{"input":{"kind":"computer","endpointId":"mic"},"outputs":[
            {"kind":"mobileMonitor","deviceId":"other","enabled":true,"gain":0.4,"available":true},
            {"kind":"computer","endpointId":"out","enabled":false,"gain":1,"available":false}]}"""))
        val result = original.withOutput(RouteOutput("mobileMonitor", "this", true, 1.2f))
        assertEquals(original.outputs.first(), result.outputs.first())
        assertEquals(3, result.json().getJSONArray("outputs").length())
        assertFalse(result.json().toString().contains("available"))
        assertEquals("mic", result.json().getJSONObject("input").getString("endpointId"))
    }
}
