package com.turingmirror.rvcmobile.net

import java.io.File
import java.io.InputStream

object MediaFiles {
    const val MAX_BYTES = 64L * 1024 * 1024
    fun copy(input: InputStream, destination: File, limit: Long = MAX_BYTES) {
        try {
            destination.outputStream().use { out ->
                val buffer = ByteArray(65536)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= limit) { "file_too_large" }
                    out.write(buffer, 0, count)
                }
                require(total > 0) { "empty_audio" }
            }
        } catch (e: Exception) { destination.delete(); throw e }
    }
}
