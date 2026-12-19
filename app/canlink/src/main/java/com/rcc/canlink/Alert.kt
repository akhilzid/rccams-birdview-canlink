package com.rcc.canlink

/** What the door alert says, and when it may show. Plain rules, kept apart from the window that shows them. */
object Alert {
    const val BIRDVIEW = "com.rcc.birdview"

    /** Door bits as the adapter gives them: 0x80 front left, 0x40 front right, 0x20 rear left, 0x10 rear right, 0x08 boot. */
    fun text(doors: Int): String? {
        val open = ArrayList<String>()
        if (doors and 0x40 != 0) open.add("FRONT RIGHT DOOR")
        if (doors and 0x80 != 0) open.add("FRONT LEFT DOOR")
        if (doors and 0x10 != 0) open.add("REAR RIGHT DOOR")
        if (doors and 0x20 != 0) open.add("REAR LEFT DOOR")
        if (doors and 0x08 != 0) open.add("BOOT")
        if (open.isEmpty()) return null
        return open.joinToString("   ·   ") + " OPEN"
    }

    /** The open doors in plain words for the redesigned alert and the home screen: "Rear left", "Front right and boot". */
    fun names(doors: Int): String? {
        val open = ArrayList<String>()
        if (doors and 0x80 != 0) open.add("front left"); if (doors and 0x40 != 0) open.add("front right")
        if (doors and 0x20 != 0) open.add("rear left"); if (doors and 0x10 != 0) open.add("rear right")
        if (doors and 0x08 != 0) open.add("boot")
        if (open.isEmpty()) return null
        val t = if (open.size == 1) open[0] else open.dropLast(1).joinToString(", ") + " and " + open.last()
        return t.replaceFirstChar { it.uppercase() }
    }

    /**
     * The same for a narrow place (the strip beside Android Auto, one line of 280): up to two openings by name, more
     * as a count, "4 doors open", "2 doors and boot open". With four doors open the full words were cut off at the
     * strip's edge (the owner's screenshot, 19 Dec 2026); the car drawn under the line shows which ones.
     */
    fun short(doors: Int): String? {
        val n = Integer.bitCount(doors and 0xF0); val boot = doors and 0x08 != 0
        if (n == 0 && !boot) return null
        if (n + (if (boot) 1 else 0) <= 2) return names(doors) + " open"
        return "$n doors" + (if (boot) " and boot" else "") + " open"
    }

    /**
     * The owner's rule (17 Dec 2026): the alert shows only when the bird view is not on the screen; in front of the
     * bird view, which draws the open door itself, it is in the way.
     */
    fun show(doors: Int, appInFront: String?): Boolean =
        text(doors) != null && !(appInFront != null && (appInFront == BIRDVIEW || appInFront.startsWith("$BIRDVIEW.")))
}
