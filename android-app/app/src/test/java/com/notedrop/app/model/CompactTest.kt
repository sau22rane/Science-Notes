package com.notedrop.app.model

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class CompactTest {
    /** A pen stroke sampled the way the Tab does: small steps with jitter, pressure drifting. */
    private fun stroke(rnd: Random, n: Int): FloatArray {
        val p = FloatArray(n * 3)
        var x = 100f; var y = 200f; var pr = 0.4f
        for (i in 0 until n) {
            x += rnd.nextFloat() * 1.2f - 0.2f; y += rnd.nextFloat() * 0.9f - 0.45f
            pr = (pr + rnd.nextFloat() * 0.06f - 0.03f).coerceIn(0.05f, 1f)
            p[i * 3] = x; p[i * 3 + 1] = y; p[i * 3 + 2] = pr
        }
        return p
    }

    @Test fun compactingTwiceChangesNothing() {
        // Opening a note compacts its strokes; if that changed already-saved ink, every open would
        // rewrite the note and export a new PDF, and strokes would lose points each time.
        val rnd = Random(3)
        repeat(500) {
            val raw = stroke(rnd, 20 + rnd.nextInt(300))
            val once = compactPoints(raw, raw.size / 3)
            val twice = compactPoints(once, once.size / 3)
            assertArrayEquals(once, twice, 0f)
        }
    }

    @Test fun keepsEndsAndDropsCrowdedPoints() {
        val raw = floatArrayOf(0f, 0f, 0.5f, 0.1f, 0f, 0.5f, 0.2f, 0f, 0.5f, 5f, 0f, 0.5f)
        val c = compactPoints(raw, 4)
        assertEquals(2, c.size / 3)
        assertEquals(0f, c[0], 0f); assertEquals(5f, c[3], 0f)
    }
}
