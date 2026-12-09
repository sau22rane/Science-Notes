package com.notedrop.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedNotesTest {
    private fun book(id: String, created: Long, notes: String, earlier: List<String> = emptyList()) =
        Book(id, id, created = created, pageCount = 10, notesId = notes, earlierNotes = earlier)

    @Test fun oneBook() {
        assertEquals("a", BookStore.homeOf(listOf(book("a", 1, "n")), "n")?.id)
        assertNull(BookStore.homeOf(listOf(book("a", 1, "n")), "other"))
    }

    @Test fun sharedNotebookStaysWithTheBookItWasMadeFor() {
        // b (older) was moved into a's notebook: the notebook still belongs with a.
        val books = listOf(book("a", 5, "n"), book("b", 1, "n", earlier = listOf("old")))
        assertEquals("a", BookStore.homeOf(books, "n")?.id)
        // b's old notebook still belongs with b.
        assertEquals("b", BookStore.homeOf(books, "old")?.id)
    }

    @Test fun twoBooksAddedToOneNotebookOldestWins() {
        assertEquals("a", BookStore.homeOf(listOf(book("c", 9, "n"), book("a", 2, "n")), "n")?.id)
    }
}
