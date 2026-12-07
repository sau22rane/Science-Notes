package com.notedrop.app.latex

import com.notedrop.app.model.Ink
import com.notedrop.app.model.Stroke
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test

/** Two close handwritten lines (a saved selection from the Tab) must come out as two rows. */
class HwLinesTest {
    @Test fun twoCloseLines() {
        val f = java.io.File(System.getProperty("hwPair") ?: "/private/tmp/claude-501/s/581616015959/scratchpad/pair.json")
        if (!f.exists()) return
        val strokes = Json.parseToJsonElement(f.readText()).jsonObject["strokes"]!!.jsonArray.mapIndexed { i, s ->
            Stroke(i.toLong(), Ink.PEN, 0, 2.5f, s.jsonObject["p"]!!.jsonArray.map { it.jsonPrimitive.float }.toFloatArray())
        }
        val rows = HwLines.split(strokes)
        rows.forEachIndexed { r, row -> println("row $r: " + row.joinToString { "x=${it.x0.toInt()}..${it.x1.toInt()} y=${it.y0.toInt()}..${it.y1.toInt()} n=${it.strokes.size}" }) }
        assertEquals(2, rows.size)
    }
}
