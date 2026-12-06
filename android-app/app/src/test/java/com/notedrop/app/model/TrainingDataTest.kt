package com.notedrop.app.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class TrainingDataTest {
    @Test fun aPairKeepsInkClaudesAnswerAndYourCorrection() {
        val pen = Stroke(1L, Ink.PEN, 0, 2.5f, floatArrayOf(10.04f, 20f, 0.514f, 30f, 40.06f, 0.5f))
        val hl = Stroke(2L, Ink.HIGHLIGHTER, 0, 24f, floatArrayOf(0f, 0f, 1f, 5f, 5f, 1f))
        val o = Json.parseToJsonElement(TrainingData.json(7L, "n1", 2, false, 300, 100, listOf(pen, hl),
            "\\ket{\\psi}", "\\ket{\\phi}", "claude-opus-5-5", 1000L)).jsonObject
        assertEquals("selection", o["scope"]!!.jsonPrimitive.content)
        assertEquals(true, o["corrected"]!!.jsonPrimitive.boolean)
        assertEquals("\\ket{\\phi}", o["latex"]!!.jsonPrimitive.content)
        assertEquals("pair-7.png", o["image"]!!.jsonObject["file"]!!.jsonPrimitive.content)
        val strokes = o["strokes"]!!.jsonArray
        assertEquals(1, strokes.size) // highlighter left out
        assertEquals("[10.0,20.0,0.51,30.0,40.1,0.5]", strokes[0].jsonObject["p"].toString())
    }
}
