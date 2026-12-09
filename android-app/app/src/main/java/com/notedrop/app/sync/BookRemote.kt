package com.notedrop.app.sync

import com.notedrop.app.model.Book
import com.notedrop.app.model.PinRef
import com.notedrop.app.model.Stroke
import java.io.Closeable

/**
 * A book shown somewhere else while its notes stay on the tablet: in a laptop's browser
 * ([BookShare]) or in the Science Notes Mac app ([MacSession]). The notes screen treats both alike.
 */
interface BookRemote : Closeable {
    interface Listener {
        /** The other screen turned to [page]. */
        fun onPage(page: Int)
        /** The notes badge on [page] was clicked there. */
        fun onOpen(page: Int)
        /** It ended without the tablet asking ([reason] is shown). */
        fun onStopped(reason: String)
        /** A passage was chosen there for a note ([rect]: left, top, right, bottom as page fractions). */
        fun onPassage(page: Int, rect: List<Float>) {}
        /** Highlights made there, to keep with the book's ink. */
        fun onAddInk(page: Int, strokes: List<Stroke>) {}
        /** A highlight removed there. */
        fun onRemoveInk(page: Int, id: Long) {}
    }

    val book: Book
    var listener: Listener?
    /** The address to open in a browser (null for the Mac app). */
    val url: String?
    /** Whether the other side is in touch now. */
    val connected: Boolean
    /** Where the book is, for the screen ("your laptop's browser", "Sau's MacBook"). */
    val where: String
    /** The page the other side opened the book at (or -1). */
    val startPage: Int get() = -1

    fun update(ink: Map<Int, List<Stroke>>, pins: Map<Int, List<PinRef>>)
    fun updatePins(pins: Map<Int, List<PinRef>>)
    /** Sends the other side to page [p]. */
    fun show(p: Int)
}
