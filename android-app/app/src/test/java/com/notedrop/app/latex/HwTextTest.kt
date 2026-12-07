package com.notedrop.app.latex

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class HwTextTest {
    /** Same output as tools/hw_spell.py (mu 2.5, lam 0.5, margin 1, first 1) on these lines. */
    @Test fun spellerMatchesPython() {
        HwSpeller.loadFrom(File("src/main/assets/hw/hw_spell.json").readText())
        val cases = listOf(
        "les which decays bat to \$\\ket{1}\$ by emiting aphotong Afronition of the light emited from thed toms atoms is collected \\&" to "les which decays at to \$\\ket{1}\$ by emitting photon Afronition of the light emitted from the atoms atoms is collected \\&",
        "Combined on a beam splitur \\textcircled{1} condetioned on the dectection of a photon in one of the output pats, the" to "Combined on a beam splitter \\textcircled{1} conditioned on the detection of a photon in one of the output path, the",
        "atoms are prepared in an entongled state." to "atoms are prepared in an entangled state.",
        "\\underline{Q1} Alice stants out in \$\\ket{0}\$, and the photon field is" to "\\underline{Q1} Alice state out in \$\\ket{0}\$, and the photon field is",
        "\\textcircled{4} \\underline{Narmal Mactes}:" to "\\textcircled{4} \\underline{Normal Makes}:",
        "whole chain unifarmly expands and contracts." to "whole chain uniformly expands and contracts.",
        )
        for ((inp, want) in cases) assertEquals(want, HwSpeller.correct(inp))
    }

    @Test fun texToReadableText() {
        assertEquals("|ψ⟩ = α₀|0⟩ + α₁|1⟩", TexText.toText("\$\\ket{\\psi} = \\alpha_0\\ket{0} + \\alpha_1\\ket{1}\$"))
        assertEquals("② If ρ = ρ₁⊗ρ₂ then 2ⁿ", TexText.toText("\\textcircled{2} If \$\\rho = \\rho_1\\otimes\\rho_2\$ then \$2^{n}\$"))
        assertEquals("Tr(ρ) = 1/2 (1 0; 0 1)", TexText.toText("\$Tr(\\rho) = \\frac{1}{2} \\begin{pmatrix}1&0\\\\0&1\\end{pmatrix}\$"))
        assertEquals("Def: 𝕀∈ℂ, √2, |ψ⟩⟨ψ|", TexText.toText("\\underline{Def}: \$\\mathbb{I}\\in\\mathbb{C}\$, \$\\sqrt{2}\$, \$\\ket{\\psi}\\bra{\\psi}\$"))
    }
}
