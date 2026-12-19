package com.rcc.birdview

import java.io.File

/** Finding the external disk the stock 360 app records on (on the Tiago EV's stereo: /storage/udisk1, files in DCIM/Camera). */
object Storage {
    class Disk(val ours: File, val stock: File?)

    /**
     * The folder for our recordings on that disk ("Birdview" at its top) and the stock app's folder, or null when
     * no such disk is there or it cannot be written to. Looked for again every time: a disk can be pulled out.
     */
    fun find(override: String? = null): Disk? {
        if (override != null) { val f = File(override); return if ((f.isDirectory || f.mkdirs()) && writable(f)) Disk(f, File(f, "stock").takeIf { it.isDirectory }) else null }
        // An app sees /storage/<disk> read-only for a plugged-in disk, even with the storage permission (Android 9:
        // only its own Android/data folder there can be written). As a system app this one is in the "media_rw"
        // group and may write the same disk under /mnt/media_rw/<disk> (seen on the stereo, 16 Dec 2026): that way
        // first, then the ordinary way.
        val names = ArrayList<String>()
        names.add("udisk1")
        for (top in arrayOf("/mnt/media_rw", "/storage")) for (f in File(top).listFiles() ?: emptyArray())
            if (f.isDirectory && f.name != "emulated" && f.name != "self" && f.name != "sdcard0" && f.name !in names) names.add(f.name)
        val roots = ArrayList<File>()
        for (nm in names) { roots.add(File("/mnt/media_rw", nm)); roots.add(File("/storage", nm)) }
        // the disk with the stock app's recordings on it comes first
        roots.sortByDescending { File(it, "DCIM/Camera").isDirectory }
        for (r in roots) {
            if (!r.isDirectory) continue
            val ours = File(r, "Birdview")
            if ((ours.isDirectory || ours.mkdirs()) && writable(ours)) return Disk(ours, File(r, "DCIM/Camera").takeIf { it.isDirectory })
        }
        return null
    }

    /**
     * A file deleted under /mnt/media_rw/<disk> may still be held by the system's other view of the same disk
     * (/storage/<disk>), and its space is then not released. Asking that view for the file makes it notice that
     * the file is gone (seen on the stereo, 16 Dec 2026).
     */
    fun letGo(f: File) {
        val p = f.path
        if (p.startsWith("/mnt/media_rw/")) try { File("/storage/" + p.removePrefix("/mnt/media_rw/")).exists() } catch (_: Exception) {}
    }

    private fun writable(dir: File): Boolean = try {
        val probe = File(dir, ".probe")
        probe.writeText("x"); probe.delete()
    } catch (_: Exception) { false }
}
