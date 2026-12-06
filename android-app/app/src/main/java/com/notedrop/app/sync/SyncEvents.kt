package com.notedrop.app.sync

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** Short status messages ("Saved", "Sent to Mac") shown in a small pill at the bottom of the screen. */
object SyncEvents {
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages
    fun post(msg: String) { _messages.tryEmit(msg) }
}
