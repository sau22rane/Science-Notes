package com.notedrop.app.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class VaultPathsTest {
    @Test fun bookNotesGoNextToTheBook() {
        assertEquals("QC/lec2/slides — notes.pdf", relBookNotes("QC/lec2/slides.pdf", "slides — notes"))
        assertEquals("QM/Books/Decoherence — notes.pdf", relBookNotes("QM/Books/Decoherence.pdf", "Decoherence — notes"))
        // A book at the top of the vault keeps its notes at the top too.
        assertEquals("Foot-atomic-physics — notes.pdf", relBookNotes("Foot-atomic-physics.pdf", "Foot-atomic-physics — notes"))
        // A title can't make a path of its own.
        assertEquals("QC/a_b: c — notes.pdf".replace(":", "_"), relBookNotes("QC/x.pdf", "a/b: c — notes"))
    }
}
