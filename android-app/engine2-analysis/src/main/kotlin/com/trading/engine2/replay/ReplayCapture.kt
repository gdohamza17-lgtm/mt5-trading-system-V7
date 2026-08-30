package com.trading.engine2.replay

import com.trading.engine2.model.MarketEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter

/**
 * Owner: Analysis / Replay (new, Phase A — deliberately small and direct
 * per explicit instruction: "لا أريد نظام Replay معقداً الآن").
 *
 * Records the raw MarketEvent stream (QuoteTick + DepthUpdate) to a
 * JSON-Lines file, one line per event, in arrival order — so [ReplayPlayer]
 * can feed CURRENT V3 and ENHANCED V3 the exact same sequence of events
 * later, for the Phase J comparison. This is a RECORDING utility only: it
 * makes no decisions and does not touch any Engine2/3/4 logic.
 *
 * WHAT IS CAPTURED (exactly what was asked, nothing invented):
 *  - source timestamp        -> envelope.exchangeTs (may be null; cTrader
 *                                doesn't always provide one — recorded as
 *                                JSON null in that case, never guessed)
 *  - local receive timestamp -> envelope.receivedAtMs (wall clock, for
 *                                human-readable correlation) AND
 *                                envelope.receivedAtNs (monotonic, this is
 *                                the one [ReplayPlayer] actually uses for
 *                                ordering/pacing)
 *  - symbol
 *  - bid / ask / bidVolume / askVolume (QuoteTick)
 *  - bid levels / ask levels (DepthUpdate, price+volume pairs)
 *  - sequence/order info -> envelope.sequenceId, envelope.streamId
 *
 * ORDERING GUARANTEE: events are appended to the file in the exact order
 * [record] is called, which — as long as the caller feeds this from the
 * same place QuoteNormalizer emits MarketEvents (a single sequential
 * point, not fanned out across threads) — is arrival order. No re-sorting
 * or timestamp-based reordering happens here; replay order is file order,
 * full stop. This is deliberately the simplest correct guarantee available
 * without adding a sequencing layer that doesn't exist yet anywhere else
 * in the codebase either.
 *
 * FORMAT: JSON-Lines (one compact JSON object per line) — chosen because
 * it's append-friendly (no need to rewrite a wrapping array on every
 * event, unlike a single JSON array file) and trivially streamable line by
 * line during replay without loading the whole capture into memory.
 */
class ReplayCapture(outputFile: File) : AutoCloseable {

    private val writer: BufferedWriter = BufferedWriter(FileWriter(outputFile, /* append = */ true))
    private var eventCount = 0L

    fun record(event: MarketEvent) {
        val json = when (event) {
            is MarketEvent.QuoteTick -> encodeQuoteTick(event)
            is MarketEvent.DepthUpdate -> encodeDepthUpdate(event)
        }
        writer.write(json.toString())
        writer.newLine()
        eventCount++
        // Flush every event: replay data integrity matters more than raw
        // write throughput here (this is a recording tool, not the hot
        // execution path), and a crash mid-session must not silently lose
        // the tail of the file.
        writer.flush()
    }

    fun recordedCount(): Long = eventCount

    override fun close() {
        writer.close()
    }

    private fun encodeQuoteTick(e: MarketEvent.QuoteTick): JSONObject = JSONObject().apply {
        put("type", "QUOTE_TICK")
        put("symbol", e.symbol)
        put("sourceTimestampMs", e.envelope.exchangeTs?.let { it } ?: JSONObject.NULL)
        put("localReceivedAtMs", e.envelope.receivedAtMs)
        put("localReceivedAtNs", e.envelope.receivedAtNs)
        put("sequenceId", e.envelope.sequenceId)
        put("streamId", e.envelope.streamId)
        put("bid", e.bid)
        put("ask", e.ask)
        put("bidVolume", e.bidVolume)
        put("askVolume", e.askVolume)
    }

    private fun encodeDepthUpdate(e: MarketEvent.DepthUpdate): JSONObject = JSONObject().apply {
        put("type", "DEPTH_UPDATE")
        put("symbol", e.symbol)
        put("sourceTimestampMs", e.envelope.exchangeTs?.let { it } ?: JSONObject.NULL)
        put("localReceivedAtMs", e.envelope.receivedAtMs)
        put("localReceivedAtNs", e.envelope.receivedAtNs)
        put("sequenceId", e.envelope.sequenceId)
        put("streamId", e.envelope.streamId)
        put("bidLevels", levelsToJson(e.bidLevels))
        put("askLevels", levelsToJson(e.askLevels))
    }

    private fun levelsToJson(levels: List<MarketEvent.DepthLevel>): JSONArray {
        val arr = JSONArray()
        for (l in levels) {
            val level = JSONObject()
            level.put("price", l.price)
            level.put("volume", l.volume)
            arr.put(level)
        }
        return arr
    }
}
