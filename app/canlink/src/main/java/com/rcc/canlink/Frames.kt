package com.rcc.canlink

/**
 * Splits the CAN adapter's serial stream (38400 baud) into its messages.
 *
 * A message is `5A A5 length type data... checksum`: `length` counts the data bytes, the checksum is the sum of
 * length, type and data, minus one, as one byte (Hiworld adapter H1H2TA010A-221229; measured on the car).
 * Bytes that fit no message are skipped, so a damaged message costs only itself.
 */
class FrameReader(private val onFrame: (type: Int, data: ByteArray) -> Unit) {
    private val buf = ByteArray(4096)
    private var n = 0
    var good = 0L; private set
    var skipped = 0L; private set

    /** May be called from more than one thread (the line's own, and a pretended message for a test): one at a time. */
    @Synchronized
    fun feed(src: ByteArray, off: Int = 0, len: Int = src.size - off) {
        var o = off; var left = len
        while (left > 0) {
            val take = minOf(left, buf.size - n)
            System.arraycopy(src, o, buf, n, take)
            n += take; o += take; left -= take
            drain()
        }
    }

    private fun drain() {
        var i = 0
        while (true) {
            if (n - i < 5) break
            if ((buf[i].toInt() and 0xFF) != 0x5A || (buf[i + 1].toInt() and 0xFF) != 0xA5) { i++; skipped++; continue }
            val len = buf[i + 2].toInt() and 0xFF
            if (len == 0 || len > MAX_DATA) { i++; skipped++; continue }
            if (n - i < len + 5) break                       // the rest has not arrived yet
            var sum = 0
            for (k in i + 2 until i + 4 + len) sum += buf[k].toInt() and 0xFF
            if (((sum - 1) and 0xFF) != (buf[i + 4 + len].toInt() and 0xFF)) { i++; skipped++; continue }
            onFrame(buf[i + 3].toInt() and 0xFF, buf.copyOfRange(i + 4, i + 4 + len))
            good++
            i += len + 5
        }
        if (i > 0) { System.arraycopy(buf, i, buf, 0, n - i); n -= i }
    }

    companion object {
        const val MAX_DATA = 0x91                            // the adapter's own limit

        /** A whole message for the adapter, checksum included. */
        fun build(type: Int, vararg data: Int): ByteArray {
            val f = ByteArray(data.size + 5)
            f[0] = 0x5A; f[1] = 0xA5.toByte(); f[2] = data.size.toByte(); f[3] = type.toByte()
            var sum = data.size + type
            for (k in data.indices) { f[4 + k] = data[k].toByte(); sum += data[k] }
            f[4 + data.size] = (sum - 1).toByte()
            return f
        }

        /** The command to the adapter's added sniffer: mode 0 off, 1 every message number on change, 2 one number only. */
        fun sniffer(mode: Int, watch: Int = 0) = build(0xD0, mode, (watch shr 8) and 0xFF, watch and 0xFF)
    }
}
