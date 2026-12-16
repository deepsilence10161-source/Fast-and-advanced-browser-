package com.gfbrowser.net

import com.gfbrowser.core.ApiError
import com.gfbrowser.web.CapturePixelBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class RelayLaneSchedulerTest {
    private fun fast(tab: String) = RelayWorkSpec(RelayLane.FAST, RelayWorkKind.ORDERED, tab)
    private fun shot(tab: String, options: String = "q75-w720-viewport") =
        RelayWorkSpec(RelayLane.SLOW, RelayWorkKind.SNAPSHOT, tab, options)
    private val global = RelayWorkSpec(RelayLane.FAST, RelayWorkKind.GLOBAL)

    @Test fun registeredPredecessorWaitIsObservedWithoutChangingFifo() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AtomicLong(1_000_000_000L)
        val scheduler = RelayLaneScheduler<Long>(scope, clock = clock::get)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val first = scheduler.submit(fast("a"), clock.get()) {
                entered.complete(Unit); release.await(); 1L
            }!!
            withTimeout(2_000) { entered.await() }
            clock.set(1_010_000_000L)
            val second = scheduler.submit(fast("a"), clock.get()) { gate ->
                val ready = gate.predecessorReadyAtNs() ?: error("missing predecessor timestamp")
                ready - gate.enqueuedAtNs
            }!!
            assertFalse(second.result.isCompleted)
            clock.set(1_040_000_000L)
            release.complete(Unit)
            assertEquals(1L, withTimeout(2_000) { first.result.await() })
            assertEquals(30_000_000L, withTimeout(2_000) { second.result.await() })
        } finally { release.complete(Unit); scheduler.close(); scope.cancel() }
    }

    @Test fun sameTabReadsAndWritesWaitForPixelsButNotEncoding() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val captureStarted = CompletableDeferred<Unit>()
        val pixelsReady = CompletableDeferred<Unit>()
        val encodeFinished = CompletableDeferred<Unit>()
        val events = Collections.synchronizedList(mutableListOf<String>())
        try {
            val capture = scheduler.submit(shot("a"), System.nanoTime()) { gate ->
                events += "capture-start"
                captureStarted.complete(Unit)
                pixelsReady.await()
                events += "pixels"
                gate.pixelsSecured()
                encodeFinished.await()
                events += "encoded"
                "jpeg"
            }!!
            withTimeout(2_000) { captureStarted.await() }
            val read = scheduler.submit(fast("a"), System.nanoTime()) { events += "read"; "read" }!!
            val write = scheduler.submit(fast("a"), System.nanoTime()) { events += "write"; "write" }!!
            val health = scheduler.submit(global, System.nanoTime()) { "health" }!!
            assertEquals("health", withTimeout(2_000) { health.result.await() })
            delay(50)
            assertFalse(read.result.isCompleted)
            assertFalse(write.result.isCompleted)
            pixelsReady.complete(Unit)
            assertEquals("read", withTimeout(2_000) { read.result.await() })
            assertEquals("write", withTimeout(2_000) { write.result.await() })
            assertFalse("Encoding must not hold the tab barrier", capture.result.isCompleted)
            encodeFinished.complete(Unit)
            assertEquals("jpeg", withTimeout(2_000) { capture.result.await() })
            assertEquals(listOf("capture-start", "pixels", "read", "write", "encoded"), events)
        } finally {
            scheduler.close()
            scope.cancel()
        }
    }

    @Test fun identicalConsecutiveScreenshotsShareOneCaptureAndOneResult() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val firstEntered = CompletableDeferred<Unit>()
        val allowPixels = CompletableDeferred<Unit>()
        val captures = AtomicInteger()
        try {
            suspend fun operation(gate: RelayTaskGate<String>): String {
                if (gate.coalesced) return gate.sharedResult()
                captures.incrementAndGet()
                firstEntered.complete(Unit)
                allowPixels.await()
                gate.pixelsSecured()
                delay(20)
                return "same-jpeg"
            }
            val tickets = mutableListOf(scheduler.submit(shot("a"), System.nanoTime(), ::operation)!!)
            withTimeout(2_000) { firstEntered.await() }
            repeat(7) { tickets += scheduler.submit(shot("a"), System.nanoTime(), ::operation)!! }
            allowPixels.complete(Unit)
            assertEquals(List(8) { "same-jpeg" }, withTimeout(2_000) { tickets.map { it.result.await() } })
            assertEquals(1, captures.get())
        } finally {
            scheduler.close()
            scope.cancel()
        }
    }

    @Test fun screenshotAdmittedAfterPixelsRequiresANewCapture() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val secured = CompletableDeferred<Unit>()
        val finishEncoding = CompletableDeferred<Unit>()
        val captures = AtomicInteger()
        try {
            suspend fun operation(gate: RelayTaskGate<String>): String {
                if (gate.coalesced) return gate.sharedResult()
                val number = captures.incrementAndGet()
                gate.captureStarted(); gate.pixelsSecured()
                if (number == 1) { secured.complete(Unit); finishEncoding.await() }
                return "jpeg-$number"
            }
            val first = scheduler.submit(shot("a"), System.nanoTime(), ::operation)!!
            withTimeout(2_000) { secured.await() }
            val second = scheduler.submit(shot("a"), System.nanoTime(), ::operation)!!
            assertEquals("jpeg-2", withTimeout(2_000) { second.result.await() })
            assertEquals(2, captures.get())
            finishEncoding.complete(Unit)
            assertEquals("jpeg-1", withTimeout(2_000) { first.result.await() })
        } finally { finishEncoding.complete(Unit); scheduler.close(); scope.cancel() }
    }

    @Test fun snapshotEncodingMemoryIsBoundedWithoutHoldingFastPageWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val secured = Channel<String>(3)
        val finishEncoding = CompletableDeferred<Unit>()
        try {
            val captures = listOf("a", "b", "c").map { tab ->
                scheduler.submit(shot(tab), System.nanoTime()) { gate ->
                    gate.captureStarted(); gate.pixelsSecured(); secured.send(tab)
                    finishEncoding.await(); tab
                }!!
            }
            val first = withTimeout(2_000) { setOf(secured.receive(), secured.receive()) }
            assertEquals(2, first.size)
            assertNull("A third bitmap pipeline started while two encodes were held", withTimeoutOrNull(150) { secured.receive() })
            val fast = scheduler.submit(fast("a"), System.nanoTime()) { "ready" }!!
            assertEquals("ready", withTimeout(2_000) { fast.result.await() })
            finishEncoding.complete(Unit)
            assertEquals(3, withTimeout(2_000) { captures.map { it.result.await() }.toSet() }.size)
        } finally { finishEncoding.complete(Unit); scheduler.close(); scope.cancel() }
    }

    @Test fun timedOutButStillRunningCapturesKeepTheirMemoryPermits() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope, captureTimeoutMs = 150)
        val release = CompletableDeferred<Unit>()
        val began = Channel<String>(3)
        try {
            suspend fun hung(tab: String, gate: RelayTaskGate<String>): String {
                gate.captureStarted(); began.send(tab)
                withContext(NonCancellable) { release.await() }
                return tab
            }
            val first = scheduler.submit(shot("a"), System.nanoTime()) { hung("a", it) }!!
            assertEquals("a", withTimeout(2_000) { began.receive() })
            try { withTimeout(2_000) { first.result.await() }; fail("first capture did not time out") }
            catch (_: RelayCaptureTimedOut) { }
            val second = scheduler.submit(shot("b"), System.nanoTime()) { hung("b", it) }!!
            assertEquals("b", withTimeout(2_000) { began.receive() })
            try { withTimeout(2_000) { second.result.await() }; fail("second capture did not time out") }
            catch (_: RelayCaptureTimedOut) { }
            val third = scheduler.submit(shot("c"), System.nanoTime()) { gate ->
                gate.captureStarted(); began.send("c"); gate.pixelsSecured(); "c"
            }!!
            assertNull("Still-running timed-out work released its memory permits", withTimeoutOrNull(200) { began.receive() })
            assertEquals("fast", withTimeout(2_000) { scheduler.submit(fast("d"), System.nanoTime()) { "fast" }!!.result.await() })
            release.complete(Unit)
            assertEquals("c", withTimeout(2_000) { third.result.await() })
        } finally { release.complete(Unit); scheduler.close(); scope.cancel() }
    }

    @Test fun differentAuthorizationKeysCannotShareASnapshot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val started = CompletableDeferred<Unit>()
        val pixels = CompletableDeferred<Unit>()
        val captures = AtomicInteger()
        try {
            val one = scheduler.submit(shot("a", "q75:relay:full"), System.nanoTime()) { gate ->
                captures.incrementAndGet(); started.complete(Unit); pixels.await(); gate.pixelsSecured(); "one"
            }!!
            withTimeout(2_000) { started.await() }
            val two = scheduler.submit(shot("a", "q75:scoped:read"), System.nanoTime()) { gate ->
                assertFalse(gate.coalesced); captures.incrementAndGet(); gate.pixelsSecured(); "two"
            }!!
            pixels.complete(Unit)
            assertEquals("one", withTimeout(2_000) { one.result.await() })
            assertEquals("two", withTimeout(2_000) { two.result.await() })
            assertEquals(2, captures.get())
        } finally { pixels.complete(Unit); scheduler.close(); scope.cancel() }
    }

    @Test fun screenshotsDoNotDeduplicateAcrossAnInterveningSameTabOperation() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val firstEntered = CompletableDeferred<Unit>()
        val firstPixels = CompletableDeferred<Unit>()
        val captures = AtomicInteger()
        val events = Collections.synchronizedList(mutableListOf<String>())
        try {
            val one = scheduler.submit(shot("a"), System.nanoTime()) { gate ->
                captures.incrementAndGet(); firstEntered.complete(Unit); firstPixels.await()
                events += "first-pixels"; gate.pixelsSecured(); "one"
            }!!
            withTimeout(2_000) { firstEntered.await() }
            val write = scheduler.submit(fast("a"), System.nanoTime()) { events += "write"; "write" }!!
            val two = scheduler.submit(shot("a"), System.nanoTime()) { gate ->
                assertFalse(gate.coalesced); captures.incrementAndGet(); events += "second-pixels"
                gate.pixelsSecured(); "two"
            }!!
            firstPixels.complete(Unit)
            assertEquals("one", withTimeout(2_000) { one.result.await() })
            assertEquals("write", withTimeout(2_000) { write.result.await() })
            assertEquals("two", withTimeout(2_000) { two.result.await() })
            assertEquals(2, captures.get())
            assertEquals(listOf("first-pixels", "write", "second-pixels"), events)
        } finally {
            scheduler.close()
            scope.cancel()
        }
    }

    @Test fun distinctTabsUseAtMostTwoPageSlotsAndGlobalHealthBypassesThem() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val entered = Channel<String>(3)
        val release = CompletableDeferred<Unit>()
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        try {
            val tickets = listOf("a", "b", "c").map { tab ->
                scheduler.submit(fast(tab), System.nanoTime()) {
                    val count = active.incrementAndGet()
                    maximum.updateAndGet { old -> maxOf(old, count) }
                    entered.send(tab)
                    try { release.await(); tab } finally { active.decrementAndGet() }
                }!!
            }
            withTimeout(2_000) { entered.receive(); entered.receive() }
            assertNull(withTimeoutOrNull(100) { entered.receive() })
            val health = scheduler.submit(global, System.nanoTime()) { "ok" }!!
            assertEquals("ok", withTimeout(2_000) { health.result.await() })
            release.complete(Unit)
            withTimeout(2_000) { tickets.forEach { it.result.await() } }
            assertEquals(2, maximum.get())
        } finally {
            scheduler.close()
            scope.cancel()
        }
    }

    @Test fun timeoutReturnsErrorAndOpensSameTabBarrier() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope, captureTimeoutMs = 120)
        val captureStarted = CompletableDeferred<Unit>()
        try {
            val capture = scheduler.submit(shot("a"), System.nanoTime()) {
                captureStarted.complete(Unit)
                CompletableDeferred<String>().await()
            }!!
            withTimeout(2_000) { captureStarted.await() }
            val read = scheduler.submit(fast("a"), System.nanoTime()) { "read" }!!
            val error = try { withTimeout(2_000) { capture.result.await() }; null } catch (e: RelayCaptureTimedOut) { e }
            assertNotNull(error)
            assertEquals("read", withTimeout(2_000) { read.result.await() })
        } finally {
            scheduler.close()
            scope.cancel()
        }
    }

    @Test fun captureDeadlineDoesNotDependOnABlockedCoroutineWorker() = runBlocking {
        val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val scheduler = RelayLaneScheduler<String>(scope, captureTimeoutMs = 120)
        val began = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val capture = scheduler.submit(shot("a"), System.nanoTime()) { gate ->
                gate.captureStarted(); began.countDown(); release.await(2, TimeUnit.SECONDS)
                gate.pixelsSecured(); "late"
            }!!
            assertTrue(began.await(2, TimeUnit.SECONDS))
            val error = try { withTimeout(800) { capture.result.await() }; null } catch (e: RelayCaptureTimedOut) { e }
            assertNotNull("Independent deadline must complete while the only coroutine worker is blocked", error)
        } finally {
            release.countDown(); scheduler.close(); scope.cancel(); dispatcher.close()
        }
    }

    @Test fun timedOutDirtyCaptureQuarantinesTabUntilRestorationIsConfirmed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope, captureTimeoutMs = 250)
        val dirty = CompletableDeferred<Unit>()
        val allowRestoration = CompletableDeferred<Unit>()
        val restored = CompletableDeferred<Unit>()
        val writes = AtomicInteger()
        try {
            val capture = scheduler.submit(shot("a"), System.nanoTime()) { gate ->
                gate.captureStarted(); gate.captureMutationStarted(); dirty.complete(Unit)
                try { CompletableDeferred<Unit>().await() } finally {
                    withContext(NonCancellable) {
                        allowRestoration.await(); gate.captureMutationRestored(); restored.complete(Unit)
                    }
                }
                "unreachable"
            }!!
            withTimeout(3_000) { dirty.await() }
            val queued = scheduler.submit(fast("a"), System.nanoTime()) { writes.incrementAndGet(); "bad" }!!
            val timeout = try { withTimeout(3_000) { capture.result.await() }; null } catch (e: RelayCaptureTimedOut) { e }
            assertNotNull(timeout)
            val rejected = try { withTimeout(3_000) { queued.result.await() }; null } catch (e: ApiError) { e }
            assertEquals("screenshot_cleanup_pending_not_started", rejected?.reason)
            assertEquals(0, writes.get())
            val newError = try { scheduler.submit(fast("a"), System.nanoTime()) { "bad" }; null } catch (e: ApiError) { e }
            assertEquals("screenshot_cleanup_pending_not_started", newError?.reason)
            val controlError = try {
                scheduler.submit(RelayWorkSpec(RelayLane.FAST, RelayWorkKind.CONTROL), System.nanoTime()) { "bad" }; null
            } catch (e: ApiError) { e }
            assertEquals("screenshot_cleanup_pending_not_started", controlError?.reason)
            assertEquals("other", withTimeout(3_000) { scheduler.submit(fast("b"), System.nanoTime()) { "other" }!!.result.await() })
            assertEquals("health", withTimeout(3_000) { scheduler.submit(global, System.nanoTime()) { "health" }!!.result.await() })
            allowRestoration.complete(Unit)
            withTimeout(3_000) { restored.await() }
            assertEquals("safe", withTimeout(3_000) { scheduler.submit(fast("a"), System.nanoTime()) { "safe" }!!.result.await() })
        } finally { allowRestoration.complete(Unit); scheduler.close(); scope.cancel() }
    }

    @Test fun unconfirmedRestorationQuarantinesTabEvenWithoutWatchdogTimeout() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        try {
            val capture = scheduler.submit(shot("a"), System.nanoTime()) { gate ->
                gate.captureStarted(); gate.captureMutationStarted(); "not-restored"
            }!!
            val error = try { withTimeout(3_000) { capture.result.await() }; null } catch (e: ApiError) { e }
            assertEquals("screenshot_restore_failed", error?.reason)
            val rejected = try {
                val next = scheduler.submit(fast("a"), System.nanoTime()) { "must-not-run" }!!
                withTimeout(3_000) { next.result.await() }
                null
            } catch (e: ApiError) { e }
            assertEquals("screenshot_cleanup_pending_not_started", rejected?.reason)
            assertEquals("other", withTimeout(3_000) { scheduler.submit(fast("b"), System.nanoTime()) { "other" }!!.result.await() })
        } finally { scheduler.close(); scope.cancel() }
    }

    @Test fun simulatedPixelBudgetFailureKeepsDirtyTabBarrierUntilRestored() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val budget = CapturePixelBudget(100, 100)
        val restoring = CompletableDeferred<Unit>()
        val allowRestoration = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        try {
            val capture = scheduler.submit(shot("a"), System.nanoTime()) { gate ->
                gate.captureStarted(); gate.captureMutationStarted()
                val frame = requireNotNull(budget.tryReserve(10, 10))
                try {
                    if (budget.tryReserve(1, 1) == null) {
                        throw ApiError(503, "unavailable", "capture budget exceeded", "screenshot_memory_limit")
                    }
                    "unexpected"
                } finally {
                    restoring.complete(Unit)
                    allowRestoration.await() // fake restoration; not an Android WebView
                    gate.captureMutationRestored()
                    frame.close()
                }
            }!!
            withTimeout(2_000) { restoring.await() }
            val read = scheduler.submit(fast("a"), System.nanoTime()) { reads.incrementAndGet(); "safe" }!!
            assertNull(withTimeoutOrNull(150) { read.result.await() })
            assertEquals(0, reads.get())
            allowRestoration.complete(Unit)
            val error = try { withTimeout(2_000) { capture.result.await() }; null } catch (e: ApiError) { e }
            assertEquals("screenshot_memory_limit", error?.reason)
            assertEquals("safe", withTimeout(2_000) { read.result.await() })
            assertEquals(0L, budget.reservedPixels())
        } finally { allowRestoration.complete(Unit); scheduler.close(); scope.cancel() }
    }

    @Test fun lateCaptureCannotStartScrollAfterItsBarrierWasReleased() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope, captureTimeoutMs = 200)
        val began = CompletableDeferred<Unit>()
        val attempt = CompletableDeferred<Unit>()
        val refused = CompletableDeferred<Boolean>()
        try {
            val capture = scheduler.submit(shot("a"), System.nanoTime()) { gate ->
                gate.captureStarted(); began.complete(Unit)
                withContext(NonCancellable) {
                    attempt.await()
                    val blocked = try { gate.captureMutationStarted(); false } catch (_: CancellationException) { true }
                    refused.complete(blocked)
                }
                "late"
            }!!
            withTimeout(3_000) { began.await() }
            val timeout = try { withTimeout(3_000) { capture.result.await() }; null } catch (e: RelayCaptureTimedOut) { e }
            assertNotNull(timeout)
            attempt.complete(Unit)
            assertTrue(withTimeout(3_000) { refused.await() })
            assertEquals("safe", withTimeout(3_000) { scheduler.submit(fast("a"), System.nanoTime()) { "safe" }!!.result.await() })
        } finally { attempt.complete(Unit); scheduler.close(); scope.cancel() }
    }

    @Test fun stopSeparatesNeverStartedFromAmbiguousInFlightWork() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val began = CompletableDeferred<Unit>()
        try {
            val first = scheduler.submit(fast("a"), System.nanoTime()) { began.complete(Unit); CompletableDeferred<String>().await() }!!
            withTimeout(2_000) { began.await() }
            val second = scheduler.submit(fast("a"), System.nanoTime()) { "should not run" }!!
            scheduler.cancelAll()
            val one = try { first.result.await(); null } catch (e: RelayWorkCancelled) { e }
            val two = try { second.result.await(); null } catch (e: RelayWorkCancelled) { e }
            assertTrue(one?.started == true)
            assertTrue(two?.started == false)
        } finally {
            scheduler.close()
            scope.cancel()
        }
    }

    @Test fun blockedHeadDoesNotDelayAnotherReadyTabInTheSameLane() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val firstEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val first = scheduler.submit(fast("a"), System.nanoTime()) {
                firstEntered.complete(Unit); release.await(); "first"
            }!!
            withTimeout(2_000) { firstEntered.await() }
            val blocked = scheduler.submit(fast("a"), System.nanoTime()) { "blocked" }!!
            val other = scheduler.submit(fast("b"), System.nanoTime()) { "other" }!!
            assertEquals("other", withTimeout(2_000) { other.result.await() })
            assertFalse(blocked.result.isCompleted)
            release.complete(Unit)
            assertEquals("first", withTimeout(2_000) { first.result.await() })
            assertEquals("blocked", withTimeout(2_000) { blocked.result.await() })
        } finally { scheduler.close(); scope.cancel() }
    }

    @Test fun cancellingQueuedMiddleTaskDoesNotAllowItsSuccessorToOvertake() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val firstEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val first = scheduler.submit(fast("a"), System.nanoTime()) {
                firstEntered.complete(Unit); release.await(); "first"
            }!!
            withTimeout(2_000) { firstEntered.await() }
            val middle = scheduler.submit(fast("a"), System.nanoTime()) { "middle" }!!
            val last = scheduler.submit(fast("a"), System.nanoTime()) { "last" }!!
            middle.cancel()
            delay(80)
            assertFalse("Successor passed a still-running predecessor", last.result.isCompleted)
            release.complete(Unit)
            assertEquals("first", withTimeout(2_000) { first.result.await() })
            assertEquals("last", withTimeout(2_000) { last.result.await() })
            val error = try { middle.result.await(); null } catch (e: RelayWorkCancelled) { e }
            assertTrue(error?.started == false)
        } finally { scheduler.close(); scope.cancel() }
    }

    @Test fun barrierCreditDoesNotSubtractTimeWhenAnotherTabOccupiesTheFreeSlot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val clock = AtomicLong(1_000_000_000L)
        val scheduler = RelayLaneScheduler<Long>(scope, clock = clock::get)
        val shotStarted = CompletableDeferred<Unit>()
        val shotPixels = CompletableDeferred<Unit>()
        val otherStarted = CompletableDeferred<Unit>()
        val releaseOther = CompletableDeferred<Unit>()
        try {
            val capture = scheduler.submit(shot("a"), clock.get()) { gate ->
                gate.captureStarted(); shotStarted.complete(Unit); shotPixels.await(); gate.pixelsSecured(); 1L
            }!!
            withTimeout(2_000) { shotStarted.await() }
            val other = scheduler.submit(fast("b"), clock.get()) {
                otherStarted.complete(Unit); releaseOther.await(); 2L
            }!!
            withTimeout(2_000) { otherStarted.await() }
            val read = scheduler.submit(fast("a"), clock.get()) { gate ->
                gate.barrierWaitNanos(1_000_000_000L, 3_000_000_000L)
            }!!
            clock.set(2_000_000_000L)
            releaseOther.complete(Unit)
            withTimeout(2_000) { other.result.await() }
            delay(30) // let the scheduler's finally release B's slot at the frozen clock
            clock.set(3_000_000_000L)
            shotPixels.complete(Unit)
            assertEquals(1_000_000_000L, withTimeout(2_000) { read.result.await() })
            withTimeout(2_000) { capture.result.await() }
            Unit
        } finally { scheduler.close(); scope.cancel() }
    }

    @Test fun tabControlWaitsForExistingPagesButNotGlobalHealth() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = RelayLaneScheduler<String>(scope)
        val firstEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            val page = scheduler.submit(fast("a"), System.nanoTime()) {
                firstEntered.complete(Unit); release.await(); "page"
            }!!
            withTimeout(2_000) { firstEntered.await() }
            val control = scheduler.submit(RelayWorkSpec(RelayLane.FAST, RelayWorkKind.CONTROL), System.nanoTime()) { "focus" }!!
            val after = scheduler.submit(fast("b"), System.nanoTime()) { "after" }!!
            val health = scheduler.submit(global, System.nanoTime()) { "health" }!!
            assertEquals("health", withTimeout(2_000) { health.result.await() })
            assertFalse(control.result.isCompleted)
            assertFalse(after.result.isCompleted)
            release.complete(Unit)
            assertEquals("page", withTimeout(2_000) { page.result.await() })
            assertEquals("focus", withTimeout(2_000) { control.result.await() })
            assertEquals("after", withTimeout(2_000) { after.result.await() })
        } finally { scheduler.close(); scope.cancel() }
    }

    @Test fun admissionAlternatesFastAndSlowWhenBothLanesHaveWork() = runBlocking {
        // The runBlocking event loop does not start the dispatcher until the
        // submissions below yield, so both lanes are populated deterministically.
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val scheduler = RelayLaneScheduler<String>(scope)
        val observed = mutableListOf<String>()
        try {
            val fastTickets = (1..3).map { i -> scheduler.submit(global, System.nanoTime()) { observed += "f$i"; "f$i" }!! }
            val slowGlobal = RelayWorkSpec(RelayLane.SLOW, RelayWorkKind.GLOBAL)
            val slowTickets = (1..3).map { i -> scheduler.submit(slowGlobal, System.nanoTime()) { observed += "s$i"; "s$i" }!! }
            withTimeout(2_000) { (fastTickets + slowTickets).forEach { it.result.await() } }
            // Both lanes are initially ready; later slow work waits for the
            // single SLOW slot and is therefore not ready until s1 finishes.
            assertEquals(listOf("f1", "s1"), observed.take(2))
            assertEquals(listOf("f1", "f2", "f3"), observed.filter { it.startsWith("f") })
            assertEquals(listOf("s1", "s2", "s3"), observed.filter { it.startsWith("s") })
        } finally {
            scheduler.close()
            scope.cancel()
        }
    }
}
