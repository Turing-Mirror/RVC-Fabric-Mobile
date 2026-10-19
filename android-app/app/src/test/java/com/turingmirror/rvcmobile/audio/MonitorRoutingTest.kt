package com.turingmirror.rvcmobile.audio

import android.media.AudioDeviceInfo
import org.junit.Assert.*
import org.junit.Test

class MonitorRoutingTest {
    @Test fun builtinOutputsCannotMonitor() {
        for (type in listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE, AudioDeviceInfo.TYPE_UNKNOWN)) {
            assertFalse(MonitorRouting.isHeadphone(type))
        }
    }

    @Test fun headphonesCanMonitor() {
        for (type in listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID)) {
            assertTrue(MonitorRouting.isHeadphone(type))
        }
    }
}
