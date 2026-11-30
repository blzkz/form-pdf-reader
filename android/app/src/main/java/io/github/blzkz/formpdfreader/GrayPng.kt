package io.github.blzkz.formpdfreader

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * A grey image (one byte per pixel) in a PNG file, without loss: how the
 * black and white pages of a scan are kept. With two tones it weighs many
 * times less than a JPEG, and about what the page then weighs in the PDF
 * (the same pixels compressed the same way).
 */
object GrayPng {
    private val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun write(file: File, gray: ByteArray, width: Int, height: Int) {
        // Each row after a byte that says it is not filtered.
        val rows = ByteArray((width + 1) * height)
        for (y in 0 until height) System.arraycopy(gray, y * width, rows, y * (width + 1) + 1, width)
        val data = ByteArrayOutputStream()
        DeflaterOutputStream(data).use { it.write(rows) }
        DataOutputStream(file.outputStream().buffered()).use { out ->
            out.write(SIGNATURE)
            // 8 bits, grey, and the only compression, filter and order there are.
            chunk(out, "IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put(byteArrayOf(8, 0, 0, 0, 0)).array())
            chunk(out, "IDAT", data.toByteArray())
            chunk(out, "IEND", ByteArray(0))
        }
    }

    private fun chunk(out: DataOutputStream, type: String, data: ByteArray) {
        val name = type.toByteArray(Charsets.US_ASCII)
        out.writeInt(data.size)
        out.write(name)
        out.write(data)
        out.writeInt(CRC32().apply { update(name); update(data) }.value.toInt())
    }

    /** The pixels, width and height of a file written by [write]. */
    fun read(file: File): Triple<ByteArray, Int, Int> {
        var width = 0
        var height = 0
        val data = ByteArrayOutputStream()
        DataInputStream(file.inputStream().buffered()).use { input ->
            input.skipBytes(SIGNATURE.size)
            while (true) {
                val size = input.readInt()
                val type = ByteArray(4).also { input.readFully(it) }.toString(Charsets.US_ASCII)
                val body = ByteArray(size).also { input.readFully(it) }
                input.readInt()
                when (type) {
                    "IHDR" -> ByteBuffer.wrap(body).let {
                        width = it.getInt()
                        height = it.getInt()
                    }
                    "IDAT" -> data.write(body)
                    "IEND" -> break
                }
            }
        }
        require(width > 0 && height > 0) { file.name }
        val rows = ByteArray((width + 1) * height)
        DataInputStream(InflaterInputStream(data.toByteArray().inputStream())).use { it.readFully(rows) }
        val gray = ByteArray(width * height)
        for (y in 0 until height) System.arraycopy(rows, y * (width + 1) + 1, gray, y * width, width)
        return Triple(gray, width, height)
    }
}
