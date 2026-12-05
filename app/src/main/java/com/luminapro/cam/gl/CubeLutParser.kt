package com.luminapro.cam.gl

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class CubeLutData(
    val size: Int,
    val rgbBytes: ByteBuffer
)

object CubeLutParser {
    fun parse(inputStream: InputStream): CubeLutData? {
        var lutSize = 0
        val values = ArrayList<Float>(33 * 33 * 33 * 3)

        BufferedReader(InputStreamReader(inputStream)).use { reader ->
            var line = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    if (trimmed.startsWith("LUT_3D_SIZE")) {
                        val parts = trimmed.split(Regex("\\s+"))
                        if (parts.size >= 2) {
                            lutSize = parts[1].toIntOrNull() ?: 0
                        }
                    } else if (!trimmed.startsWith("TITLE") &&
                        !trimmed.startsWith("DOMAIN_") &&
                        !trimmed.startsWith("LUT_1D_SIZE")
                    ) {
                        val parts = trimmed.split(Regex("\\s+"))
                        if (parts.size >= 3) {
                            val r = parts[0].toFloatOrNull()
                            val g = parts[1].toFloatOrNull()
                            val b = parts[2].toFloatOrNull()
                            if (r != null && g != null && b != null) {
                                values.add(r.coerceIn(0f, 1f))
                                values.add(g.coerceIn(0f, 1f))
                                values.add(b.coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                line = reader.readLine()
            }
        }

        if (lutSize <= 1 || values.size < lutSize * lutSize * lutSize * 3) return null

        val byteCount = lutSize * lutSize * lutSize * 3
        val buf = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
        for (i in 0 until byteCount) {
            val byteVal = (values[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            buf.put(byteVal.toByte())
        }
        buf.position(0)
        return CubeLutData(lutSize, buf)
    }
}
