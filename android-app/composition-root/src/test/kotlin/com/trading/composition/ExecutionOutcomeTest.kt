package com.trading.composition

import com.trading.engine4.model.ExecutionResultMessage
import com.trading.engine4.model.ExecutionStatus
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Tests for CompositionRoot.classifyExecutionOutcome() -- the pure
 * decision of what happens to a held RiskBudgetController reservation
 * after mt5BridgeClient.sendCommand() returns (or doesn't resolve).
 * Extracted specifically so this can be tested without mocking the
 * WebSocket/coroutine stack.
 *
 * NOT run by a Kotlin compiler in this environment (no kotlinc/Gradle
 * toolchain available); written and reviewed against the exact production
 * signatures.
 */
class ExecutionOutcomeTest {

    private fun result(status: ExecutionStatus, filledLot: Double? = 1.0) = ExecutionResultMessage(
        clientCommandId = "cmd-1", status = status, brokerTicketId = "t1",
        filledPrice = 2400.0, filledLot = filledLot, executedAtMs = 1L, errorReason = null
    )

    @Test
    fun `null result (genuinely unresolved) keeps the reservation unresolved, never releases`() {
        assertEquals(ExecutionOutcomeAction.KEEP_UNRESOLVED, CompositionRoot.classifyExecutionOutcome(null))
    }

    @Test
    fun `REJECTED releases the reservation -- confirmed no position was opened`() {
        assertEquals(ExecutionOutcomeAction.RELEASE_RESERVATION, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.REJECTED)))
    }

    @Test
    fun `FAILED releases the reservation -- confirmed no position was opened`() {
        assertEquals(ExecutionOutcomeAction.RELEASE_RESERVATION, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.FAILED)))
    }

    @Test
    fun `FILLED keeps the reservation -- real exposure now exists`() {
        assertEquals(ExecutionOutcomeAction.KEEP_RESERVATION, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.FILLED)))
    }

    @Test
    fun `PARTIAL_FILL keeps the reservation -- real exposure now exists`() {
        assertEquals(ExecutionOutcomeAction.KEEP_RESERVATION, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.PARTIAL_FILL)))
    }

    // --- P1-A: FILLED/PARTIAL_FILL with an invalid filledLot must never be silently treated as a confirmed zero ---

    @Test
    fun `P1-A -- FILLED with null filledLot is KEEP_UNRESOLVED, not a confirmed zero`() {
        assertEquals(ExecutionOutcomeAction.KEEP_UNRESOLVED, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.FILLED, filledLot = null)),
            "a FILLED status with no filledLot is an invalid/incomplete result -- must stay unresolved, never release, never fabricate zero")
    }

    @Test
    fun `P1-A -- PARTIAL_FILL with null filledLot is KEEP_UNRESOLVED, not a confirmed zero`() {
        assertEquals(ExecutionOutcomeAction.KEEP_UNRESOLVED, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.PARTIAL_FILL, filledLot = null)))
    }

    @Test
    fun `P1-A -- FILLED with zero or negative filledLot is KEEP_UNRESOLVED -- structurally decodable per the existing contract, never a valid fill`() {
        // BridgeJsonCodec.decodeExecutionResult() has no range validation on
        // filledLot -- any double is structurally decodable, so a FILLED
        // status paired with 0.0 or a negative value is a real possible
        // (malformed) input, not a hypothetical one.
        assertEquals(ExecutionOutcomeAction.KEEP_UNRESOLVED, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.FILLED, filledLot = 0.0)),
            "FILLED + filledLot=0.0 is self-contradictory -- must not be treated as a valid fill of zero")
        assertEquals(ExecutionOutcomeAction.KEEP_UNRESOLVED, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.FILLED, filledLot = -0.5)),
            "FILLED + a negative filledLot is nonsensical -- must not be treated as a valid fill")
    }

    @Test
    fun `P1-A -- PARTIAL_FILL with zero or negative filledLot is KEEP_UNRESOLVED`() {
        assertEquals(ExecutionOutcomeAction.KEEP_UNRESOLVED, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.PARTIAL_FILL, filledLot = 0.0)))
        assertEquals(ExecutionOutcomeAction.KEEP_UNRESOLVED, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.PARTIAL_FILL, filledLot = -0.1)))
    }

    @Test
    fun `P1-A -- valid FILLED (positive filledLot) is UNCHANGED -- still KEEP_RESERVATION`() {
        assertEquals(ExecutionOutcomeAction.KEEP_RESERVATION, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.FILLED, filledLot = 0.30)))
    }

    @Test
    fun `P1-A -- valid PARTIAL_FILL (positive filledLot) is UNCHANGED -- still KEEP_RESERVATION`() {
        assertEquals(ExecutionOutcomeAction.KEEP_RESERVATION, CompositionRoot.classifyExecutionOutcome(result(ExecutionStatus.PARTIAL_FILL, filledLot = 0.15)))
    }
}
