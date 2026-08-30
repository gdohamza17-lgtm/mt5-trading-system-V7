package com.trading.engine3.entry

import com.trading.accountstate.model.TradeDirection

/**
 * Owner: Decision / Entry Intelligence (Phase E)
 *
 * Engine 2 stays descriptive (per the whole project's convention since
 * Phase A — nothing in engine2-analysis produces BUY/SELL). Everything in
 * this `com.trading.engine3.entry` package is Engine 3: it CONSUMES
 * Engine 2's evidence (MicrostructureFusionState, LiquidityZone, etc.) and
 * decides whether a trade is worth considering — but "worth considering"
 * (this file) is still NOT "execute". [OpportunityState] answers "is there
 * a setup worth watching", nothing more. The final ENTER/NO_TRADE call is
 * [EntryTimingStateMachine] + [ExecutionFeasibilityGate] + hard vetoes,
 * further down the pipeline, all still inside Engine 3, still producing
 * evidence-carrying results rather than a bare boolean.
 */
data class OpportunityState(
    val symbol: String,
    val opportunityId: String,
    /** null = no opportunity right now. Never a bare "BUY" — this is a WATCH signal, not an execute one; see class kdoc. */
    val direction: TradeDirection?,
    val zone: EntryZone?,
    val createdAtNs: Long,
    val expiresAtNs: Long,
    /** Non-empty, human-readable — always populated so a caller/log never has to guess why this opportunity exists. */
    val evidenceSummary: String,
    /** [0,1] — coarse pre-filter quality, NOT the same as EntryConfluenceState's EntryQualityScoreResult (which is computed later, only once a trigger is being evaluated — computing full confluence for every fleeting candidate would be wasted work, see E14 performance note). */
    val quality: Double,
    /**
     * Groups opportunities that arose from the SAME underlying zone/move
     * (E9) — a second opportunity sharing this ID with an earlier one is a
     * "SAME_CAMPAIGN / LAYER OPPORTUNITY", not a brand new independent one.
     * See [CampaignTracker].
     */
    val campaignId: String
)

/**
 * A small price RANGE, not a single price — bound to the underlying
 * LiquidityZone's own [lowerPrice, upperPrice] (never widened arbitrarily;
 * see [EntryZoneBuilder]).
 */
data class EntryZone(
    val lowerPrice: Double,
    val upperPrice: Double,
    val centerPrice: Double,
    val direction: TradeDirection,
    /** [0,1] — inherited from the source LiquidityZone's own strength, not recomputed independently. */
    val zoneStrength: Double,
    val validityStartNs: Long,
    val validityUntilNs: Long,
    /** Signed price units; > 0 = zone not yet reached by market price. */
    val distanceFromMarket: Double,
    val sourceLiquidityZoneId: String,
    /** Human-readable conditions that must ALL hold before [EntryTimingStateMachine] fires TRIGGERED — see E7. */
    val triggerConditions: List<String>,
    /** Human-readable conditions that, if ANY becomes true before a trigger fires, cause CANCEL instead of a late/stale execution — see E7. */
    val invalidationConditions: List<String>
)
