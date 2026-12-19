package com.rcc.birdview

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Random

/**
 * A rehearsal of the room-making (Turnover) against a pretend disk, before it ever runs on the real one again.
 *
 * The pretend disk is a real folder with real (empty-bodied) files, at a thousandth of the real sizes: 1 KB here
 * stands for 1 MB there. What it reports as free room is worked out by the test, and can be made to misbehave the
 * way the car's disk did on 16 Dec 2026, when deleted files did not show up as free room and the first version of
 * this code deleted all 702 recordings.
 *
 * After every single round the same rules are checked (see `Drive.round`): never more than the round's limit, never
 * a starred, kept, current or foreign file, always the oldest first, and never more in all than was written plus
 * what was missing at the start.
 */
class TurnoverTest {
    companion object {
        const val K = 1024L                 // stands for 1 MB
        const val CAPACITY = 57_000 * K     // the car's disk: 57 GB
        const val SMALL = 12_000 * K        // a smaller disk, where the size does not matter to the question
        const val KEEP = 1536 * K
        const val STILL_OK = 300 * K
        const val ROUND = 1024 * K
        val stampOf: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")
        val dayOf: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
    }

    enum class Mode { NORMAL, HELD_UNTIL_ASKED, HELD_FOR_EVER, LATE, JITTER }

    private val tops = ArrayList<File>()
    @After fun tidy() { for (t in tops) t.deleteRecursively() }

    private fun make(f: File, size: Long) { f.parentFile?.mkdirs(); RandomAccessFile(f, "rw").use { it.setLength(size) } }

    /** The disk: its files are real, its free room is what the test says it is. */
    inner class Disk(var mode: Mode, val capacity: Long = CAPACITY, val seed: Long = 1) {
        val top = File("build/turnover-test/" + System.nanoTime() + "_" + tops.size).also { it.mkdirs(); tops.add(it) }
        val ours = File(top, "Birdview")
        val stock = File(top, "DCIM/Camera")
        private var seen = HashMap<String, Long>()
        private var held = 0L
        private val late = ArrayList<LongArray>()      // [read number at which it is released, bytes]
        val asked = HashSet<String>()
        private var reads = 0L
        private val rnd = Random(seed)
        var jitter = 20 * K
        var lateBy = 5

        fun files(): HashMap<String, Long> {
            val m = HashMap<String, Long>()
            java.nio.file.Files.walkFileTree(top.toPath(), object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(f: java.nio.file.Path, a: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (a.isRegularFile) m[f.toString()] = a.size()
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            })
            return m
        }
        fun letGo(f: File) { asked.add(f.path) }
        fun trueFree(): Long = capacity - files().values.sum() - held

        fun usable(): Long {
            reads++
            val now = files()
            for ((p, size) in seen) if (p !in now) when (mode) {
                Mode.NORMAL, Mode.JITTER -> {}
                Mode.HELD_UNTIL_ASKED -> if (p !in asked) held += size
                Mode.HELD_FOR_EVER -> held += size
                Mode.LATE -> { held += size; late.add(longArrayOf(reads + lateBy, size)) }
            }
            seen = now
            val it = late.iterator()
            while (it.hasNext()) { val l = it.next(); if (l[0] <= reads) { held -= l[1]; it.remove() } }
            var free = capacity - now.values.sum() - held
            if (mode == Mode.JITTER) free += (rnd.nextDouble() * 2 - 1).times(jitter).toLong()
            return Math.max(0L, free)
        }

        fun stockFile(n: Int, t: LocalDateTime, size: Long, impact: Boolean = false): File =
            File(stock, "N%07d_%s_3min%s.ts".format(n, stampOf.format(t), if (impact) "_impact" else "")).also { make(it, size) }
    }

    /** What the recorder does, minute after minute: make room, then write the next file (on the disk, or inside the stereo). */
    inner class Drive(val disk: Disk, var stockToo: Boolean = true, var limit: Long = 0L, seed: Long = 7) {
        val said = ArrayList<String>()
        val turn = Turnover(usable = { disk.usable() }, letGo = { disk.letGo(it) }, log = { said.add(it) }).also { it.maxRound = ROUND }
        var clock: LocalDateTime = LocalDateTime.of(2026, 12, 16, 8, 0, 0)
        var stepMinutes = 7L
        var fileSize: () -> Long = { 90 * K }
        var starEvery = 0
        val rnd = Random(seed)
        var written = 0L           // since the last round, as the recorder counts it
        var writtenInAll = 0L
        var deletedInAll = 0L
        var onDisk = 0; var inside = 0
        var deletions = 0
        var current: String? = null
        var slack = 300 * K
        val free0 = disk.trueFree()
        private var biggest = 0L

        private fun time(name: String): String? = when {
            name.startsWith("BV_") && name.endsWith(".mp4") -> name.substring(3).take(15)
            name.startsWith("N") && name.endsWith(".ts") && name.split("_").size >= 3 -> name.split("_").let { it[1] + "_" + it[2] }
            else -> null
        }
        private fun protectedFile(path: String): Boolean { val n = File(path).name; return n.contains("_star") || n.contains("impact") || (current != null && n.startsWith(current!!)) }
        private fun isStock(path: String) = path.startsWith(disk.stock.path + File.separator)
        private fun isOurs(path: String) = path.startsWith(disk.ours.path + File.separator)
        private fun day(path: String) = File(path).parentFile!!.let { it == disk.ours || (it.parentFile == disk.ours && it.name.length == 8 && it.name.all { c -> c.isDigit() }) }
        /** May this file ever be deleted by the room-making? */
        private fun deletable(path: String): Boolean {
            if (time(File(path).name) == null || protectedFile(path)) return false
            if (isStock(path)) return stockToo && File(path).parentFile == disk.stock
            return isOurs(path) && File(path).name.startsWith("BV_") && day(path)
        }

        /** One round of making room, with every rule checked. Returns what the recorder was told. */
        fun round(keep: Long = if (stockToo) KEEP else STILL_OK): Boolean {
            val before = disk.files()
            val ok = turn.makeRoom(disk.ours, keep, STILL_OK, limit, true, disk.stock, stockToo, current, written)
            written = 0L
            val after = disk.files()
            val gone = before.keys.filter { it !in after }
            val main = gone.filter { time(File(it).name) != null }
            for (g in gone) {
                val n = File(g).name
                if (n.endsWith(".csv") || n.endsWith(".can")) { assertTrue("a table went without its recording: $g", g.dropLast(4) + ".mp4" in gone) }
                else assertTrue("a file was deleted that must never be: $g", deletable(g))
                assertTrue("the system's other view was not asked about $g", g in disk.asked)
            }
            for (m in main) if (m.endsWith(".mp4")) for (ext in arrayOf(".csv", ".can")) assertFalse("left behind: ${m.dropLast(4) + ext}", (m.dropLast(4) + ext) in after)
            val bytes = main.sumOf { before[it]!! }
            biggest = Math.max(biggest, before.values.maxOrNull() ?: 0L)
            assertTrue("one round took ${main.size} files", main.size <= turn.maxFiles)
            assertTrue("one round took ${bytes / K} of at most ${turn.maxRound / K}", bytes <= turn.maxRound + biggest)
            // the oldest first: nothing that stays and could have gone is older than something that went
            if (main.isNotEmpty()) {
                val newestGone = main.maxOf { time(File(it).name)!! }
                val oldestLeft = after.keys.filter { deletable(it) }.minOfOrNull { time(File(it).name)!! }
                if (oldestLeft != null) assertTrue("not the oldest first: $newestGone went, $oldestLeft stays", newestGone <= oldestLeft)
                deletions++
            }
            deletedInAll += bytes
            // never more in all than was written, plus what was missing at the start
            if (limit == 0L) assertTrue("deleted ${deletedInAll / K} in all, with ${writtenInAll / K} written and ${Math.max(0L, keep - free0) / K} missing at the start",
                deletedInAll <= writtenInAll + Math.max(0L, keep - free0) + slack)
            assertTrue("the room-making's own folder is gone", disk.ours.isDirectory)
            return ok
        }

        /** One file of the drive: where it goes depends on what the room-making says. */
        fun minute(): Boolean {
            val ok = round()
            clock = clock.plusMinutes(stepMinutes)
            val size = fileSize()
            if (ok) {
                assertTrue("told to write ${size / K} with only ${disk.trueFree() / K} really free", disk.trueFree() >= size + 2 * K)
                val star = starEvery > 0 && rnd.nextInt(starEvery) == 0
                val base = File(File(disk.ours, dayOf.format(clock)), "BV_" + stampOf.format(clock) + (if (star) "_star" else ""))
                make(File(base.path + ".mp4"), size); make(File(base.path + ".csv"), K); make(File(base.path + ".can"), K)
                written += size + 2 * K; writtenInAll += size + 2 * K; onDisk++
            } else inside++
            return ok
        }
        fun minutes(n: Int) { repeat(n) { minute() } }
        fun stockLeft() = (disk.stock.list() ?: emptyArray()).count { it.endsWith(".ts") }
    }

    /** A disk as the car's was: full of the stock app's three-minute files, a few of them kept ones. */
    private fun fullOfStock(mode: Mode, free: Long, seed: Long = 1, capacity: Long = CAPACITY): Disk {
        val d = Disk(mode, capacity = capacity, seed = seed)
        d.ours.mkdirs()
        var t = LocalDateTime.of(2026, 11, 20, 7, 0, 0)
        var n = 11000
        var room = capacity - free
        d.stockFile(1183, LocalDateTime.of(2025, 10, 22, 19, 1, 39), 80 * K, impact = true); room -= 80 * K
        d.stockFile(2603, LocalDateTime.of(2025, 12, 27, 15, 36, 42), 80 * K, impact = true); room -= 80 * K
        while (room >= 80 * K) { d.stockFile(n++, t, 80 * K); t = t.plusMinutes(3); room -= 80 * K }
        if (room > 0) make(File(d.top, "other/things.bin"), room)
        return d
    }

    // ---- the ordinary life of the disk ----

    @Test fun ordinaryTurnover() {
        val disk = fullOfStock(Mode.NORMAL, free = 1000 * K)
        val stock0 = disk.stock.list()!!.size
        assertTrue(stock0 > 690)
        val d = Drive(disk)
        d.slack = 200 * K
        d.minutes(900)
        assertEquals("every recording belongs on the disk", 900, d.onDisk)
        assertEquals("only the two kept files of the stock app are left", 2, d.stockLeft())
        // the disk has gone round several times, and stays full to the line
        val free = disk.trueFree()
        assertTrue("free room ${free / K}", free >= KEEP - 100 * K && free <= KEEP + 100 * K)
        assertTrue(d.deletedInAll > CAPACITY)
        // old days' folders do not pile up
        val days = disk.ours.list()!!.size
        assertTrue("$days day folders", days <= 6)
    }

    @Test fun heldUntilTheOtherViewIsAsked() {
        // the car's disk as understood: room comes back once /storage is asked for the deleted name
        val disk = fullOfStock(Mode.HELD_UNTIL_ASKED, free = 400 * K, capacity = SMALL)
        val d = Drive(disk)
        d.minutes(1500)
        assertEquals(1500, d.onDisk)
        assertEquals(0L, d.turn.owed)
        val free = disk.trueFree()
        assertTrue("free room ${free / K}", free >= KEEP - 100 * K && free <= KEEP + 100 * K)
    }

    // ---- 16 December ----

    @Test fun theMorningOfThe16th() {
        // full disk, and nothing that is deleted ever shows up as free room
        val disk = fullOfStock(Mode.HELD_FOR_EVER, free = 100 * K)
        val stock0 = disk.stock.list()!!.size
        val d = Drive(disk)
        d.minutes(500)
        assertEquals("nothing may be written to a disk without room", 0, d.onDisk)
        assertEquals(500, d.inside)
        val lost = stock0 - d.stockLeft()
        assertTrue("$lost of $stock0 stock recordings deleted", lost <= 20)
        assertTrue("stopped deleting after ${d.deletions} rounds", d.deletions <= 3)
        assertTrue(d.deletedInAll <= KEEP - 100 * K + 160 * K)
    }

    @Test fun heldForEverWithRoomAtTheStart() {
        val disk = fullOfStock(Mode.HELD_FOR_EVER, free = 1400 * K, capacity = SMALL)
        val stock0 = disk.stock.list()!!.size
        val d = Drive(disk)
        d.minutes(3000)
        // it writes while there really is room (1400 down to 300), then goes inside; what it deleted is what it wrote
        assertTrue("${d.onDisk} files on the disk", d.onDisk in 10..12)
        assertEquals(3000 - d.onDisk, d.inside)
        assertTrue("${stock0 - d.stockLeft()} stock recordings deleted", stock0 - d.stockLeft() <= 20)
        assertTrue(disk.trueFree() >= 200 * K)
    }

    @Test fun aDiskThatAlwaysSaysNothingIsFree() {
        val disk = fullOfStock(Mode.NORMAL, free = 1000 * K, capacity = SMALL)
        val stock0 = disk.stock.list()!!.size
        val said = ArrayList<String>()
        val turn = Turnover(usable = { 0L }, letGo = {}, log = { said.add(it) }).also { it.maxRound = ROUND }
        repeat(5000) { assertFalse(turn.makeRoom(disk.ours, KEEP, STILL_OK, 0L, true, disk.stock, true, null, 0L)) }
        val lost = stock0 - disk.stock.list()!!.size
        assertTrue("$lost of $stock0 deleted on a disk that reports nothing", lost <= 21)
    }

    @Test fun aDiskThatReleasesLate() {
        val disk = fullOfStock(Mode.LATE, free = 1000 * K, capacity = SMALL)
        val d = Drive(disk)
        d.slack = 1400 * K          // what is on its way back at any moment
        d.minutes(2500)
        assertTrue("${d.inside} recordings went inside the stereo", d.inside <= 5)
        val free = disk.trueFree()
        assertTrue("free room ${free / K}", free >= STILL_OK && free <= KEEP + 1500 * K)
    }

    @Test fun aDiskWhoseFreeRoomWobbles() {
        val disk = fullOfStock(Mode.JITTER, free = 1000 * K, capacity = SMALL)
        val d = Drive(disk)
        d.minutes(2500)
        assertEquals(2500, d.onDisk)
        val free = disk.trueFree()
        assertTrue("free room ${free / K}", free >= KEEP - 200 * K && free <= KEEP + 200 * K)
    }

    // ---- what must never go ----

    @Test fun starredAndKeptStay() {
        val disk = fullOfStock(Mode.NORMAL, free = 1000 * K, capacity = SMALL)
        val d = Drive(disk)
        d.starEvery = 10
        d.minutes(1200)
        val stars = disk.files().keys.count { it.contains("_star") && it.endsWith(".mp4") }
        // every starred one ever written is still there (the rule in round() would have failed otherwise): about a tenth
        assertTrue("$stars starred", stars in 80..170)
        assertEquals(2, d.stockLeft())
    }

    @Test fun theFileBeingWrittenStays() {
        val disk = Disk(Mode.NORMAL, capacity = 2000 * K)
        val day = File(disk.ours, "20261201")
        for (i in 0 until 20) { val b = File(day, "BV_20261201_08%02d00".format(i)); make(File(b.path + ".mp4"), 90 * K); make(File(b.path + ".csv"), K); make(File(b.path + ".can"), K) }
        val d = Drive(disk)
        d.current = "BV_20261201_080000"      // the oldest of all is the one being written
        d.round()
        assertTrue(File(day, "BV_20261201_080000.mp4").isFile && File(day, "BV_20261201_080000.csv").isFile)
        assertFalse(File(day, "BV_20261201_080100.mp4").exists())
        assertFalse(File(day, "BV_20261201_080100.can").exists())
    }

    @Test fun whenAllIsStarredNothingGoes() {
        val disk = Disk(Mode.NORMAL, capacity = 2000 * K)
        for (i in 0 until 21) make(File(disk.ours, "20261201/BV_20261201_08%02d00_star.mp4".format(i)), 90 * K)
        disk.stockFile(1, LocalDateTime.of(2025, 1, 1, 1, 1, 1), 60 * K, impact = true)
        val before = disk.files()
        val d = Drive(disk)
        repeat(200) { assertFalse(d.round()) }        // 50 free: below what recording there needs
        assertEquals(before, disk.files())
    }

    @Test fun stockFilesOnlyWhenToldSo() {
        // "Always on" is off: the stock app looks after its own files, ours make room among themselves
        val disk = fullOfStock(Mode.NORMAL, free = 100 * K, capacity = SMALL)
        val stock0 = disk.stock.list()!!.size
        val d = Drive(disk, stockToo = false)
        d.minutes(300)
        assertEquals(stock0, disk.stock.list()!!.size)
        assertEquals("no room, and none may be made", 0, d.onDisk)
        // with room for a few of ours, they turn over among themselves
        val disk2 = fullOfStock(Mode.NORMAL, free = 1000 * K, capacity = SMALL)
        val stock2 = disk2.stock.list()!!.size
        val d2 = Drive(disk2, stockToo = false)
        d2.minutes(600)
        assertEquals(stock2, disk2.stock.list()!!.size)
        assertEquals(600, d2.onDisk)
        assertTrue(disk2.trueFree() >= STILL_OK - 100 * K)
    }

    @Test fun otherPeoplesFilesStay() {
        val disk = Disk(Mode.NORMAL, capacity = 3000 * K)
        val odd = listOf(
            File(disk.ours, "notes.txt"), File(disk.ours, "holiday.mp4"), File(disk.ours, "20261201/holiday.mp4"),
            File(disk.ours, "20261201/BV_20261201_070000.txt"), File(disk.ours, "20261201/BV_20261201_070000.jpg"),
            File(disk.ours, "personal/BV_20200101_000000.mp4"), File(disk.ours, "20261201/deeper/BV_20200101_000000.mp4"),
            File(disk.ours, "BV_20200101_000000.mp4.part"),
            File(disk.stock, "IMG_20200101_000000.jpg"), File(disk.stock, "N_family.mp4"), File(disk.stock, "N0000001_20200101_000000_3min.ts.bak"),
            File(disk.stock, "trip/N0000001_20200101_000000_3min.ts"), File(disk.stock, "N0000001.ts"),
            File(disk.top, "Music/song.mp3"), File(disk.top, "BV_20200101_000000.mp4"), File(disk.top, "DCIM/BV_20200101_000000.mp4"))
        for (f in odd) make(f, 30 * K)
        for (i in 0 until 10) disk.stockFile(i, LocalDateTime.of(2026, 11, 1, 8, i, 0), 80 * K)
        val d = Drive(disk)
        d.minutes(400)
        for (f in odd) assertTrue("$f is gone", f.isFile)
        assertEquals(400, d.onDisk)
        assertEquals(1, d.stockLeft())           // the odd "N0000001.ts" above stays, the ten real ones went
    }

    @Test fun emptyDaysGoFullOnesStay() {
        val disk = Disk(Mode.NORMAL, capacity = 2000 * K)
        make(File(disk.ours, "20261101/BV_20261101_080000.mp4"), 90 * K)
        make(File(disk.ours, "20261102/BV_20261102_080000.mp4"), 90 * K); make(File(disk.ours, "20261102/BV_20261102_090000_star.mp4"), 90 * K)
        make(File(disk.ours, "20261103/BV_20261103_080000.mp4"), 90 * K); make(File(disk.ours, "20261103/photo.jpg"), K)
        val d = Drive(disk)
        d.minutes(100)
        assertFalse(File(disk.ours, "20261101").exists())
        assertTrue(File(disk.ours, "20261102/BV_20261102_090000_star.mp4").isFile)
        assertFalse(File(disk.ours, "20261102/BV_20261102_080000.mp4").exists())
        assertTrue(File(disk.ours, "20261103/photo.jpg").isFile)
        assertTrue(disk.ours.isDirectory)
    }

    @Test fun aLimitOfOurOwn() {
        val disk = Disk(Mode.NORMAL)
        val d = Drive(disk, limit = 5000 * K)
        d.minutes(800)
        assertEquals(800, d.onDisk)
        val total = disk.files().filterKeys { it.endsWith(".mp4") }.values.sum()
        assertTrue("${total / K} of our own", total <= 5000 * K + 90 * K && total >= 4700 * K)
    }

    @Test fun aLimitOnADiskThatHoldsOn() {
        val disk = Disk(Mode.HELD_FOR_EVER, capacity = 20_000 * K)
        val d = Drive(disk, limit = 3000 * K)
        d.minutes(2000)
        val total = disk.files().filterKeys { it.endsWith(".mp4") }.values.sum()
        assertTrue("${total / K} of our own", total <= 3000 * K + 90 * K)
        // it wrote until the room really ran out, and then stopped writing there; nothing was lost beyond the limit's due
        assertTrue(d.inside > 1500)
        assertTrue(disk.trueFree() >= 200 * K)
    }

    @Test fun noFolderNoRoom() {
        val top = File("build/turnover-test/none_" + System.nanoTime()).also { tops.add(it) }
        val blocked = File(top, "a-file"); make(blocked, K)
        val turn = Turnover(usable = { 0L }, letGo = {})
        assertFalse(turn.makeRoom(File(blocked, "Birdview"), KEEP, STILL_OK, 0L, true, null, true, null, 0L))
    }

    // ---- the stereo's own storage ----

    @Test fun insideTheStereo() {
        val top = File("build/turnover-test/inside_" + System.nanoTime()).also { it.mkdirs(); tops.add(it) }
        val root = File(top, "rec")
        val capacity = 12_000 * K
        fun free() = capacity - top.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val turn = Turnover(usable = { free() }, letGo = {})
        make(File(root, "20261201/BV_20250101_000000.mp4"), 50 * K)       // a folder inside is not this storage's business
        make(File(root, "BV_20250101_000000_star.mp4"), 50 * K)
        var t = LocalDateTime.of(2026, 12, 1, 8, 0, 0)
        repeat(1500) {
            val before = root.list()!!.size
            assertTrue(turn.makeRoom(root, 2048 * K, STILL_OK, 8192 * K, false, null, false, null, 0L))
            assertTrue(before - root.list()!!.size <= 3 * 3)
            t = t.plusMinutes(1)
            val b = File(root, "BV_" + stampOf.format(t))
            make(File(b.path + ".mp4"), 90 * K); make(File(b.path + ".csv"), K); make(File(b.path + ".can"), K)
            val own = root.listFiles()!!.filter { it.name.endsWith(".mp4") }.sumOf { it.length() }
            assertTrue("${own / K} inside", own <= 8192 * K + 90 * K)
        }
        assertTrue(File(root, "20261201/BV_20250101_000000.mp4").isFile)
        assertTrue(File(root, "BV_20250101_000000_star.mp4").isFile)
        assertTrue(free() >= 2048 * K - 200 * K)
        assertEquals(0L, turn.owed)
    }

    // ---- anything at all ----

    @Test fun anythingAtAll() {
        // forty lives of a disk: sizes, stars, the stock app's share, and a disk that changes its behaviour on the way
        var rounds = 0
        for (seed in 1L..40L) {
            val rnd = Random(seed)
            val modes = Mode.values()
            val disk = Disk(modes[rnd.nextInt(modes.size)], capacity = (6000 + rnd.nextInt(6000)) * K, seed = seed)
            disk.lateBy = 1 + rnd.nextInt(8)
            disk.ours.mkdirs()
            var t = LocalDateTime.of(2026, 11, 1, 6, 0, 0)
            var room = disk.capacity - rnd.nextInt(2500) * K
            var n = 1
            while (room > 200 * K) { val size = (40 + rnd.nextInt(120)) * K; disk.stockFile(n++, t, size, impact = rnd.nextInt(40) == 0); t = t.plusMinutes(3); room -= size }
            val d = Drive(disk, stockToo = rnd.nextInt(4) != 0, seed = seed)
            d.fileSize = { (30 + d.rnd.nextInt(150)) * K }
            d.starEvery = if (rnd.nextBoolean()) 0 else 5 + rnd.nextInt(30)
            d.stepMinutes = 1L + rnd.nextInt(30)
            // what a late or wobbling disk can be out by at any moment
            d.slack = 300 * K + 2 * disk.jitter + disk.lateBy * 200 * K
            val changes = rnd.nextInt(3)
            repeat(300) { i ->
                // a disk that held on may start to behave; one that behaved is not made to hold on in mid-life here,
                // as the accounts of "never more than was written" would then need the held room added
                if (changes > 0 && i == 150 && disk.mode == Mode.LATE) disk.mode = Mode.NORMAL
                d.minute(); rounds++
            }
        }
        assertEquals(12_000, rounds)
    }
}
