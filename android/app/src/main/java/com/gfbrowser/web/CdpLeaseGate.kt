package com.gfbrowser.web

import java.io.Closeable
import java.io.IOException

/**
 * Revocable generation for one internal CDP operation. A socket is registered
 * before connecting so a concurrent revocation can close even an in-progress
 * connection. A message already in flight may still have taken effect.
 */
internal class CdpLeaseGate {
    private val lock = Any()
    private var generation = 0L
    private val open = mutableSetOf<Closeable>()

    fun lease(): Long = synchronized(lock) { generation }

    fun check(lease: Long) = synchronized(lock) {
        if (generation != lease) throw IOException("CDP operation revoked")
    }

    fun track(lease: Long, resource: Closeable) = synchronized(lock) {
        if (generation != lease) throw IOException("CDP operation revoked")
        open.add(resource)
        Unit
    }

    fun release(resource: Closeable) {
        synchronized(lock) { open.remove(resource) }
        runCatching { resource.close() }
    }

    /** Invalidates this lease and closes all sockets without holding the lock during I/O. */
    fun revoke(onlyIfCurrent: Long? = null): Boolean {
        val resources = synchronized(lock) {
            if (onlyIfCurrent != null && onlyIfCurrent != generation) return false
            generation++
            open.toList().also { open.clear() }
        }
        resources.forEach { runCatching { it.close() } }
        return true
    }
}
