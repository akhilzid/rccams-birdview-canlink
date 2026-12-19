package com.rcc.birdview

import java.io.File
import java.security.MessageDigest

/**
 * The data the bird view draws with (the cameras' tables, the masks, the car's model), kept apart from the program
 * (the owner, 19 Dec 2026: other people and other cars are to come, with a calibrator or a generator of their own
 * making the data). A data set is a folder of files with a list, `set.txt`; whoever makes it and however it gets to
 * the stereo, the program only reads it:
 *
 *     format 1
 *     generator export_app.py
 *     car_model tata-tiago-ev-2024
 *     calibration pm_v4.json
 *     file <sha-256, 64 hex digits> <bytes> <part: model or calibration> <name>
 *     ...
 *
 * "model" files are the same for every car of that model (the 3D car); "calibration" files belong to one car's own
 * cameras. `format` is what this program can read (FORMAT); a set of another format is refused.
 *
 * A new set is put into a staging folder (on the shared storage, where adb can write) and a file READY is written
 * last. At the app's start it is taken in: every file is copied into the app's own storage while its length and
 * SHA-256 are checked against the list; a file the staging folder lacks is taken from the set in use if that has the
 * very same one (so only changed files need sending). Only a set that is whole replaces the one in use, by renaming;
 * the set before it is kept, and used again if the new one is later found broken. Nothing of the set in use is
 * changed while a new one is taken in.
 */
class PackStore(private val root: File) {
    class Entry(val sha: String, val size: Long, val part: String, val name: String)
    class SetInfo(val id: String, val format: Int, val head: Map<String, String>, val files: List<Entry>, val text: String) {
        val bytes get() = files.sumOf { it.size }
    }

    companion object {
        const val FORMAT = 1
        const val LIST = "set.txt"
        const val READY = "READY"
        const val REFUSED = "REFUSED.txt"

        /** The list, read; null when it is not one (a line that is not understood, a name that leaves the folder, no format). */
        fun parse(text: String): SetInfo? {
            val head = LinkedHashMap<String, String>(); val files = ArrayList<Entry>()
            for (raw in text.lines()) {
                val line = raw.trim(); if (line.isEmpty() || line.startsWith("#")) continue
                val key = line.substringBefore(' '); val rest = line.substringAfter(' ', "").trim()
                if (key == "file") {
                    val p = rest.split(' ', limit = 4)
                    if (p.size != 4) return null
                    val size = p[1].toLongOrNull() ?: return null
                    val name = p[3]
                    if (p[0].length != 64 || !p[0].all { it in '0'..'9' || it in 'a'..'f' } || size < 0) return null
                    if (name.isEmpty() || name == LIST || name == READY || name.contains('/') || name.contains('\\') || name.startsWith(".")) return null
                    if (files.any { it.name == name }) return null
                    files.add(Entry(p[0], size, p[2], name))
                } else if (rest.isNotEmpty() && key !in head) head[key] = rest else return null
            }
            val format = head["format"]?.toIntOrNull() ?: return null
            if (files.isEmpty()) return null
            return SetInfo(sha256(text.toByteArray()).take(16), format, head, files, text)
        }

        fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        /** Copies `from` to `to` (or only reads it, `to` null) and returns its SHA-256 and length. */
        fun copyHashed(from: File, to: File?): Pair<String, Long> {
            val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 16); var n = 0L
            from.inputStream().use { i ->
                val o = to?.outputStream()
                try { while (true) { val k = i.read(buf); if (k < 0) break; md.update(buf, 0, k); o?.write(buf, 0, k); n += k } } finally { o?.close() }
            }
            return md.digest().joinToString("") { "%02x".format(it) } to n
        }
    }

    private val pointer = File(root, "current")

    /** The ids the pointer names: the set in use, then the one before it. */
    private fun named(): List<String> = try { pointer.readLines().map { it.trim() }.filter { it.isNotEmpty() }.take(2) } catch (_: Exception) { emptyList() }

    /** A set's folder if it is whole by a quick look (its list reads, the format is ours, every file is there with its length), else null and why. */
    fun whole(id: String, why: (String) -> Unit = {}): File? {
        val dir = File(root, id)
        val info = try { parse(File(dir, LIST).readText()) } catch (_: Exception) { null } ?: run { why("its list does not read"); return null }
        if (info.id != id) { why("its list is not the one it was taken in with"); return null }
        if (info.format != FORMAT) { why("it is of format ${info.format}, this program reads $FORMAT"); return null }
        for (e in info.files) { val f = File(dir, e.name); if (!f.isFile || f.length() != e.size) { why("${e.name} is missing or not ${e.size} bytes"); return null } }
        return dir
    }

    /** The folder of the set to use: the one in use if whole, else the one before it; null when there is none. `say` hears why one was passed over. */
    fun current(say: (String) -> Unit = {}): File? {
        for ((k, id) in named().withIndex()) {
            whole(id) { say("data set $id${if (k == 0) " (in use)" else " (the one before)"} is not whole: $it") }?.let { if (k > 0) say("data set $id, the one before, is used"); return it }
        }
        return null
    }

    fun info(dir: File): SetInfo? = try { parse(File(dir, LIST).readText()) } catch (_: Exception) { null }

    /**
     * Takes in the set waiting in `staging`, if one is ready there. Returns what happened in words, or null when
     * nothing waits. On any fault the set in use stays as it is and the staging folder gets a note of the reason
     * (REFUSED.txt) in place of READY, so that it is not tried again at every start.
     */
    fun takeIn(staging: File): String? {
        // The app makes the staging folder itself, so that it is its own: on newer Android a folder made by adb's shell
        // inside the app's folder cannot be read by the app (seen on the test device, 19 Dec 2026).
        if (!staging.isDirectory) { staging.mkdirs(); return null }
        if (!staging.canRead() || staging.list() == null) return "a staging folder is there but cannot be read by the app (made by another user?): $staging"
        if (!File(staging, READY).isFile) return null
        fun refuse(why: String): String {
            try { File(staging, REFUSED).writeText(why + "\n") } catch (_: Exception) {}
            File(staging, READY).delete()
            return "the staged data set was refused: $why"
        }
        val info = try { parse(File(staging, LIST).readText()) } catch (_: Exception) { null } ?: return refuse("its list ($LIST) does not read")
        if (info.format != FORMAT) return refuse("it is of format ${info.format}, this program reads $FORMAT")
        val before = named()
        val inUse = before.firstOrNull()?.let { whole(it) }
        val inUseInfo = inUse?.let { info(it) }
        if (inUse != null && inUse.name == info.id) { clear(staging, info); return "the staged data set ${info.id} is the one in use already" }
        var reused = 0
        val fault = build(info, inUse) { e, to ->
            val staged = File(staging, e.name)
            val from = if (staged.isFile) staged else inUseInfo?.files?.firstOrNull { it.name == e.name && it.sha == e.sha }?.let { reused++; File(inUse, it.name) }
            if (from == null) null else copyHashed(from, to)
        }
        if (fault != null) return refuse(fault)
        clear(staging, info)
        return "data set ${info.id} taken in: ${info.files.size} files, %.1f MB (%d of them taken from the set before); calibration ${info.head["calibration"] ?: "?"}, car model ${info.head["car_model"] ?: "?"}".format(info.bytes / 1e6, reused)
    }

    /**
     * Makes the set `info` in the app's storage and puts it in use, the set in use until now (`inUse`) becoming the one
     * to fall back on. `fetch` copies one file to where it is told and returns its SHA-256 and length, or null if it
     * has no such file. Returns null when done, else what went wrong (nothing is changed then).
     */
    private fun build(info: SetInfo, inUse: File?, fetch: (Entry, File) -> Pair<String, Long>?): String? {
        root.mkdirs()
        val tmp = File(root, info.id + ".tmp"); tmp.deleteRecursively()
        if (!tmp.mkdirs()) return "no room could be made for it in the app's storage"
        try {
            for (e in info.files) {
                val (sha, n) = fetch(e, File(tmp, e.name)) ?: run { tmp.deleteRecursively(); return "${e.name} is not there, nor the same in the set in use" }
                if (n != e.size || sha != e.sha) { tmp.deleteRecursively(); return "${e.name} is not as its list says (${n} bytes, SHA-256 ${sha.take(12)}…; listed ${e.size} bytes, ${e.sha.take(12)}…)" }
            }
            File(tmp, LIST).writeText(info.text)
        } catch (ex: Exception) { tmp.deleteRecursively(); return "copying failed: ${ex.javaClass.simpleName} ${ex.message ?: ""}" }
        val dir = File(root, info.id); dir.deleteRecursively()
        if (!tmp.renameTo(dir)) { tmp.deleteRecursively(); return "the finished set could not be put in place" }
        val keep = listOfNotNull(info.id, inUse?.name?.takeIf { it != info.id })
        val ptmp = File(root, "current.tmp"); ptmp.writeText(keep.joinToString("\n") + "\n")
        if (!ptmp.renameTo(pointer)) { pointer.delete(); if (!ptmp.renameTo(pointer)) return "the pointer to the set in use could not be written" }
        // older sets go; the one in use until now stays as the one to fall back on
        root.listFiles()?.forEach { f -> if (f.isDirectory && f.name !in keep) f.deleteRecursively() }
        return null
    }

    /**
     * The data built into the package (its files and its list, `listText`) made into a set and put in use: once for
     * each new built-in data (the id of the last one is remembered), so that a package with data brings its data as
     * it always did, and a later package without data finds it here. A set staged after that stays in use until a
     * package with other data is installed. `open` gives a built-in file. Returns what happened, null when nothing
     * was to do.
     */
    fun seed(listText: String, open: (String) -> java.io.InputStream): String? {
        val info = parse(listText) ?: return "the package's own data has a list that does not read: left as built in"
        val mark = File(root, "seeded")
        if ((try { mark.readText().trim() } catch (_: Exception) { "" }) == info.id) return null
        if (info.format != FORMAT) return "the package's own data is of format ${info.format}, this program reads $FORMAT"
        val inUse = named().firstOrNull()?.let { whole(it) }
        if (inUse?.name != info.id) {
            val fault = build(info, inUse) { e, to ->
                val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 16); var n = 0L
                open(e.name).use { i -> to.outputStream().use { o -> while (true) { val k = i.read(buf); if (k < 0) break; md.update(buf, 0, k); o.write(buf, 0, k); n += k } } }
                md.digest().joinToString("") { "%02x".format(it) } to n
            }
            if (fault != null) return "the package's own data could not be made a set ($fault): used as built in"
        }
        root.mkdirs(); mark.writeText(info.id + "\n")
        return "the package's own data is now data set ${info.id} (${info.files.size} files, %.1f MB)".format(info.bytes / 1e6)
    }

    private fun clear(staging: File, info: SetInfo) {
        for (e in info.files) File(staging, e.name).delete()
        File(staging, LIST).delete(); File(staging, READY).delete(); File(staging, REFUSED).delete()
    }
}
