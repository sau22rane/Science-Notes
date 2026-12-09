package com.notedrop.app.latex

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * A running log of handwriting conversion kept in the app's own storage (files/hwlog/<date>.txt), for
 * reviewing later how reading and typing went: what each reader read, what was typed or left as ink,
 * how words were split while writing, and every correction (struck out, erased, scribbled away).
 * Also goes to logcat. A day's file stops growing at 8 MB; files older than 60 days are deleted.
 */
object HwLog {
    @Volatile private var dir: File? = null
    private val io = Executors.newSingleThreadExecutor()
    private val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(ctx: Context) {
        if (dir != null) return
        val d = File(ctx.applicationContext.filesDir, "hwlog").apply { mkdirs() }
        dir = d
        io.execute {
            val cutoff = System.currentTimeMillis() - 60L * 24 * 3600 * 1000
            d.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        }
    }

    fun i(tag: String, msg: String) {
        runCatching { Log.i(tag, msg) } // (not available in unit tests)
        val d = dir ?: return
        val now = Date()
        io.execute {
            runCatching {
                val f = File(d, day.format(now) + ".txt")
                if (f.length() < 8_000_000) f.appendText("${time.format(now)} $tag ${msg.replace('\n', ' ')}\n")
            }
        }
    }
}
