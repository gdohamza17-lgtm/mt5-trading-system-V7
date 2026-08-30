package com.trading.engine4.transport

import com.trading.accountstate.AccountStateLayer
import com.trading.accountstate.model.TradeDirection
import com.trading.engine4.model.InboundMessageType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tests for Mt5BridgeClient.handleInboundMessage() -- specifically the
 * P1-B fix (this round, confirmed read-only-sweep finding).
 *
 * First test file for this class (none existed before). Constructs a real
 * Mt5BridgeClient WITHOUT calling start() -- construction alone does not
 * open any network connection (only start() -> connectOnce() does), so
 * handleInboundMessage() (now `internal` for exactly this reason) can be
 * exercised directly and synchronously, with zero network activity, zero
 * mocking framework, and a real (not-yet-started) CoroutineScope.
 *
 * NOT run by a Kotlin compiler in this environment (no kotlinc/Gradle
 * toolchain available); written and reviewed against the exact production
 * signatures, and cross-checked against a faithful Python port (see
 * verification-suite-python -- not applicable to this specific class since
 * it depends on org.json.JSONObject/OkHttp types not meaningfully
 * portable to a bare Python proxy; the malformed-input CASES themselves
 * are still exercised for real here).
 */
class Mt5BridgeClientTest {

    private class RecordedMalformedMessage(val type: InboundMessageType, val raw: String, val error: Throwable)

    private fun newClient(): Pair<Mt5BridgeClient, MutableList<RecordedMalformedMessage>> {
        val recorded = mutableListOf<RecordedMalformedMessage>()
        val client = Mt5BridgeClient(
            wsUrl = "wss://test.invalid/bridge",
            bridgeApiKey = "test-key",
            accountStateLayer = AccountStateLayer(),
            scope = CoroutineScope(Job()),
            onMalformedInboundMessage = { type, raw, error -> recorded.add(RecordedMalformedMessage(type, raw, error)) }
        )
        return client to recorded
    }

    // --- P1-B: malformed CONTENT within a correctly-typed message must never escape, never crash ---

    @Test
    fun `P1-B -- malformed EXECUTION_RESULT (unrecognized status) does not throw and is reported via the hook`() {
        val (client, recorded) = newClient()
        val malformed = """{"messageType":"EXECUTION_RESULT","clientCommandId":"c1","status":"NOT_A_REAL_STATUS","executedAtMs":1}"""

        client.handleInboundMessage(malformed) // must not throw

        assertEquals(1, recorded.size)
        assertEquals(InboundMessageType.EXECUTION_RESULT, recorded[0].type)
        assertEquals(malformed, recorded[0].raw)
        assertNotNull(recorded[0].error)
    }

    @Test
    fun `P1-B -- malformed POSITION_EVENT (unrecognized eventType) does not throw and is reported via the hook`() {
        val (client, recorded) = newClient()
        val malformed = """{"messageType":"POSITION_EVENT","eventType":"NOT_A_REAL_EVENT","positionId":"p1","symbol":"XAUUSD","asOfMs":1}"""

        client.handleInboundMessage(malformed)

        assertEquals(1, recorded.size)
        assertEquals(InboundMessageType.POSITION_EVENT, recorded[0].type)
    }

    @Test
    fun `P1-B -- malformed POSITION_EVENT (missing required positionId key) does not throw and is reported via the hook`() {
        val (client, recorded) = newClient()
        val malformed = """{"messageType":"POSITION_EVENT","eventType":"CLOSED","symbol":"XAUUSD","asOfMs":1}"""

        client.handleInboundMessage(malformed)

        assertEquals(1, recorded.size)
        assertEquals(InboundMessageType.POSITION_EVENT, recorded[0].type)
    }

    @Test
    fun `P1-B -- malformed ACCOUNT_SNAPSHOT (missing required balance key) does not throw and is reported via the hook`() {
        val (client, recorded) = newClient()
        val malformed = """{"messageType":"ACCOUNT_SNAPSHOT","equity":1000.0,"freeMargin":900.0,"asOfMs":1}"""

        client.handleInboundMessage(malformed)

        assertEquals(1, recorded.size)
        assertEquals(InboundMessageType.ACCOUNT_SNAPSHOT, recorded[0].type)
    }

    @Test
    fun `P1-B -- malformed COMMAND_STATUS_RESPONSE (unrecognized state) does not throw and is reported via the hook`() {
        val (client, recorded) = newClient()
        val malformed = """{"messageType":"COMMAND_STATUS_RESPONSE","clientCommandId":"c1","state":"NOT_A_REAL_STATE"}"""

        client.handleInboundMessage(malformed)

        assertEquals(1, recorded.size)
        assertEquals(InboundMessageType.COMMAND_STATUS_RESPONSE, recorded[0].type)
    }

    @Test
    fun `P1-B -- malformed JSON entirely (not even valid JSON) is routed to UNKNOWN, never throws, never fires the malformed-content hook`() {
        // This case was ALREADY safe before this round (inboundMessageType()
        // has its own try/catch) -- confirming it's still exactly UNKNOWN,
        // not accidentally routed into one of the four content-decode
        // try/catch blocks this round added.
        val (client, recorded) = newClient()
        client.handleInboundMessage("this is not json at all { [ garbage")
        assertEquals(0, recorded.size, "malformed messageType-level input is UNKNOWN, not a content-decode failure -- the hook is specifically for the latter")
    }

    // --- Malformed content must never be silently converted into a valid/default action ---

    @Test
    fun `P1-B -- malformed POSITION_EVENT never ingests anything into AccountStateLayer`() {
        val (client, _) = newClient()
        val malformed = """{"messageType":"POSITION_EVENT","eventType":"OPENED","positionId":"p1","symbol":"XAUUSD","direction":"NOT_BUY_OR_SELL","lot":0.10,"entryPrice":2400.0,"gridLevel":0,"asOfMs":1}"""

        client.handleInboundMessage(malformed)

        assertEquals(0, client.accountStateLayer.activeDirections("XAUUSD").size,
            "a malformed OPENED event (bad direction) must never partially or fully open a position")
    }

    // --- Subsequent valid messages must still be processed normally after a malformed one ---

    @Test
    fun `P1-B -- a malformed message never blocks or corrupts processing of the next valid message (POSITION_EVENT)`() {
        val (client, recorded) = newClient()
        val malformedFirst = """{"messageType":"POSITION_EVENT","eventType":"OPENED","positionId":"p1","symbol":"XAUUSD","direction":"GARBAGE","lot":0.10,"entryPrice":2400.0,"gridLevel":0,"asOfMs":1}"""
        val validSecond = """{"messageType":"POSITION_EVENT","eventType":"OPENED","positionId":"p2","symbol":"XAUUSD","direction":"BUY","lot":0.20,"entryPrice":2401.0,"gridLevel":0,"asOfMs":2}"""

        client.handleInboundMessage(malformedFirst)
        client.handleInboundMessage(validSecond)

        assertEquals(1, recorded.size, "exactly one malformed-content report, from the first message only")
        val grid = client.accountStateLayer.gridState("XAUUSD", TradeDirection.BUY)
        assertEquals(1, grid.layerCount, "the SECOND (valid) message must still open a real position despite the first being malformed")
        assertEquals(0.20, grid.totalLot)
    }

    @Test
    fun `P1-B -- a malformed message of one type does not affect a valid message of a DIFFERENT type right after`() {
        val (client, recorded) = newClient()
        val malformedExecutionResult = """{"messageType":"EXECUTION_RESULT","clientCommandId":"c1","status":"GARBAGE","executedAtMs":1}"""
        val validPositionEvent = """{"messageType":"POSITION_EVENT","eventType":"OPENED","positionId":"p1","symbol":"XAUUSD","direction":"SELL","lot":0.15,"entryPrice":2410.0,"gridLevel":0,"asOfMs":2}"""

        client.handleInboundMessage(malformedExecutionResult)
        client.handleInboundMessage(validPositionEvent)

        assertEquals(1, recorded.size)
        assertEquals(InboundMessageType.EXECUTION_RESULT, recorded[0].type)
        val grid = client.accountStateLayer.gridState("XAUUSD", TradeDirection.SELL)
        assertEquals(1, grid.layerCount, "a malformed EXECUTION_RESULT must not block a subsequent, unrelated POSITION_EVENT from being processed")
    }

    // --- Routing itself is unchanged: UNKNOWN type still gets no hook call, valid types still route correctly ---

    @Test
    fun `P1-B -- routing is unchanged -- a fully valid POSITION_EVENT still processes with zero hook calls`() {
        val (client, recorded) = newClient()
        val valid = """{"messageType":"POSITION_EVENT","eventType":"OPENED","positionId":"p1","symbol":"XAUUSD","direction":"BUY","lot":0.30,"entryPrice":2400.0,"gridLevel":0,"asOfMs":1}"""

        client.handleInboundMessage(valid)

        assertEquals(0, recorded.size)
        assertTrue(client.accountStateLayer.activeDirections("XAUUSD").contains(TradeDirection.BUY))
    }
}
