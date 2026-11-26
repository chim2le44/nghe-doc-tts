package com.local.ttsreader.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppLoggerTest {

    @Before
    fun setUp() {
        AppLogger.clear()
    }

    @Test
    fun ringBuffer_capsAtMaxEntries_preservesOrder_andClearsCleanly() {
        for (i in 1..520) {
            AppLogger.i("TestTag", "msg-$i")
        }

        val entries = AppLogger.logs.value
        assertEquals(AppLogger.MAX_ENTRIES, entries.size)
        assertEquals("msg-21", entries.first().message)
        assertEquals("msg-520", entries.last().message)

        AppLogger.e("ErrTag", "boom", IllegalStateException("bad state"))
        val exported = AppLogger.formatForExport()
        assertTrue(exported.contains("[E/ErrTag] boom: bad state"))
        assertTrue(exported.contains("[I/TestTag] msg-520"))

        AppLogger.clear()
        assertTrue(AppLogger.logs.value.isEmpty())
        assertEquals("", AppLogger.formatForExport())
    }
}
