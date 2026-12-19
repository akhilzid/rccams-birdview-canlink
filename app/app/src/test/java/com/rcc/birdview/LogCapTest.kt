package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The log files are kept to a size: a full one is put aside once, the one before that goes (L.append). */
class LogCapTest {
    @Test fun aFullLog_isPutAside_andANewOneBegun() {
        val dir = File.createTempFile("logcap", "").apply { delete(); mkdirs() }
        try {
            val f = File(dir, "log.txt"); val old = File(dir, "log.txt.old")
            val line = "x".repeat(999)                                   // 1000 bytes a line with its line end
            repeat(2098) { L.append(f, line) }                           // 2,098,000 bytes: just over, seen at the next line
            assertTrue("not yet put aside", !old.exists() && f.length() > L.LOG_MOST)
            L.append(f, "the first of the new one")
            assertTrue("the full one is put aside", old.exists() && old.length() > L.LOG_MOST)
            assertEquals("the first of the new one\n", f.readText())
            repeat(2098) { L.append(f, line) }; L.append(f, "again")
            assertEquals("only one is kept beside the current one", 2, dir.listFiles()!!.size)
            assertEquals("again\n", f.readText())
        } finally { dir.deleteRecursively() }
    }
}
