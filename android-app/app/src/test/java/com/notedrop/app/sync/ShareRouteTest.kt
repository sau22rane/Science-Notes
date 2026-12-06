package com.notedrop.app.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class ShareRouteTest {
    private fun p(line: String) = ShareRoute.parse(line, "ab3cd9")

    @Test fun routesNeedTheToken() {
        assertEquals(ShareRoute.Viewer, p("GET /ab3cd9/ HTTP/1.1"))
        assertEquals(ShareRoute.Viewer, p("GET /ab3cd9 HTTP/1.1"))
        assertEquals(ShareRoute.NotFound, p("GET / HTTP/1.1"))
        assertEquals(ShareRoute.NotFound, p("GET /zzzzzz/info HTTP/1.1"))
        assertEquals(ShareRoute.NotFound, p("GET /ab3cd9x/info HTTP/1.1"))
        assertEquals(ShareRoute.NotFound, p("POST /ab3cd9/at?p=3 HTTP/1.1"))
    }

    @Test fun pagesAndQueries() {
        assertEquals(ShareRoute.Info, p("GET /ab3cd9/info HTTP/1.1"))
        assertEquals(ShareRoute.Wait(12), p("GET /ab3cd9/wait?r=12 HTTP/1.1"))
        assertEquals(ShareRoute.At(41), p("GET /ab3cd9/at?p=41 HTTP/1.1"))
        assertEquals(ShareRoute.Open(7), p("GET /ab3cd9/open?p=7 HTTP/1.1"))
        assertEquals(ShareRoute.NotFound, p("GET /ab3cd9/at?p=x HTTP/1.1"))
        // Widths snap to steps of 200 within 400..2400.
        assertEquals(ShareRoute.Page(5, 1400), p("GET /ab3cd9/p/5?w=1234&v=2 HTTP/1.1"))
        assertEquals(ShareRoute.Page(0, 2400), p("GET /ab3cd9/p/0?w=9000 HTTP/1.1"))
        assertEquals(ShareRoute.Page(0, 400), p("GET /ab3cd9/p/0?w=10 HTTP/1.1"))
    }
}
