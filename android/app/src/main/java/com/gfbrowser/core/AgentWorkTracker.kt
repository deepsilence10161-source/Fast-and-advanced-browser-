package com.gfbrowser.core

/** Tracks overlapping authenticated commands and signals idle/active transitions. */
class AgentWorkTracker {
    private val lock = Any()
    private var inFlight = 0
    private var listener: ((Boolean) -> Unit)? = null

    fun attach(observer: (Boolean) -> Unit) = synchronized(lock) {
        listener = observer
        runCatching { observer(inFlight > 0) }
        Unit
    }

    fun detach(observer: (Boolean) -> Unit) = synchronized(lock) {
        if (listener === observer) listener = null
        Unit
    }

    fun begin() = synchronized(lock) {
        inFlight += 1
        if (inFlight == 1) runCatching { listener?.invoke(true) }
        Unit
    }

    fun end() = synchronized(lock) {
        check(inFlight > 0) { "Unbalanced agent work tracking" }
        inFlight -= 1
        if (inFlight == 0) runCatching { listener?.invoke(false) }
        Unit
    }
}
