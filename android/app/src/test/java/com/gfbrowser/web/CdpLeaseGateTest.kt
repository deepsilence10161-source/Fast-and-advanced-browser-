package com.gfbrowser.web

import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CdpLeaseGateTest {
    private class SocketFixture : Closeable {
        val closed = AtomicBoolean(false)
        override fun close() { closed.set(true) }
    }

    @Test fun revokeClosesTrackedSocketAndPreventsReuseOfOldLease() {
        val gate = CdpLeaseGate()
        val first = gate.lease()
        val socket = SocketFixture()
        gate.track(first, socket)
        assertTrue(gate.revoke())
        assertTrue(socket.closed.get())
        assertTrue(runCatching { gate.check(first) }.exceptionOrNull() is IOException)
        assertTrue(runCatching { gate.track(first, SocketFixture()) }.exceptionOrNull() is IOException)
        val next = gate.lease()
        gate.check(next)
        assertFalse(gate.revoke(onlyIfCurrent = first))
        gate.check(next)
    }

    @Test fun asynchronousRevocationInvalidatesBeforePotentiallyBlockingClose() {
        val gate = CdpLeaseGate()
        val lease = gate.lease()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        gate.track(lease, Closeable {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            closed.countDown()
        })
        try {
            assertTrue(gate.revokeAsync(lease))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(1L, closed.count)
            assertTrue(runCatching { gate.check(lease) }.exceptionOrNull() is IOException)
            assertFalse(gate.revokeAsync(lease))
        } finally { release.countDown() }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
    }

    @Test fun aLateConnectionCannotRegisterAfterRevocationEvenIfOptedInAgain() {
        val gate = CdpLeaseGate()
        val oldLease = gate.lease()
        val ready = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val rejected = AtomicBoolean(false)
        val worker = Thread {
            ready.countDown()
            assertTrue(resume.await(5, TimeUnit.SECONDS))
            rejected.set(runCatching { gate.track(oldLease, SocketFixture()) }.exceptionOrNull() is IOException)
        }
        worker.start()
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        gate.revoke()
        val newLease = gate.lease() // a subsequent explicit opt-in uses a different generation
        resume.countDown()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertTrue(rejected.get())
        gate.check(newLease)
    }
}
