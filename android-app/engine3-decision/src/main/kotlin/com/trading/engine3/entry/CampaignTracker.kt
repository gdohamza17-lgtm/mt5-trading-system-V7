package com.trading.engine3.entry

import com.trading.accountstate.model.TradeDirection
import kotlin.math.abs

/**
 * Owner: Decision / Campaign Grouping (Phase E9)
 *
 * EXPLICIT NON-REQUIREMENT (instruction): no fixed daily trade count
 * anywhere in this file or anything it calls. Nothing here counts
 * opportunities-per-day or rejects an opportunity for being the Nth one
 * today — activity is entirely a function of how many genuinely distinct
 * setups the market produces, which OpportunityDetector/EntryConfluenceEngine
 * decide independently, per opportunity, with zero awareness of any
 * calendar or counter. This class's ONLY job is telling two opportunities
 * APART: same underlying move (a "layer" of an ongoing campaign) vs a
 * genuinely new, independent one — needed later for lot/risk sizing
 * (explicitly NOT built in this phase, per E11), not for throttling.
 */
data class Campaign(val campaignId: String, val symbol: String, val direction: TradeDirection, val anchorPrice: Double, val createdAtNs: Long, var lastOpportunityAtNs: Long, var opportunityCount: Int)

class CampaignTracker(
    /** Price proximity (native units) within which a new opportunity is considered part of the SAME campaign as a recent one on the same side. Placeholder — needs Replay calibration, likely per-symbol (this should probably become a multiple of typical zone width once that's derived from ContractSpecs — not done yet). */
    private val sameCampaignPriceProximity: Double = 2.0,
    /** Time window within which a same-direction, same-price-area opportunity is still considered the same campaign rather than an unrelated new one that just happens to revisit the same price later. */
    private val sameCampaignTimeWindowNs: Long = 30L * 60 * 1_000_000_000L, // 30 min placeholder
    private val maxTrackedCampaigns: Int = 100
) {
    private val campaigns = LinkedHashMap<String, Campaign>() // key = symbol+direction, most recent campaign per side

    /** Returns the campaignId to use for a new opportunity — either an existing campaign's ID (SAME_CAMPAIGN) or a freshly generated one (NEW_OPPORTUNITY). */
    fun assignCampaign(symbol: String, direction: TradeDirection, price: Double, nowNs: Long): CampaignAssignment {
        val key = "$symbol:$direction"
        val existing = campaigns[key]

        val belongsToExisting = existing != null &&
            abs(price - existing.anchorPrice) <= sameCampaignPriceProximity &&
            (nowNs - existing.lastOpportunityAtNs) <= sameCampaignTimeWindowNs

        if (belongsToExisting && existing != null) {
            existing.lastOpportunityAtNs = nowNs
            existing.opportunityCount++
            enforceMemoryBound()
            return CampaignAssignment(existing.campaignId, isNewCampaign = false, layerNumber = existing.opportunityCount)
        }

        val newId = "${symbol}_${direction}_${nowNs}"
        campaigns[key] = Campaign(newId, symbol, direction, price, nowNs, nowNs, 1)
        enforceMemoryBound()
        return CampaignAssignment(newId, isNewCampaign = true, layerNumber = 1)
    }

    private fun enforceMemoryBound() {
        if (campaigns.size <= maxTrackedCampaigns) return
        val excess = campaigns.size - maxTrackedCampaigns
        campaigns.entries.sortedBy { it.value.lastOpportunityAtNs }.take(excess).forEach { campaigns.remove(it.key) }
    }

    fun activeCampaignCount(): Int = campaigns.size

    /**
     * Added this round: a genuinely read-only lookup (unlike
     * assignCampaign, which mutates lastOpportunityAtNs/opportunityCount)
     * so the exit-evaluation path can find the basketId for a currently
     * open position without touching entry-side campaign bookkeeping.
     * Reuses the exact same "$symbol:$direction" key convention already
     * used internally -- not a new campaign concept.
     */
    fun currentCampaignId(symbol: String, direction: TradeDirection): String? = campaigns["$symbol:$direction"]?.campaignId
}

data class CampaignAssignment(val campaignId: String, val isNewCampaign: Boolean, val layerNumber: Int)
