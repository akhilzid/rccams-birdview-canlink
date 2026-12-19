package com.rcc.birdview

import java.io.File

/**
 * Making room for new recordings like a CCTV recorder: the oldest goes first, never a starred one.
 *
 * It stands apart from the recorder, and uses nothing of Android, so that it can be run against a pretend disk
 * thousands of times (TurnoverTest). The first version of this deleted every recording on the real disk
 * (16 Dec 2026, 702 files): it deleted the oldest and read the disk's free room again to decide when to stop, and
 * on that disk the free room did not rise. The rules since:
 *
 *  - how much has to go is worked out once, from the free room at the start of the round; the deleting stops when
 *    files of that size are gone, whatever the disk says afterwards;
 *  - one round never takes more than `maxRound` bytes or `maxFiles` files;
 *  - what has been deleted but has not shown up as free room is remembered (`owed`) and is not deleted a second
 *    time. It is paid off only by room that really appears: the change in free room since the last round, plus
 *    what this app has written meanwhile (`written`), is what the disk has released.
 */
class Turnover(
    private val usable: (File) -> Long = { it.usableSpace },
    private val letGo: (File) -> Unit = { Storage.letGo(it) },
    private val log: (String) -> Unit = {}
) {
    var maxRound = 1L shl 30
    var maxFiles = 40
    /** Deleted, but not yet shown as free room by the disk. */
    var owed = 0L; private set
    private var lastFree = -1L

    private class Old(val file: File, val time: String, val starred: Boolean, val ours: Boolean)

    /**
     * @param root       the folder of our recordings (on the disk: with a folder for each day inside)
     * @param keepFree   make room until this much is free
     * @param stillOk    on the disk: recording there goes on as long as this much is really free
     * @param limit      no more than this of our own recordings in all (0: no limit)
     * @param onDisk     the external disk (true) or the stereo's own storage
     * @param stockDir   the stock app's recordings, taking part only when `stockToo`; its "_impact" files count as starred
     * @param current    the name (without ending) of the file being written, never deleted
     * @param written    bytes this app has written under `root` since the last call
     * @return whether a new recording may be begun there
     */
    fun makeRoom(root: File, keepFree: Long, stillOk: Long, limit: Long, onDisk: Boolean, stockDir: File?, stockToo: Boolean, current: String?, written: Long): Boolean {
        if (!root.isDirectory && !root.mkdirs()) return false
        val all = ArrayList<Old>()
        fun ours(folder: File) {
            for (f in folder.listFiles() ?: return) {
                if (f.isDirectory) { if (onDisk && f.name.length == 8 && f.name.all { it.isDigit() }) ours(f); continue }   // a day's folder
                if (!f.name.startsWith("BV_") || !f.name.endsWith(".mp4")) continue
                all.add(Old(f, f.name.substring(3).take(15), f.name.contains("_star"), true))
            }
        }
        ours(root)
        var total = all.sumOf { it.file.length() }
        val free = usable(root)
        if (!onDisk) owed = 0L
        else {
            if (lastFree >= 0) { val released = (free - lastFree) + Math.max(0L, written); if (released > 0) owed = Math.max(0L, owed - released) }
            if (free >= keepFree) owed = 0L
            lastFree = free
        }
        var need = Math.max(0L, keepFree - free - owed)
        if (limit > 0 && total > limit) need = Math.max(need, total - limit)
        if (need > 0L) {
            if (onDisk && stockDir != null && stockToo) for (f in stockDir.listFiles() ?: emptyArray()) {
                // the stock app's names: N<number>_<date>_<time>_3min.ts, kept ones ..._3min_impact.ts
                val parts = f.name.split("_")
                if (!f.isFile || !f.name.startsWith("N") || !f.name.endsWith(".ts") || parts.size < 3) continue
                all.add(Old(f, parts[1] + "_" + parts[2], f.name.contains("impact"), false))
            }
            all.sortBy { it.time }
            var gone = 0; var freed = 0L
            val most = Math.min(need, maxRound)
            for (o in all) {
                if (freed >= most || gone >= maxFiles) break
                if (o.starred || (current != null && o.file.name.startsWith(current))) continue
                val size = o.file.length()
                if (o.file.delete()) {
                    gone++; freed += size
                    letGo(o.file)
                    if (o.ours) {
                        total -= size
                        for (ext in arrayOf(".csv", ".can")) { val side = File(o.file.path.removeSuffix(".mp4") + ext); if (side.delete()) letGo(side) }
                        o.file.parentFile?.let { p -> if (p != root && (p.list()?.isEmpty() == true)) p.delete() }
                    }
                }
            }
            if (gone > 0) {
                val after = usable(root)
                // whatever room appeared while deleting pays off what is owed, old and new alike
                if (onDisk) { owed = Math.max(0L, owed + freed - Math.max(0L, after - free)); lastFree = after }
                log("recording: made room, $gone oldest recording(s) gone (${freed shr 20} MB); free room ${free shr 20} -> ${after shr 20} MB" + (if (owed > 0) ", ${owed shr 20} MB not released by the disk yet" else ""))
            }
            if (!onDisk) return freed >= need || usable(root) >= keepFree
        }
        if (!onDisk) return true
        // on the disk: write there as long as there really is room for the next files, whatever is still owed
        return usable(root) >= stillOk && (limit <= 0 || total <= limit)
    }
}
