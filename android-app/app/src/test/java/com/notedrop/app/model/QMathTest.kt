package com.notedrop.app.model

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sqrt

class QMathTest {
    private fun near(a: Double, b: Double, eps: Double = 1e-6) = assertEquals(b, a, eps)

    @Test fun blochOfBasisStates() {
        QMath.bloch("|0⟩").let { near(it.first, 0.0) }
        QMath.bloch("|1>").let { near(it.first, PI) }
        QMath.bloch("|+⟩").let { near(it.first, PI / 2); near(it.second, 0.0) }
        QMath.bloch("|−⟩").let { near(it.first, PI / 2); near(it.second, PI) }
    }

    @Test fun blochOfComplexState() {
        val (th, ph) = QMath.bloch("(|0⟩+i|1⟩)/√2")
        near(th, PI / 2); near(ph, PI / 2)
        val (t2, p2) = QMath.bloch("cos(π/8)|0⟩ + e^(iπ/4) sin(π/8)|1⟩")
        near(t2, PI / 4); near(p2, PI / 4)
    }

    @Test fun blochFromAngles() {
        val (th, ph) = QMath.bloch("θ = π/3, φ = π/4")
        near(th, PI / 3); near(ph, PI / 4)
    }

    @Test fun globalPhaseAndNormalisationDontMatter() {
        val (th, ph) = QMath.bloch("2i(|0⟩ - |1⟩)")
        near(th, PI / 2); near(ph, PI)
    }

    @Test fun bellProbabilities() {
        val p = QMath.probabilities("(|00⟩+|11⟩)/sqrt2")
        assertEquals(listOf("|00⟩", "|01⟩", "|10⟩", "|11⟩"), p.map { it.first })
        near(p[0].second, 0.5); near(p[1].second, 0.0); near(p[3].second, 0.5)
    }

    @Test fun tensorProductOfKets() {
        val p = QMath.probabilities("|+⟩|0⟩")
        near(p.first { it.first == "|00⟩" }.second, 0.5); near(p.first { it.first == "|10⟩" }.second, 0.5)
        near(p.first { it.first == "|01⟩" }.second, 0.0)
    }

    @Test fun countsAreNormalised() {
        val p = QMath.probabilities("00: 500, 11: 500")
        assertEquals(listOf("|00⟩", "|11⟩"), p.map { it.first }); near(p[0].second, 0.5)
    }

    @Test fun realFunctionsForPlots() {
        val f = QMath.parse("sin(x/2)^2")
        near(f.real(mapOf("x" to PI)), 1.0)
        near(QMath.parse("e^(-x)").real(mapOf("x" to 1.0)), 1 / Math.E)
        near(QMath.parse("2x+1").real(mapOf("x" to 3.0)), 7.0)
        assertTrue(QMath.parse("sqrt(x)").real(mapOf("x" to -1.0)).isNaN())
    }

    @Test fun complexNumbers() {
        val z = QMath.complexPoint("e^(iπ/4)/√2")
        near(z.re, 0.5); near(z.im, 0.5)
        near(QMath.complexPoint("(1+i)(1-i)").re, 2.0)
    }

    @Test fun errorsAreReadable() {
        val e = runCatching { QMath.bloch("|0⟩ + 1") }.exceptionOrNull()
        assertTrue(e is QMath.Error)
        assertTrue(runCatching { QMath.bloch("(|00⟩+|11⟩)/√2") }.exceptionOrNull() is QMath.Error)
        assertTrue(runCatching { QMath.eval("|2⟩") }.exceptionOrNull() is QMath.Error)
    }

    @Test fun cardScheduling() {
        val now = 1_000_000_000L
        val c = Card(1, "p", listOf(0f, 0f, 1f, 1f), emptyList(), due = now)
        val good = c.reviewed(Rating.GOOD, now)
        assertEquals(1, good.reps); assertEquals(now + 24 * 3600_000L, good.due)
        val good2 = good.reviewed(Rating.GOOD, now)
        assertEquals(3f, good2.interval)
        val again = good2.reviewed(Rating.AGAIN, now)
        assertEquals(0, again.reps); assertTrue(again.due - now <= 10 * 60_000L); assertTrue(again.ease < good2.ease)
        assertTrue(good2.reviewed(Rating.EASY, now).due > good2.reviewed(Rating.GOOD, now).due)
        assertEquals(sqrt(4.0), 2.0, 0.0)
    }
}
