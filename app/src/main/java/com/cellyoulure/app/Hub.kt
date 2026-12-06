package com.cellyoulure.app

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/** Tiny in-process event bus so the setup screen and the widget refresh when state changes. */
object Hub {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var service: LinkService? = null

    fun listen(l: () -> Unit) { listeners.add(l) }
    fun unlisten(l: () -> Unit) { listeners.remove(l) }

    fun changed() {
        main.post { listeners.forEach { runCatching { it() } } }
    }
}
