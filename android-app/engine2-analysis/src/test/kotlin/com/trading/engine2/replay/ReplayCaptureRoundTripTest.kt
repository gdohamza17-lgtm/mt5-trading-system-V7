package com.trading.engine2.replay

import com.trading.engine1.core.EventEnvelope
import com.trading.engine2.model.MarketEvent
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * See PriceLevelTrackerTest.kt kdoc for the same caveat: no Kotlin
 * compiler is available in this sandbox to execute these directly. The
 * JSON-Lines format and null/array handling this test exercises WAS
 * verified executably via a Python round-trip check against the same
 * format (json_format_check.py) — see the Phase A report. That confirms
 * the wire format is sound; it does not substitute for actually running
 * this file once Gradle exists.
 */
class ReplayCaptureRoundTripTest {

    private fun envelope(exchangeTs: Long?, seq: Long) = EventEnvelope(
        exchangeTs = exchangeTs,
        receivedAtMs = 1_700_000_000_000L,
        receivedAtNs = 123_456_789L,
        sequenceId = seq,
        streamId = "quotes:XAUUSD",
        payload = Unit
    )

    @Test
    fun `quote tick and depth update round-trip preserves all fields and order`() {
        val tmp = File.createTempFile("replay_test", ".jsonl")
        tmp.deleteOnExit()

        val quote = MarketEvent.QuoteTick(
            envelope = envelope(exchangeTs = 1_700_000_000_100L, seq = 1L),
            symbol = "XAUUSD", bid = 2400.10, ask = 2400.30, bidVolume = 1.5, askVolume = 2.0
        )
        val depth = MarketEvent.DepthUpdate(
            envelope = envelope(exchangeTs = null, seq = 2L), // exchangeTs intentionally absent
            symbol = "XAUUSD",
            bidLevels = listOf(MarketEvent.DepthLevel(2400.10, 1.5), MarketEvent.DepthLevel(2400.00, 0.8)),
            askLevels = listOf(MarketEvent.DepthLevel(2400.30, 2.0))
        )

        ReplayCapture(tmp).use { cap ->
            cap.record(quote)
            cap.record(depth)
            assertEquals(2L, cap.recordedCount())
        }

        val replayed = mutableListOf<MarketEvent>()
        ReplayPlayer(tmp).replayAll { replayed.add(it) }

        assertEquals(2, replayed.size)
        // Order preserved: quote first, depth second.
        val q = replayed[0] as MarketEvent.QuoteTick
        assertEquals(quote.symbol, q.symbol)
        assertEquals(quote.bid, q.bid)
        assertEquals(quote.ask, q.ask)
        assertEquals(quote.bidVolume, q.bidVolume)
        assertEquals(quote.askVolume, q.askVolume)
        assertEquals(1_700_000_000_100L, q.envelope.exchangeTs)
        assertEquals(1L, q.envelope.sequenceId)

        val d = replayed[1] as MarketEvent.DepthUpdate
        assertNull(d.envelope.exchangeTs) // null source timestamp must round-trip as null, not 0 or a guess
        assertEquals(2, d.bidLevels.size)
        assertEquals(2400.10, d.bidLevels[0].price)
        assertEquals(1, d.askLevels.size)

        tmp.delete()
    }
}
