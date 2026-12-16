package com.gfbrowser

import com.gfbrowser.core.DiagnosticSchedule
import com.gfbrowser.core.RelayOperationTrace
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Tests for the diagnostic branch only; existing dispatch semantics stay unchanged. */
class RelayDiagnosticTimingTest {
    private fun schedule(base: Long) = DiagnosticSchedule(
        enqueuedNs = base,
        dependenciesReadyNs = base,
        selectedNs = base,
        workerPickupNs = base,
        enqueueLockRequestedNs = base,
        enqueueLockAcquiredNs = base,
        workerLockRequestedNs = base,
        workerLockAcquiredNs = base,
        selectionLockWaitNs = 0L,
        selectionScanNs = 0L,
        priorKinds = emptyList(),
        lane = "FAST",
    )

    @Test fun noHopIsNullAndRawDispatchRemainsTheSame() = runBlocking {
        val now = System.nanoTime()
        val trace = RelayOperationTrace(now, now, now, now)
        trace.recordDiagnosticSchedule(schedule(now))
        assertNull(trace.diagnosticFields())
        trace.measure { Unit }
        val fields = trace.diagnosticFields()!!
        val wire = JSONObject(fields)
        assertEquals("diagnostic_timing_v1", wire.getString("schema"))
        assertEquals(0, wire.getJSONArray("main_hops").length())
        assertTrue(wire.isNull("t4_first_main_post_ms"))
        assertTrue(wire.isNull("t4_first_main_enter_ms"))
        val raw = (fields["t5_exec_start_ms"] as Double) - (fields["t0_frame_received_ms"] as Double)
        assertEquals(trace.sample()!!.dispatchMs, raw, 0.00001)
    }

    @Test fun uiEntryCanOccurAfterLegacyOperationStart() = runBlocking {
        val now = System.nanoTime()
        val trace = RelayOperationTrace(now, now, now, now)
        trace.recordDiagnosticSchedule(schedule(now))
        trace.measure {
            trace.diagnosticMainHop("main_result", false).apply { entered(); returned() }
        }
        val fields = trace.diagnosticFields()!!
        val wire = JSONObject(fields)
        assertTrue(wire.getDouble("t4_first_main_post_ms") >= wire.getDouble("t5_exec_start_ms"))
        assertTrue(wire.getDouble("t4_first_main_enter_ms") >= wire.getDouble("t4_first_main_post_ms"))
        assertEquals("main_result", wire.getJSONArray("main_hops").getJSONObject(0).getString("kind"))
    }
}
