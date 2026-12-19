package com.rcc.canlink

/**
 * The phone calls the stereo tells of, each by its own number in the stereo's list (the broadcast's CALL_ID), and
 * which of them the call notice is about.
 *
 * Kept one by one since 19 Dec 2026: with a single "the call" a second call arriving in the middle of one took its
 * place, and when the second ended the notice of the first went with it although that call was still on (the owner:
 * "in a middle call another call arrived and the notification disappeared, then the ongoing call notification also").
 *
 * States as the stereo's in-call service sends them (Android's own call states): 1 dialling, 2 ringing, 3 held,
 * 4 answered, 7 ended. Others (0 new, 9 connecting, 10 hanging up) keep the call in the list without changing what shows.
 */
class Calls(private val clock: () -> Long) {
    class One(val id: String) {
        var state = -1
        var activeAt = 0L              // when it was first answered: the running time counts from there, across a hold
        var num: String? = null
        var name: String? = null
        var lookedUp: String? = null   // the number the phone book has been asked for (found or not)
    }

    enum class Kind { RINGING, DIALLING, LIVE }

    /** The call to show, as what, and how many other calls are on beside it. */
    class Show(val call: One, val kind: Kind, val others: Int)

    private val all = LinkedHashMap<String, One>()
    val count: Int get() = all.size

    /** News of one call. Returns it, or null when that was its end. */
    fun told(id: String, state: Int, num: String?): One? {
        if (state == ENDED) { all.remove(id); return null }
        val c = all.getOrPut(id) { One(id) }
        if (state == ACTIVE && c.activeAt == 0L) c.activeAt = clock()
        c.state = state
        if (num != null && num != c.num) { c.num = num; c.name = null }
        return c
    }

    fun clear() = all.clear()

    /**
     * A ringing call first (the newest), then one being dialled, then the one that is on (answered before held).
     * Null when no call is in one of those states.
     */
    fun show(): Show? {
        val on = all.values.filter { it.state == DIALLING || it.state == RINGING || it.state == HELD || it.state == ACTIVE }
        val c = on.lastOrNull { it.state == RINGING }?.let { it to Kind.RINGING }
            ?: on.lastOrNull { it.state == DIALLING }?.let { it to Kind.DIALLING }
            ?: (on.firstOrNull { it.state == ACTIVE } ?: on.firstOrNull { it.state == HELD })?.let { it to Kind.LIVE }
            ?: return null
        return Show(c.first, c.second, on.size - 1)
    }

    companion object {
        const val DIALLING = 1; const val RINGING = 2; const val HELD = 3; const val ACTIVE = 4; const val ENDED = 7
        fun word(st: Int) = when (st) { DIALLING -> "dialling"; RINGING -> "ringing"; HELD -> "held"; ACTIVE -> "answered"; ENDED -> "ended"; else -> "?" }
    }
}
