package com.turingmirror.rvcmobile.vm

import android.content.Context

class ShizukuVirtualMic(private val context: Context) {

    fun isShizukuAvailable(): Boolean {
        return false
    }

    fun start(source: () -> ShortArray, sampleRate: Int): Boolean {
        TODO("待真机验证：见 docs/SHIZUKU.md")
    }

    fun stop() {
    }
}
