package com.trading.engine2.replay

import com.trading.engine1.core.EventEnvelope
import com.trading.engine2.model.MarketEvent
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File

/**
 * Owner: Analysis / Replay (Phase A)
 *
 * Reads a file written by [ReplayCapture] back into a sequence of
 * MarketEvents, in EXACTLY the order they were recorded (line order = file
 * order = original arrival order — see ReplayCapture kdoc). This is what
 * lets Phase J run "CURRENT V3" and "ENHANCED V3" against the identical
 * event sequence for a fair comparison.
 *
 * Deliberately simple (per instruction — no complex replay system yet):
 *  - [replayAll] hands back every event as fast as the caller consumes them
 *    (no artificial delay) — the right choice for correctness/regression
 *    testing, where you want the whole capture processed quickly.
 *  - [replayPaced] additionally sleeps between events using the recorded
 *    monotonic gaps (localReceivedAtNs deltas), for the cases where
 *    realistic timing actually matters (e.g. measuring how the pipeline
 *    behaves under real inter-tick spacing rather than back-to-back). Both
 *    read the same file and produce the same event order — pacing is the
 *    only difference.
 *
 * This class does not know or care whether it is feeding CURRENT V3 or
 * ENHANCED V3 — it just replays MarketEvents. Comparing the two is the
 * caller's job (Phase J).
 */
class ReplayPlayer(private val inputFile: File) {

    /** Replays every event in the file, calling [onEvent] for each, in original order, with no artificial delay. */
    fun replayAll(onEvent: (MarketEvent) -> Unit) {
        inputFile.bufferedReader().use { reader ->
            forEachLine(reader) { json -> onEvent(decode(json)) }
        }
    }

    /**
     * Replays every event in the file, sleeping between events to reproduce
     * the original inter-event monotonic gap (clamped to [maxGapMs] so a
     * long idle period in the original capture — e.g. an overnight gap —
     * doesn't stall replay for hours).
     */
    fun replayPaced(maxGapMs: Long = 2_000L, onEvent: (MarketEvent) -> Unit) {
        var lastNs: Long? = null
        inputFile.bufferedReader().use { reader ->
            forEachLine(reader) { json ->
                val event = decode(json)
                val nowNs = event.envelope.receivedAtNs
                val prev = lastNs
                if (prev != null) {
                    val gapMs = ((nowNs - prev) / 1_000_000L).coerceIn(0L, maxGapMs)
                    if (gapMs > 0) Thread.sleep(gapMs)
                }
                lastNs = nowNs
                onEvent(event)
            }
        }
    }

    /** Count of events in the file, without decoding them — useful for progress reporting before a long replay. */
    fun countEvents(): Long {
        var count = 0L
        inputFile.bufferedReader().use { reader ->
            while (reader.readLine() != null) count++
        }
        return count
    }

    private fun forEachLine(reader: BufferedReader, action: (JSONObject) -> Unit) {
        var line = reader.readLine()
        while (line != null) {
            if (line.isNotBlank()) action(JSONObject(line))
            line = reader.readLine()
        }
    }

    private fun decode(json: JSONObject): MarketEvent {
        val symbol = json.getString("symbol")
        val envelope = EventEnvelope(
            exchangeTs = if (json.isNull("sourceTimestampMs")) null else json.getLong("sourceTimestampMs"),
            receivedAtMs = json.getLong("localReceivedAtMs"),
            receivedAtNs = json.getLong("localReceivedAtNs"),
            sequenceId = json.getLong("sequenceId"),
            streamId = json.getString("streamId"),
            payload = Unit
        )
        return when (json.getString("type")) {
            "QUOTE_TICK" -> MarketEvent.QuoteTick(
                envelope = envelope,
                symbol = symbol,
                bid = json.getDouble("bid"),
                ask = json.getDouble("ask"),
                bidVolume = json.getDouble("bidVolume"),
                askVolume = json.getDouble("askVolume")
            )
            "DEPTH_UPDATE" -> MarketEvent.DepthUpdate(
                envelope = envelope,
                symbol = symbol,
                bidLevels = decodeLevels(json.getJSONArray("bidLevels")),
                askLevels = decodeLevels(json.getJSONArray("askLevels"))
            )
            else -> throw IllegalArgumentException("Unknown replay event type: ${json.getString("type")}")
        }
    }

    private fun decodeLevels(arr: org.json.JSONArray): List<MarketEvent.DepthLevel> {
        val out = ArrayList<MarketEvent.DepthLevel>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(MarketEvent.DepthLevel(o.getDouble("price"), o.getDouble("volume")))
        }
        return out
    }
}
