package com.trading.engine2.flow

import com.trading.engine2.zones.LiquidityZone
import com.trading.engine2.zones.PriceResponse
import com.trading.engine2.zones.ZoneStatus
import com.trading.engine2.depth.PriceLevelTracker

/**
 * Owner: Analysis / Flow x Zone correlation (Phase D2)
 *
 * Answers: "after a sweep/absorption/replenishment just happened, what did
 * Flow (tick-rule inferred pressure) do next?" — kept as a SEPARATE class
 * rather than folded into [FlowEngine] itself, so FlowEngine's core
 * tick-rule computation stays exactly as validated in Phase A-C and this
 * phase's own D2 core additions, untouched by this correlation logic.
 *
 * NOT trade-tape, NOT a claim about causation — this only observes whether
 * [FlowState.netPressure]'s sign, in the ticks following a zone event,
 * agreed with, opposed, or showed no clear read relative to the event's
 * IMPLIED direction (a sweep DOWN implies further bearish flow would be
 * "continuation"; a BID-side absorption/replenishment implies bullish
 * "continuation" since the level held).
 */
enum class ZoneEventKind { SWEPT, ABSORBED, REPLENISHED }

enum class FlowZoneResponse { PENDING, CONTINUED, REVERSED, NO_CLEAR_RESPONSE }

data class ZoneEventFlowCorrelation(
    val symbol: String,
    val kind: ZoneEventKind,
    val impliedDirection: TickDirection, // UP or DOWN — the direction the event would "confirm" if Flow agrees
    val response: FlowZoneResponse,
    val eventAtNs: Long,
    val evaluatedAtNs: Long
)

class FlowZoneResponseTracker(
    private val responseWindowNs: Long = 3_000_000_000L, // placeholder, 3s — needs Replay calibration
    private val minPersistenceForClearResponse: Double = 0.55 // placeholder
) {
    private data class PendingEvent(val kind: ZoneEventKind, val impliedDirection: TickDirection, val eventAtNs: Long)

    private val pendingBySymbol = mutableMapOf<String, MutableList<PendingEvent>>()

    /** Call whenever a zone this update carries fresh sweep/absorption/replenishment evidence (from LiquidityZoneEngine's output). */
    fun onZoneEvidence(zone: LiquidityZone, nowNs: Long) {
        val pending = pendingBySymbol.getOrPut(zone.symbol) { mutableListOf() }
        val implied = impliedDirectionFor(zone) ?: return

        if (zone.sweepEvidence != null) pending.add(PendingEvent(ZoneEventKind.SWEPT, implied, nowNs))
        if (zone.absorptionEvidence != null) pending.add(PendingEvent(ZoneEventKind.ABSORBED, implied, nowNs))
        if (zone.replenishmentProfile != null && zone.status == ZoneStatus.REPLENISHING) pending.add(PendingEvent(ZoneEventKind.REPLENISHED, implied, nowNs))
    }

    /** Call once per FlowState update; returns any correlations that just finished their observation window. */
    fun onFlowUpdate(symbol: String, flow: FlowState, nowNs: Long): List<ZoneEventFlowCorrelation> {
        val pending = pendingBySymbol[symbol] ?: return emptyList()
        val resolved = mutableListOf<ZoneEventFlowCorrelation>()
        val stillPending = mutableListOf<PendingEvent>()

        for (event in pending) {
            if (nowNs - event.eventAtNs < responseWindowNs) {
                stillPending.add(event)
                continue
            }
            val response = classify(flow, event.impliedDirection)
            resolved.add(ZoneEventFlowCorrelation(symbol, event.kind, event.impliedDirection, response, event.eventAtNs, nowNs))
        }
        pendingBySymbol[symbol] = stillPending
        return resolved
    }

    private fun classify(flow: FlowState, implied: TickDirection): FlowZoneResponse {
        if (flow.persistenceScore < minPersistenceForClearResponse) return FlowZoneResponse.NO_CLEAR_RESPONSE
        return when {
            flow.direction == implied -> FlowZoneResponse.CONTINUED
            flow.direction == TickDirection.FLAT -> FlowZoneResponse.NO_CLEAR_RESPONSE
            else -> FlowZoneResponse.REVERSED
        }
    }

    /** A BID-side zone holding/absorbing/replenishing implies bullish continuation; a swept BID-side zone implies bearish continuation (and mirrored for ASK). */
    private fun impliedDirectionFor(zone: LiquidityZone): TickDirection? {
        val sweptOrInvalidated = zone.status == ZoneStatus.SWEPT
        return when (zone.side) {
            PriceLevelTracker.Side.BID -> if (sweptOrInvalidated) TickDirection.DOWN else TickDirection.UP
            PriceLevelTracker.Side.ASK -> if (sweptOrInvalidated) TickDirection.UP else TickDirection.DOWN
        }
    }
}
