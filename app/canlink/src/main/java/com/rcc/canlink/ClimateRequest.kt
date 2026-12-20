package com.rcc.canlink

/**
 * Asking the car's climate unit for a setting, as its own panel does (the owner, 20 Dec 2026: "Can we control the
 * climate control settings via canbus?"). Nothing of Android in it, so that it is tried on a computer.
 *
 * At every press of a climate button the bus carries 1F1, the setting asked for, about 50 ms after the climate status
 * 23B shows it; bytes 0-3 of the two match (1F1 leaves out 23B's byte 3 bit 7), bytes 4-7 of 1F1 are zero (32 of 36
 * presses in the recordings of 17-20 Dec 2026). The adapter's own climate keys send a 1F1 too, but fill in only the
 * pressed key's field and leave the rest zero, so they are not used. Here a request is the car's present setting
 * (the last 23B) with one field changed; the adapter's added program (version 3, command D2) puts it on the bus.
 *
 *   byte 0: high nibble the air direction 1-5, low nibble the fan step 0-7
 *   byte 1: bit 7 AUTO, bit 6 fresh air (0 = recirculation)
 *   byte 2: bits 0-5 the temperature, bit 6 the front demister
 *   byte 3: bit 6 the climate on, bit 5 the A/C
 */
object ClimateRequest {
    const val ID = 0x1F1
    const val MAX_FAN = 7

    /** Why a request cannot be made now (null: it can). `status`: the last 23B; `ownFan`: the fan step of the adapter's own climate message (type 31), for a cross-check. */
    fun refusal(status: ByteArray?, ownFan: Int?, ready: Boolean?, adapterVersion: Int?): String? = when {
        (adapterVersion ?: 0) < 3 -> "the adapter's program cannot send it (version ${adapterVersion ?: "unknown"}; 3 is needed)"
        ready != true -> "the car is not ready to drive"
        status == null || status.size < 4 -> "the climate's status (23B) has not been seen"
        status[3].toInt() and 0x80 == 0 -> "a climate button is being pressed just now"
        status[3].toInt() and 0x40 == 0 -> "the climate is off"
        ownFan != null && ownFan != fan(status) -> "the climate's status and the adapter's climate message disagree (fan ${fan(status)} and $ownFan)"
        else -> null
    }

    fun fan(status: ByteArray) = status[0].toInt() and 0x0F

    /** The request for the present setting with the fan one step up, or null at the top step. */
    fun fanUp(status: ByteArray): ByteArray? {
        val f = fan(status)
        if (f >= MAX_FAN) return null
        return request(status).also { it[0] = ((it[0].toInt() and 0xF0) or (f + 1)).toByte() }
    }

    /** The request for the present setting with the fan one step down, or null at step 1 (the panel does not go lower). */
    fun fanDown(status: ByteArray): ByteArray? {
        val f = fan(status)
        if (f <= 1) return null
        return request(status).also { it[0] = ((it[0].toInt() and 0xF0) or (f - 1)).toByte() }
    }

    /** The present setting as a request: 23B's bytes 0-3, byte 3 bit 7 left out, the rest zero. */
    fun request(status: ByteArray): ByteArray = ByteArray(8).also { for (k in 0..3) it[k] = status[k]; it[3] = (it[3].toInt() and 0x7F).toByte() }

    /** The command for the adapter's added program (D2): number, then the 8 bytes. */
    fun command(req: ByteArray): IntArray = intArrayOf(ID shr 8, ID and 0xFF) + IntArray(8) { req[it].toInt() and 0xFF }

    fun hex(b: ByteArray) = b.joinToString(" ") { "%02x".format(it.toInt() and 0xFF) }

    /** The adapter's word on the last D2 (its answer's byte 15). */
    fun result(code: Int) = when (code) { 1 -> "queued for the bus"; 2 -> "refused: not the climate request"; 3 -> "refused: its bytes"; 4 -> "refused: too soon after the last"; 5 -> "refused: the adapter's queue is full"; else -> "no word ($code)" }
}
