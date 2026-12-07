package com.notedrop.app.ui

import org.junit.Assert.*
import org.junit.Test

class PenPaletteTest {
    @Test fun gridIsGreysThenFiveShadesOfTenHues() {
        val g = PenPalette.grid
        assertEquals(6, g.size)
        assertTrue(g.all { it.size == PenPalette.COLUMNS })
        assertEquals(0xFFFFFFFF.toInt(), g[0].first())
        assertEquals(0xFF000000.toInt(), g[0].last())
        assertEquals(60, g.flatten().distinct().size)
    }

    @Test fun hsvRoundTrips() {
        for (c in listOf(0xFF1E4FD8, 0xFFD32F2F, 0xFF2E7D32, 0xFF757575, 0xFF000000).map { it.toInt() }) {
            val (h, s, v) = PenPalette.toHsv(c)
            assertEquals(PenPalette.hex(c), PenPalette.hex(PenPalette.hsv(h, s, v)))
        }
    }

    @Test fun parsesHex() {
        assertEquals(0xFF1E4FD8.toInt(), PenPalette.parseHex("#1e4fd8"))
        assertEquals(0xFFAABBCC.toInt(), PenPalette.parseHex("abc"))
        assertNull(PenPalette.parseHex("12345"))
        assertNull(PenPalette.parseHex("GG0000"))
    }

    @Test fun recentMovesToFrontWithoutDuplicatesAndIsCapped() {
        var r = emptyList<Int>()
        for (i in 1..12) r = PenPalette.pushRecent(r, PenPalette.grey(i))
        assertEquals(PenPalette.MAX_RECENT, r.size)
        r = PenPalette.pushRecent(r, PenPalette.grey(5))
        assertEquals(PenPalette.grey(5), r.first())
        assertEquals(1, r.count { it == PenPalette.grey(5) })
        assertEquals(r, PenPalette.decode(PenPalette.encode(r)))
    }
}
