package com.trading.engine3.entry

import com.trading.accountstate.model.TradeDirection
import com.trading.engine2.zones.LiquidityZone
import com.trading.engine2.zones.ZoneStatus

/**
 * Owner: Decision / Opportunity Detection (Phase E1)
 *
 * Answers ONLY "is there a setup worth watching right now" — never
 * executes, never even evaluates full confluence (that's deliberately
 * deferred to when a trigger is actually being tested, per E14's
 * performance note: computing full EntryConfluenceState for every
 * momentarily-interesting zone would be wasted work if most never reach a
 * trigger).
 *
 * A coarse [OpportunityState.quality] pre-filter uses only cheap,
 * already-computed Engine 2 fields (zone strength, wall reliability if
 * present, zone status) — enough to decide "worth creating a watch
 * session for" without doing the full confluence breakdown yet.
 */
class OpportunityDetector(
    // P0-3 (expectedEdge) reuse: made non-private so CompositionRoot's
    // opposing-zone selection can use the EXACT SAME configured value
    // instead of a second, possibly-drifting copy. No value changed.
    val minZoneStrengthForOpportunity: Double = 0.4, // placeholder, needs Replay calibration
    private val opportunityValidityNs: Long = 60_000_000_000L, // placeholder, 60s
    private val maxTriggerAgeNs: Long = 30_000_000_000L // placeholder, 30s
) {
    fun detect(symbol: String, zone: LiquidityZone, bestBid: Double, bestAsk: Double, nowNs: Long): OpportunityDetectionResult {
        // Only zones in a "healthy structure" status are opportunity-worthy —
        // a CANCELLED/INVALIDATED zone is not a setup, it's already-decided
        // history.
        if (zone.status !in ELIGIBLE_STATUSES) {
            return OpportunityDetectionResult(null, "zone status ${zone.status} is not opportunity-eligible")
        }
        if (zone.strength < minZoneStrengthForOpportunity) {
            return OpportunityDetectionResult(null, "zone strength ${zone.strength} below minimum $minZoneStrengthForOpportunity")
        }

        // Direction: a BID-side zone that's holding/replenishing/absorbing
        // implies support -> BUY opportunity; an ASK-side zone in the same
        // healthy states implies resistance -> SELL opportunity. (A SWEPT
        // zone, if it reached here, implies the OPPOSITE of its own side —
        // the level gave way — handled via ELIGIBLE_STATUSES below.)
        val direction = impliedDirection(zone) ?: return OpportunityDetectionResult(null, "zone status does not imply a clear direction")

        val entryZone = EntryZoneBuilder().build(zone, direction, bestBid, bestAsk, nowNs, opportunityValidityNs)
        val evidenceSummary = "zone=${zone.status} strength=${zone.strength} wall=${zone.wall?.type ?: "none"}"

        val opportunity = OpportunityState(
            symbol = symbol,
            opportunityId = "${symbol}_${direction}_${nowNs}",
            direction = direction,
            zone = entryZone,
            createdAtNs = nowNs,
            expiresAtNs = nowNs + opportunityValidityNs,
            evidenceSummary = evidenceSummary,
            quality = coarseQuality(zone),
            campaignId = "" // assigned by CampaignTracker, kept blank here to avoid this class owning campaign state
        )
        return OpportunityDetectionResult(opportunity, null)
    }

    private fun impliedDirection(zone: LiquidityZone): TradeDirection? = when (zone.status) {
        ZoneStatus.ACTIVE, ZoneStatus.REPLENISHING, ZoneStatus.ABSORBING ->
            if (zone.side == com.trading.engine2.depth.PriceLevelTracker.Side.BID) TradeDirection.BUY else TradeDirection.SELL
        ZoneStatus.SWEPT ->
            // The level gave way -- momentum continues in the direction of the sweep, not the zone's original "support" implication.
            if (zone.side == com.trading.engine2.depth.PriceLevelTracker.Side.BID) TradeDirection.SELL else TradeDirection.BUY
        else -> null
    }

    private fun coarseQuality(zone: LiquidityZone): Double {
        val wallBonus = zone.wall?.reliabilityScore ?: 0.0
        return ((zone.strength * 0.7) + (wallBonus * 0.3)).coerceIn(0.0, 1.0)
    }

    companion object {
        private val ELIGIBLE_STATUSES = setOf(ZoneStatus.ACTIVE, ZoneStatus.REPLENISHING, ZoneStatus.ABSORBING, ZoneStatus.SWEPT)

        /**
         * P0-3 (expectedEdge) reuse: exposed as a public companion val so
         * CompositionRoot's opposing-zone selection filters on the EXACT
         * SAME canonical "is this zone forward-relevant" rule this class
         * already uses for its own opportunity eligibility check, instead
         * of duplicating the set (and risking drift). Not a new rule.
         */
        val OPPOSING_ZONE_ELIGIBLE_STATUSES: Set<ZoneStatus> get() = ELIGIBLE_STATUSES
    }
}

data class OpportunityDetectionResult(val opportunity: OpportunityState?, val skipReason: String?)

/**
 * Owner: Decision / Entry Zone construction (Phase E2)
 *
 * The zone is bound to the SOURCE LiquidityZone's own [lowerPrice,
 * upperPrice] — never widened arbitrarily (explicit instruction). Trigger
 * and invalidation conditions are recorded as plain descriptions here;
 * [EntryTimingStateMachine] is what actually evaluates them against live
 * data.
 */
class EntryZoneBuilder {
    fun build(zone: LiquidityZone, direction: TradeDirection, bestBid: Double, bestAsk: Double, nowNs: Long, validityNs: Long): EntryZone {
        val bestPrice = if (direction == TradeDirection.BUY) bestBid else bestAsk
        val distance = if (direction == TradeDirection.BUY) bestPrice - zone.upperPrice else zone.lowerPrice - bestPrice

        return EntryZone(
            lowerPrice = zone.lowerPrice,
            upperPrice = zone.upperPrice,
            centerPrice = (zone.lowerPrice + zone.upperPrice) / 2.0,
            direction = direction,
            zoneStrength = zone.strength,
            validityStartNs = nowNs,
            validityUntilNs = nowNs + validityNs,
            distanceFromMarket = distance,
            sourceLiquidityZoneId = "${zone.symbol}:${zone.side}:${zone.lowerPrice}",
            triggerConditions = listOf(
                "price enters [${zone.lowerPrice}, ${zone.upperPrice}]",
                "OFI confirms $direction",
                "microprice confirms $direction",
                "flow confirms $direction",
                "sweep/absorption confirms $direction",
                "wall reliability remains valid"
            ),
            invalidationConditions = listOf(
                "zone status becomes CANCELLED or INVALIDATED",
                "zone strength drops below opportunity threshold",
                "opportunity validity window elapses"
            )
        )
    }
}
