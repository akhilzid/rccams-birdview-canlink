package com.rcc.birdview

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Data sets taken in from a staging folder, checked, and the last good one kept (PackStore). */
class PackStoreTest {
    private val base = File.createTempFile("packstore", "").apply { delete(); mkdirs() }
    private val root = File(base, "store"); private val staging = File(base, "in")
    @After fun tidy() { base.deleteRecursively() }

    /** A set in the staging folder: the files' contents by name; `leaveOut` are listed but not put there. */
    private fun stage(files: Map<String, String>, format: Int = 1, leaveOut: Set<String> = emptySet(), ready: Boolean = true): String {
        staging.mkdirs()
        val list = StringBuilder("format $format\ngenerator test\ncar_model a-car\ncalibration c1.json\n")
        for ((n, c) in files) {
            if (n !in leaveOut) File(staging, n).writeText(c)
            list.append("file ${PackStore.sha256(c.toByteArray())} ${c.toByteArray().size} ${if (n.startsWith("car")) "model" else "calibration"} $n\n")
        }
        File(staging, PackStore.LIST).writeText(list.toString())
        if (ready) File(staging, PackStore.READY).writeText("")
        return PackStore.parse(list.toString())!!.id
    }

    @Test fun aStagedSet_isTakenIn_andTheStagingFolderEmptied() {
        val store = PackStore(root)
        assertNull("nothing in use at first", store.current())
        val id = stage(mapOf("pack.json" to "{}", "bird_map.f32" to "tables", "car_v.f32" to "model"))
        val said = store.takeIn(staging)!!
        assertTrue(said, said.startsWith("data set $id taken in: 3 files"))
        val dir = store.current()!!
        assertEquals(id, dir.name); assertEquals("tables", File(dir, "bird_map.f32").readText())
        assertEquals("the staging folder is emptied (and kept: it is the app's own)", 0, staging.list()!!.size)
        assertNull("nothing waits any more", store.takeIn(staging))
    }

    @Test fun notReady_isLeftAlone() {
        stage(mapOf("pack.json" to "{}"), ready = false)
        assertNull(PackStore(root).takeIn(staging))
        assertTrue(File(staging, "pack.json").isFile)
    }

    @Test fun aFileNotAsListed_refusesTheSet_andTheOneInUseStays() {
        val store = PackStore(root)
        val first = stage(mapOf("pack.json" to "{}", "bird_map.f32" to "good")); store.takeIn(staging)
        stage(mapOf("pack.json" to "{}", "bird_map.f32" to "new tables"))
        File(staging, "bird_map.f32").writeText("damaged on the way")
        val said = store.takeIn(staging)!!
        assertTrue(said, said.contains("refused") && said.contains("bird_map.f32"))
        assertEquals(first, store.current()!!.name)
        assertTrue("the reason is left in the staging folder", File(staging, PackStore.REFUSED).readText().contains("bird_map.f32"))
        assertNull("and it is not tried again", store.takeIn(staging))
        assertEquals("nothing half-made is left", listOf("current", first).sorted(), root.list()!!.sorted())
    }

    @Test fun onlyChangedFilesNeedSending_theRestComesFromTheSetInUse() {
        val store = PackStore(root)
        val first = stage(mapOf("pack.json" to "{}", "bird_map.f32" to "tables one", "car_v.f32" to "the model")); store.takeIn(staging)
        val second = stage(mapOf("pack.json" to "{}", "bird_map.f32" to "tables two", "car_v.f32" to "the model"), leaveOut = setOf("car_v.f32", "pack.json"))
        val said = store.takeIn(staging)!!
        assertTrue(said, said.contains("2 of them taken from the set before"))
        val dir = store.current()!!
        assertEquals(second, dir.name); assertEquals("the model", File(dir, "car_v.f32").readText()); assertEquals("tables two", File(dir, "bird_map.f32").readText())
        assertTrue("the set before is kept", File(root, first).isDirectory)
        // a file that is in neither: refused
        stage(mapOf("pack.json" to "{}", "other.f32" to "x"), leaveOut = setOf("other.f32"))
        assertTrue(store.takeIn(staging)!!.contains("refused"))
        assertEquals(second, store.current()!!.name)
    }

    @Test fun aBrokenSetInUse_fallsBackToTheOneBefore_andOnlyOneOlderIsKept() {
        val store = PackStore(root)
        val a = stage(mapOf("pack.json" to "a")); store.takeIn(staging)
        val b = stage(mapOf("pack.json" to "bb")); store.takeIn(staging)
        val c = stage(mapOf("pack.json" to "ccc")); store.takeIn(staging)
        assertFalse("the oldest is gone", File(root, a).exists()); assertTrue(File(root, b).isDirectory)
        File(File(root, c), "pack.json").writeText("cc")            // the set in use loses a byte (the quick look at start goes by the lengths)
        val heard = ArrayList<String>()
        assertEquals(b, store.current { heard.add(it) }!!.name)
        assertTrue(heard.toString(), heard.any { it.contains("not whole") } && heard.any { it.contains("the one before, is used") })
    }

    @Test fun anotherFormat_andBadLists_areRefused() {
        val store = PackStore(root)
        stage(mapOf("pack.json" to "{}"), format = 2)
        assertTrue(store.takeIn(staging)!!.contains("format 2"))
        assertNull(store.current())
        assertNull("a name that leaves the folder", PackStore.parse("format 1\nfile ${"a".repeat(64)} 3 model ../x\n"))
        assertNull("no format", PackStore.parse("file ${"a".repeat(64)} 3 model x\n"))
        assertNull("no files", PackStore.parse("format 1\n"))
        assertNotNull(PackStore.parse("format 1\n# a note\nfile ${"a".repeat(64)} 3 model x\n"))
    }

    private fun builtIn(files: Map<String, String>): Pair<String, (String) -> java.io.InputStream> {
        val list = StringBuilder("format 1\ngenerator test\ncar_model a-car\ncalibration c1.json\n")
        for ((n, c) in files) list.append("file ${PackStore.sha256(c.toByteArray())} ${c.toByteArray().size} calibration $n\n")
        return list.toString() to { n: String -> files.getValue(n).byteInputStream() }
    }

    @Test fun aPackagesOwnData_becomesASetOnce_andAStagedSetStaysOverIt() {
        val store = PackStore(root)
        val (list, open) = builtIn(mapOf("pack.json" to "{}", "bird_map.f32" to "built in"))
        val id = PackStore.parse(list)!!.id
        assertTrue(store.seed(list, open)!!.contains("is now data set $id"))
        assertEquals(id, store.current()!!.name)
        assertNull("not again at the next start", store.seed(list, open))
        val staged = stage(mapOf("pack.json" to "{}", "bird_map.f32" to "newer tables")); store.takeIn(staging)
        assertEquals(staged, store.current()!!.name)
        assertNull("the same package does not put its data back over the staged set", store.seed(list, open))
        assertEquals(staged, store.current()!!.name)
        // a package with other data brings it
        val (list2, open2) = builtIn(mapOf("pack.json" to "{}", "bird_map.f32" to "built in, second"))
        assertNotNull(store.seed(list2, open2)); assertEquals(PackStore.parse(list2)!!.id, store.current()!!.name)
        // built-in data not as its list says: nothing changes
        val (list3, _) = builtIn(mapOf("pack.json" to "{}", "bird_map.f32" to "third"))
        val said = store.seed(list3) { "other".byteInputStream() }!!
        assertTrue(said, said.contains("could not be made a set")); assertEquals(PackStore.parse(list2)!!.id, store.current()!!.name)
    }
}
