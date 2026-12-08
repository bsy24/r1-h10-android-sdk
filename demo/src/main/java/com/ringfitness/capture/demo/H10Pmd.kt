package com.ringfitness.capture.demo

/** Raw PMD formats requested by the recorder. Acceleration is signed milligravity. */
internal enum class H10Stream(val id: Int, val rateHz: Int, val resolution: Int, val frameType: Int, val stride: Int) {
    ECG(0, 130, 14, 0, 3),
    ACC(2, 200, 16, 1, 6);

    fun startCommand(): ByteArray {
        val base = byteArrayOf(2, id.toByte(), 0, 1, rateHz.toByte(), 0, 1, 1, resolution.toByte(), 0)
        return if (this == ACC) base + byteArrayOf(2, 1, 8, 0) else base
    }

    fun stopCommand() = byteArrayOf(3, id.toByte())
    fun offsetNs(intervals: Int) = (intervals * 1_000_000_000L + rateHz / 2) / rateHz

    companion object {
        fun fromId(id: Int) = when (id) {
            0 -> ECG
            2 -> ACC
            else -> null
        }
    }
}

/** The acknowledged opcode and measurement must both match the active GATT command. */
internal fun h10ResponseStatus(reply: ByteArray, opcode: Int, stream: H10Stream): Int? =
    if (reply.size >= 4 && reply[0] == 0xf0.toByte() && reply[1].toInt() == opcode && reply[2].toInt() == stream.id)
        reply[3].toInt() and 255 else null

internal class H10Frame private constructor(
    private val bytes: ByteArray, val stream: H10Stream, val tailNs: Long, val count: Int
) {
    fun sampleTime(row: Int) = tailNs - stream.offsetNs(count - 1 - row)
    fun ecgUv(row: Int): Int {
        val p = 10 + 3 * row
        return (bytes[p].toInt() and 255) or ((bytes[p + 1].toInt() and 255) shl 8) or (bytes[p + 2].toInt() shl 16)
    }
    fun accMg(row: Int, axis: Int): Int {
        val p = 10 + 6 * row + 2 * axis
        return (bytes[p].toInt() and 255) or (bytes[p + 1].toInt() shl 8)
    }

    companion object {
        fun decode(bytes: ByteArray, stream: H10Stream): H10Frame {
            require(bytes.size >= 10 + stream.stride && bytes[0].toInt() == stream.id &&
                bytes[9].toInt() == stream.frameType && (bytes.size - 10) % stream.stride == 0) {
                "Unsupported or truncated ${stream.name} frame, length=${bytes.size}, type=${bytes.getOrNull(9)}"
            }
            val count = (bytes.size - 10) / stream.stride
            var tail = 0L
            for (i in 8 downTo 1) tail = (tail shl 8) or (bytes[i].toLong() and 255)
            require(tail >= stream.offsetNs(count - 1)) { "Invalid ${stream.name} sensor timestamp" }
            return H10Frame(bytes, stream, tail, count)
        }
    }
}
