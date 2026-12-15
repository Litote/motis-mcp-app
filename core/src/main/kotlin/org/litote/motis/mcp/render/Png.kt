package org.litote.motis.mcp.render

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * PNG encoding of the pixels drawn by resvg (premultiplied RGBA, 4 bytes a pixel): 8-bit RGB when every pixel is
 * opaque (the images have a background), RGBA otherwise. Each row is filtered with the method that compresses best of
 * None, Sub and Up (sum of the absolute values of the bytes, the heuristic of the PNG specification).
 */
object Png {
    private val SIGNATURE: ByteArray = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    fun encode(width: Int, height: Int, premultipliedRgba: ByteArray): ByteArray {
        require(premultipliedRgba.size == width * height * 4) { "expected ${width * height * 4} bytes, got ${premultipliedRgba.size}" }
        val opaque = (3 until premultipliedRgba.size step 4).all { premultipliedRgba[it] == (-1).toByte() }
        val channels = if (opaque) 3 else 4
        val rows = rows(width, height, premultipliedRgba, channels)
        val out = ByteArrayOutputStream()
        out.write(SIGNATURE)
        DataOutputStream(out).run {
            chunk("IHDR") {
                writeInt(width)
                writeInt(height)
                writeByte(8)
                writeByte(if (opaque) 2 else 6)
                writeByte(0)
                writeByte(0)
                writeByte(0)
            }
            chunk("IDAT") { write(deflate(rows)) }
            chunk("IEND") {}
        }
        return out.toByteArray()
    }

    /** The rows of the image, not premultiplied, each preceded by its filter type. */
    private fun rows(width: Int, height: Int, pixels: ByteArray, channels: Int): ByteArray =
        filter(unpremultiply(width * height, pixels, channels), width * channels, height, channels)

    /** The [count] pixels of [pixels] (premultiplied RGBA) as [channels] bytes each (RGB or RGBA), not premultiplied. */
    private fun unpremultiply(count: Int, pixels: ByteArray, channels: Int): ByteArray {
        val raw = ByteArray(count * channels)
        for (pixel in 0 until count) {
            val source = pixel * 4
            val target = pixel * channels
            val alpha = pixels[source + 3].toInt() and 0xFF
            for (c in 0 until 3) {
                val value = pixels[source + c].toInt() and 0xFF
                raw[target + c] = (if (alpha == 0 || alpha == 255) value else minOf(255, (value * 255 + alpha / 2) / alpha)).toByte()
            }
            if (channels == 4) raw[target + 3] = alpha.toByte()
        }
        return raw
    }

    /**
     * The rows of [raw], each filtered with the filter (None, Sub or Up) giving the smallest sum of absolute values,
     * preceded by its type.
     */
    private fun filter(raw: ByteArray, stride: Int, height: Int, channels: Int): ByteArray {
        val filtered = ByteArray((stride + 1) * height)
        val candidates = Array(3) { ByteArray(stride) }
        for (y in 0 until height) {
            val row = y * stride
            for (i in 0 until stride) {
                val current = raw[row + i].toInt()
                val left = if (i >= channels) raw[row + i - channels].toInt() else 0
                val up = if (y > 0) raw[row - stride + i].toInt() else 0
                candidates[0][i] = current.toByte()
                candidates[1][i] = (current - left).toByte()
                candidates[2][i] = (current - up).toByte()
            }
            // the index of a candidate is its filter type
            val best = candidates.indices.minBy { type -> candidates[type].sumOf { b -> kotlin.math.abs(b.toInt()).toLong() } }
            val target = y * (stride + 1)
            filtered[target] = best.toByte()
            candidates[best].copyInto(filtered, target + 1)
        }
        return filtered
    }

    private fun deflate(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size / 8)
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        try {
            DeflaterOutputStream(out, deflater).use { it.write(data) }
        } finally {
            deflater.end()
        }
        return out.toByteArray()
    }

    private fun DataOutputStream.chunk(type: String, content: DataOutputStream.() -> Unit) {
        val data = ByteArrayOutputStream().also { DataOutputStream(it).content() }.toByteArray()
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        writeInt(data.size)
        write(typeBytes)
        write(data)
        writeInt(CRC32().apply { update(typeBytes); update(data) }.value.toInt())
    }
}
