package com.trading.engine2.liquidity

import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.model.MarketEvent
import com.trading.engine2.zones.AbsorptionDetector
import com.trading.engine2.zones.LiquidityZone
import com.trading.engine2.zones.LiquidityZoneEngine
import com.trading.engine2.zones.ReplenishmentTracker
import com.trading.engine2.zones.SweepDetector
import com.trading.engine2.zones.WallClassifier
import com.trading.engine2.zones.ZoneStatus
import java.util.ArrayDeque
import kotlin.math.abs

/**
 * Owner: Analysis / Liquidity
 * Input: MarketEvent.DepthUpdate
 * Output: LiquidityState
 *
 * Distinct from DomEngine: DOM looks at best-level imbalance and its
 * short-term rate of change. This engine looks ACROSS levels (depth, not
 * just top-of-book) to answer "how solid is this book, and is volume being
 * absorbed without moving price, or is it thin and likely to give way?"
 *
 * PHASE B ADDITION (V3 Microstructure Enhancement, additive/optional only):
 * an optional [LiquidityZoneEngine] (and optional [WallClassifier]) can be
 * supplied so this engine also produces [LiquidityState.zones] — clustered,
 * time-aware liquidity zones with wall classification. This is layered
 * ON TOP of the existing concentration/absorption/thin-liquidity logic
 * above, which is UNCHANGED — passing no zone engine (the default) makes
 * this class behave EXACTLY as it did before Phase B, same as Phase A's
 * DomEngine+PriceLevelTracker pattern.
 */
class LiquidityEngine(
    private val historyDepth: Int = 5,
    private val zoneEngine: LiquidityZoneEngine? = null,
    private val priceLevelTracker: PriceLevelTracker? = null,
    private val wallClassifier: WallClassifier? = null,
    /** Phase C additions — all optional, all additive, same non-breaking pattern as Phase B's three parameters above. */
    private val sweepDetector: SweepDetector? = null,
    private val absorptionDetector: AbsorptionDetector? = null,
    private val replenishmentTracker: ReplenishmentTracker? = null
) {

    private data class Snapshot(
        val totalBidVolume: Double,
        val totalAskVolume: Double,
        val bestBid: Double,
        val bestAsk: Double,
        val topLevelBidVolume: Double,
        val topLevelAskVolume: Double
    )

    private val historyBySymbol = mutableMapOf<String, ArrayDeque<Snapshot>>()

    fun onDepthUpdate(event: MarketEvent.DepthUpdate): LiquidityState {
        val totalBid = event.bidLevels.sumOf { it.volume }
        val totalAsk = event.askLevels.sumOf { it.volume }
        val snapshot = Snapshot(
            totalBidVolume = totalBid,
            totalAskVolume = totalAsk,
            bestBid = event.bidLevels.firstOrNull()?.price ?: 0.0,
            bestAsk = event.askLevels.firstOrNull()?.price ?: 0.0,
            topLevelBidVolume = event.bidLevels.firstOrNull()?.volume ?: 0.0,
            topLevelAskVolume = event.askLevels.firstOrNull()?.volume ?: 0.0
        )

        val history = historyBySymbol.getOrPut(event.symbol) { ArrayDeque() }
        history.addLast(snapshot)
        while (history.size > historyDepth) history.removeFirst()

        val zones = buildZones(event, snapshot.bestBid, snapshot.bestAsk)

        return computeState(event.symbol, history, zones)
    }

    /**
     * Phase B: only runs if BOTH a [LiquidityZoneEngine] and a
     * [PriceLevelTracker] were supplied — this engine does not own or
     * create either (same ownership-boundary discipline as Phase A: Engine2
     * sub-engines never reach into Engine1, and here LiquidityEngine
     * doesn't reach into whatever owns the shared PriceLevelTracker either
     * — it's handed one). If [wallClassifier] is also supplied, each zone
     * gets its [LiquidityZone.wall] filled in; otherwise zones are returned
     * with `wall = null` (still fully valid — wall classification is an
     * optional enrichment, not a requirement for a zone to exist).
     *
     * PHASE C: after wall classification, if the respective detectors were
     * supplied, each zone additionally gets [LiquidityZone.sweepEvidence]
     * (matched by symbol+side+direction to any [SweepEvent] finalized this
     * update whose traversed range covers the zone), [LiquidityZone.absorptionEvidence]
     * (per-zone, from [AbsorptionDetector.onZoneUpdate]), and
     * [LiquidityZone.replenishmentProfile] (per-zone, from
     * [ReplenishmentTracker.onZoneUpdate] — `justReplenished` is derived
     * directly from `zone.status == ZoneStatus.REPLENISHING`, the same
     * Phase B signal, so no new "did it replenish" logic is duplicated
     * here). Every one of the three remains independently optional.
     */
    private fun buildZones(event: MarketEvent.DepthUpdate, bestBid: Double, bestAsk: Double): List<LiquidityZone> {
        val engine = zoneEngine ?: return emptyList()
        val tracker = priceLevelTracker ?: return emptyList()
        val rawZones = engine.onDepthUpdate(event.symbol, tracker, bestBid, bestAsk, event.envelope.receivedAtNs)
        val nowNs = event.envelope.receivedAtNs

        val withWalls = wallClassifier?.let { classifier ->
            rawZones.map { zone -> zone.copy(wall = classifier.classify(zone)) }
        } ?: rawZones

        val sweepEvents = sweepDetector?.onUpdate(event.symbol, withWalls, bestBid, bestAsk, nowNs) ?: emptyList()

        return withWalls.map { zone ->
            val matchingSweep = sweepEvents.firstOrNull { sweep ->
                val zoneMatchesDirection = (zone.side == PriceLevelTracker.Side.BID && sweep.direction.name == "DOWN") ||
                    (zone.side == PriceLevelTracker.Side.ASK && sweep.direction.name == "UP")
                zoneMatchesDirection && zone.lowerPrice >= minOf(sweep.firstPrice, sweep.lastPrice) && zone.upperPrice <= maxOf(sweep.firstPrice, sweep.lastPrice)
            }
            val absorption = absorptionDetector?.onZoneUpdate(zone, nowNs)
            val replenishment = replenishmentTracker?.onZoneUpdate(zone, justReplenished = zone.status == ZoneStatus.REPLENISHING, nowNs)

            zone.copy(
                sweepEvidence = matchingSweep ?: zone.sweepEvidence,
                absorptionEvidence = absorption,
                replenishmentProfile = replenishment
            )
        }
    }

    private fun computeState(
        symbol: String,
        history: ArrayDeque<Snapshot>,
        zones: List<LiquidityZone>
    ): LiquidityState {
        val current = history.last()
        val totalDepth = current.totalBidVolume + current.totalAskVolume

        // Concentration: how much of total depth sits at the single best level
        // vs spread across the book. High concentration = fragile (one large
        // print can clear the whole visible level).
        val topLevelVolume = current.topLevelBidVolume + current.topLevelAskVolume
        val concentration = if (totalDepth == 0.0) 0.0 else topLevelVolume / totalDepth

        val thinLiquidity = totalDepth < THIN_LIQUIDITY_THRESHOLD

        var absorptionDetected = false
        var bidRemoved = 0.0
        var askRemoved = 0.0

        if (history.size >= 2) {
            val prev = history.elementAt(history.size - 2)
            val priceMoved = abs(current.bestBid - prev.bestBid) > 0.0 || abs(current.bestAsk - prev.bestAsk) > 0.0
            bidRemoved = (prev.topLevelBidVolume - current.topLevelBidVolume).coerceAtLeast(0.0)
            askRemoved = (prev.topLevelAskVolume - current.topLevelAskVolume).coerceAtLeast(0.0)

            val significantVolumeRemoved = (bidRemoved > ABSORPTION_VOLUME_THRESHOLD) ||
                (askRemoved > ABSORPTION_VOLUME_THRESHOLD)

            // Absorption hint: a meaningful chunk of top-level volume disappeared
            // (implying it was traded into or pulled) but price barely moved —
            // i.e. the level "absorbed" pressure instead of giving way.
            absorptionDetected = significantVolumeRemoved && !priceMoved
        }

        return LiquidityState(
            symbol = symbol,
            totalDepth = totalDepth,
            concentration = concentration,
            thinLiquidity = thinLiquidity,
            absorptionDetected = absorptionDetected,
            bidVolumeRemoved = bidRemoved,
            askVolumeRemoved = askRemoved,
            sampleCount = history.size,
            zones = zones
        )
    }

    companion object {
        // Both placeholders — depend heavily on the instrument (gold vs a
        // forex major have very different typical depth) and MUST be tuned
        // per-symbol during Phase 5 testing, not left as one global constant.
        private const val THIN_LIQUIDITY_THRESHOLD = 1.0
        private const val ABSORPTION_VOLUME_THRESHOLD = 0.3
    }
}

data class LiquidityState(
    val symbol: String,
    val totalDepth: Double,
    val concentration: Double,       // [0,1], higher = more fragile (volume concentrated at top level)
    val thinLiquidity: Boolean,
    val absorptionDetected: Boolean, // volume removed without price moving
    val bidVolumeRemoved: Double,
    val askVolumeRemoved: Double,
    val sampleCount: Int,
    /**
     * Phase B addition: clustered liquidity zones (empty unless a
     * LiquidityZoneEngine + PriceLevelTracker were supplied — see class
     * kdoc). Defaulted so every existing call site building/matching
     * LiquidityState positionally still compiles unchanged.
     */
    val zones: List<LiquidityZone> = emptyList()
)
