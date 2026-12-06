package com.notedrop.app.sync

import com.notedrop.app.model.BookPin
import com.notedrop.app.model.Ink
import com.notedrop.app.model.PinRef
import com.notedrop.app.model.Stroke
import org.junit.Assert.*
import org.junit.Test

class MacProtocolTest {
    @Test fun proofMatchesAKnownHmac() {
        // HMAC-SHA256(key = "key", "The quick brown fox jumps over the lazy dog"), a published test value.
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8",
            MacProtocol.proof("key".toByteArray(), "The quick brown fox jumps over the lazy dog"))
        val k = ByteArray(32) { it.toByte() }
        assertTrue(MacProtocol.checkProof(k, "abc", MacProtocol.proof(k, "abc").uppercase()))
        assertFalse(MacProtocol.checkProof(k, "abc", MacProtocol.proof(k, "abd")))
        assertArrayEquals(k, MacProtocol.unhex(MacProtocol.hex(k)))
    }

    @Test fun strokesAndPinsForTheMac() {
        val s = Stroke(1L, Ink.HIGHLIGHTER, 0x55FFD54F, 24f, floatArrayOf(100.04f, 200.06f, 0.5f, 300f, 200f, 0.5f))
        val ink = MacProtocol.inkMessage(mapOf(3 to listOf(s))).toString()
        assertTrue(ink, ink.contains("\"t\":\"ink\"") && ink.contains("\"h\":true") && ink.contains("[100.0,200.1,300.0,200.0]"))
        val pins = MacProtocol.pinsMessage(mapOf(
            4 to listOf(PinRef(0, "a", BookPin(1, "b", 4, 0f, 10f, listOf(0.1f, 0.2f, 0.9f, 0.3f))), PinRef(1, "c", BookPin(2, "b", 4, 0f, 10f))),
        )).toString()
        assertTrue(pins, pins.contains("\"badges\":{\"4\":2}") && pins.contains("\"rects\":{\"4\":[[0.1,0.2,0.9,0.3]]}"))
    }

    @Test fun pathsGiveTitleAndCourse() {
        assertEquals("Foot-atomic-physics", MacProtocol.titleOf("Foot-atomic-physics.pdf"))
        assertEquals("Decoherence", MacProtocol.titleOf("QM/Decoherence.PDF"))
        assertEquals("QM", MacProtocol.courseOf("QM/lec1/slides.pdf", listOf("QC", "QM")))
        assertEquals("", MacProtocol.courseOf("Foot-atomic-physics.pdf", listOf("QM")))
        assertEquals("", MacProtocol.courseOf("Other/x.pdf", listOf("QM")))
    }

    @Test fun highlightsFromTheMac() {
        val o = kotlinx.serialization.json.Json.parseToJsonElement("""{"h":true,"c":-11152049,"w":18.5,"p":[100,200,400,200]}""") as kotlinx.serialization.json.JsonObject
        val s = MacProtocol.parseStroke(o)!!
        assertEquals(Ink.HIGHLIGHTER, s.ink); assertEquals(-11152049, s.color); assertEquals(18.5f, s.width)
        assertEquals(2, s.pointCount); assertEquals(400f, s.points[3]); assertEquals(200f, s.points[4])
        val bad = kotlinx.serialization.json.Json.parseToJsonElement("""{"p":[1,2,3]}""") as kotlinx.serialization.json.JsonObject
        assertNull(MacProtocol.parseStroke(bad))
        assertTrue(MacProtocol.stroke(s).toString().contains("\"id\":\"${s.id}\""))
    }
}
