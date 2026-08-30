package com.trading.engine2.depth

import com.trading.engine2.model.MarketEvent
import com.trading.engine2.normalize.DepthBookCache
import java.util.concurrent.ConcurrentHashMap

/**
 * Owner: Analysis / Depth history (Phase A of the V3 Microstructure Enhancement).
 *
 * SCOPE (Phase A only — per the approved master plan, do not read Zone/Wall/
 * Sweep/Absorption/Replenishment concepts into this class; those are later
 * phases and depend on this one, not the other way around):
 *
 * DepthBookCache (unchanged, not touched by this phase — the audit already
 * verified its incremental-book reconstruction is correct, so there is no
 * reason to risk that correctness here) answers "what does the book look
 * like right now". This class answers the next question DomEngine/Liquidity
 * need: "how has each individual price level been BEHAVING over time" —
 * current vs previous volume, how long it has existed, how long since it
 * last changed, and whether an increase after a decrease has happened
 * (a raw building block for "replenishment", which Phase C will interpret —
 * this phase only counts the raw event, it does not score or classify it).
 *
 * HONESTY CONSTRAINT (explicit instruction, also true from the data itself):
 * cTrader's ProtoOADepthEvent gives adds/removes per quoteId, not a
 * trade-by-trade attribution of WHY volume left a level. This class
 * therefore does NOT claim to distinguish "cancellation" from "consumption"
 * — it only reports volumeAdded/volumeRemoved as raw, honest deltas. Any
 * "estimated consumption / estimated cancellation" labeling is explicitly
 * OUT OF SCOPE for Phase A (that requires Flow/trade-side correlation —
 * Phase C/D territory) and must not be invented here.
 *
 * IDENTITY MODEL: a "level" is identified by (symbol, side, price) — NOT by
 * cTrader's quoteId. Multiple quoteIds can legitimately sit at the same
 * price (several resting orders at one level); DepthBookCache already
 * exposes them as separate QuoteLevel entries, so this tracker aggregates
 * them into one logical level total per price before computing history.
 * This is a deliberate, testable design decision — see PriceLevelTrackerTest
 * for the aggregation case.
 *
 * RE-ADD vs CONTINUATION: when a level's volume reaches exactly 0 (every
 * quoteId at that price removed), its record is deleted outright — no state
 * survives. If the same price later reappears with volume > 0, it is a
 * BRAND NEW record (ageNs restarts from 0), and `isReappeared` is set true
 * for that one update if the removal happened recently enough to still be
 * in the tombstone window (see TOMBSTONE_HORIZON_NS) — this lets a caller
 * distinguish "this exact price just came back after briefly vanishing"
 * from "this price has simply never been tracked before", without ever
 * silently carrying forward stale age/persistence numbers.
 *
 * TIMING: every timestamp in and out of this class is a MONOTONIC
 * nanosecond value (the same `envelope.receivedAtNs` convention already
 * used by DomEngine/FlowEngine) — never wall-clock. The caller supplies
 * `nowNs` explicitly (no internal System.nanoTime() call) so this class
 * stays trivially unit-testable with a fake clock.
 */
class PriceLevelTracker(
    private val tombstoneHorizonNs: Long = TOMBSTONE_HORIZON_NS_DEFAULT,
    /**
     * Phase B addition — MEMORY BOUND (explicit requirement, was not needed
     * in Phase A because upstream (QuoteNormalizer -> DepthBookCache) already
     * bounds the per-update level count to ~10/side, which naturally kept
     * `live` bounded too since levels that fall out of that top-10 window
     * get marked removed and pruned on the very next update. This cap is a
     * DEFENSE-IN-DEPTH backstop, not the primary mechanism — it protects
     * against: (a) upstream's per-side limit ever being raised without this
     * class being revisited, (b) a symbol whose price only ever grows the
     * live set within one update cycle in some edge case, (c) multiple
     * symbols run through one shared tracker instance accumulating without
     * bound. When exceeded for a given (symbol, side), the LEAST RECENTLY
     * CHANGED levels are evicted first (stale levels carry the least
     * information for zone-building anyway).
     */
    private val maxLevelsPerSymbolSide: Int = MAX_LEVELS_PER_SYMBOL_SIDE_DEFAULT
) {
    enum class Side { BID, ASK }

    data class PriceLevelSnapshot(
        val symbol: String,
        val side: Side,
        val price: Double,
        val currentVolume: Double,
        val previousVolume: Double,
        val volumeAdded: Double,
        val volumeRemoved: Double,
        val firstSeenAtNs: Long,
        val lastChangedAtNs: Long,
        val ageNs: Long,
        val persistenceNs: Long,
        val replenishmentCount: Int,
        val isReappeared: Boolean,
        val updateCount: Int,
        /** true only on the update where this level's volume became exactly 0 (i.e. it just got removed). */
        val justRemoved: Boolean
    )

    private data class LiveRecord(
        var currentVolume: Double,
        val firstSeenAtNs: Long,
        var lastChangedAtNs: Long,
        var replenishmentCount: Int,
        var updateCount: Int,
        var lastDirectionWasDecrease: Boolean
    )

    private data class Key(val symbol: String, val side: Side, val price: Double)

    private val live = ConcurrentHashMap<Key, LiveRecord>()
    private val tombstones = ConcurrentHashMap<Key, Long>() // key -> removedAtNs

    /**
     * Call once per DepthUpdate, after DepthBookCache has already applied the
     * incremental adds/deletes for this update. Reads DepthBookCache's
     * current levels for [symbol] (does not mutate DepthBookCache), and
     * returns one PriceLevelSnapshot per price level that CHANGED or was
     * REMOVED this update — unchanged levels are not re-emitted, to keep
     * the per-update output proportional to actual book activity, not book
     * size.
     */
    /**
     * Convenience overload for callers that already hold a [DepthBookCache]
     * reference (e.g. QuoteNormalizer, or tests). Reads current levels
     * straight from the cache — does not mutate it.
     */
    fun onDepthUpdate(
        symbol: String,
        depthBookCache: DepthBookCache,
        nowNs: Long,
        maxLevelsPerSide: Int = 10
    ): List<PriceLevelSnapshot> {
        val bid = depthBookCache.currentBidLevels(symbol, maxLevelsPerSide).map { it.price to it.volume }
        val ask = depthBookCache.currentAskLevels(symbol, maxLevelsPerSide).map { it.price to it.volume }
        return onDepthUpdate(symbol, bid, ask, nowNs)
    }

    /**
     * PRIMARY integration point for DomEngine and friends: works directly
     * from [MarketEvent.DepthUpdate]'s already-flattened level lists,
     * without needing a [DepthBookCache] reference at all — this keeps the
     * existing ownership boundary intact (DOM/Liquidity/Flow only ever see
     * MarketEvent, never DepthBookCache/Engine1 internals, per the
     * established convention documented on MarketEvent.kt itself).
     *
     * NOTE ON DUPLICATE PRICES: QuoteNormalizer currently maps
     * DepthBookCache's per-quoteId levels into MarketEvent.DepthLevel
     * WITHOUT aggregating multiple quoteIds that share the same price (real,
     * confirmed finding — see QuoteNormalizer.normalizeDepthEvent). This
     * overload aggregates by price internally, same as the DepthBookCache
     * overload above, so callers get one correct logical level per price
     * either way.
     */
    fun onDepthUpdate(
        symbol: String,
        bidLevels: List<MarketEvent.DepthLevel>,
        askLevels: List<MarketEvent.DepthLevel>,
        nowNs: Long
    ): List<PriceLevelSnapshot> {
        val bid = bidLevels.map { it.price to it.volume }
        val ask = askLevels.map { it.price to it.volume }
        return onDepthUpdate(symbol, bid, ask, nowNs)
    }

    private fun onDepthUpdate(
        symbol: String,
        bidLevels: List<Pair<Double, Double>>,
        askLevels: List<Pair<Double, Double>>,
        nowNs: Long
    ): List<PriceLevelSnapshot> {
        val results = ArrayList<PriceLevelSnapshot>()
        results += diffSide(symbol, Side.BID, bidLevels, nowNs)
        results += diffSide(symbol, Side.ASK, askLevels, nowNs)
        pruneOldTombstones(nowNs)
        enforceMemoryBound(symbol, Side.BID)
        enforceMemoryBound(symbol, Side.ASK)
        return results
    }

    private fun diffSide(
        symbol: String,
        side: Side,
        rawLevels: List<Pair<Double, Double>>, // (price, volume), possibly multiple entries per price
        nowNs: Long
    ): List<PriceLevelSnapshot> {
        // Aggregate possibly-multiple quoteIds at the same price into one logical level.
        val aggregated: Map<Double, Double> = rawLevels
            .groupingBy { it.first }
            .fold(0.0) { acc, q -> acc + q.second }

        val out = ArrayList<PriceLevelSnapshot>()

        // 1) Process every price currently present in the book (adds/changes).
        for ((price, volume) in aggregated) {
            val key = Key(symbol, side, price)
            val existing = live[key]
            if (existing == null) {
                // Brand new record OR a re-add of a recently-removed price.
                val tombstoneAt = tombstones.remove(key)
                val reappeared = tombstoneAt != null && (nowNs - tombstoneAt) <= tombstoneHorizonNs
                val record = LiveRecord(
                    currentVolume = volume,
                    firstSeenAtNs = nowNs,
                    lastChangedAtNs = nowNs,
                    replenishmentCount = 0,
                    updateCount = 1,
                    lastDirectionWasDecrease = false
                )
                live[key] = record
                out += PriceLevelSnapshot(
                    symbol = symbol, side = side, price = price,
                    currentVolume = volume, previousVolume = 0.0,
                    volumeAdded = volume, volumeRemoved = 0.0,
                    firstSeenAtNs = nowNs, lastChangedAtNs = nowNs,
                    ageNs = 0L, persistenceNs = 0L,
                    replenishmentCount = 0, isReappeared = reappeared,
                    updateCount = 1, justRemoved = false
                )
            } else if (volume != existing.currentVolume) {
                val previous = existing.currentVolume
                val added = (volume - previous).coerceAtLeast(0.0)
                val removed = (previous - volume).coerceAtLeast(0.0)
                val isIncreaseAfterDecrease = added > 0.0 && existing.lastDirectionWasDecrease
                if (isIncreaseAfterDecrease) existing.replenishmentCount++
                existing.lastDirectionWasDecrease = removed > 0.0
                existing.currentVolume = volume
                existing.lastChangedAtNs = nowNs
                existing.updateCount++

                out += PriceLevelSnapshot(
                    symbol = symbol, side = side, price = price,
                    currentVolume = volume, previousVolume = previous,
                    volumeAdded = added, volumeRemoved = removed,
                    firstSeenAtNs = existing.firstSeenAtNs, lastChangedAtNs = nowNs,
                    ageNs = nowNs - existing.firstSeenAtNs, persistenceNs = 0L,
                    replenishmentCount = existing.replenishmentCount, isReappeared = false,
                    updateCount = existing.updateCount, justRemoved = false
                )
            }
            // else: price present but volume identical to last time — deliberately
            // not re-emitted (see kdoc); `persistenceNs` for an unchanged level can
            // be derived by the caller as (nowNs - lastChangedAtNs) if ever needed,
            // but Phase A does not require a per-tick heartbeat for silent levels.
        }

        // 2) Anything that WAS live for this (symbol, side) but is no longer in
        // the aggregated book at all -> removed. Emit exactly one zero-volume
        // snapshot, delete the live record, and open a tombstone.
        val stillPresentPrices = aggregated.keys
        val removedKeys = live.keys.filter { it.symbol == symbol && it.side == side && it.price !in stillPresentPrices }
        for (key in removedKeys) {
            val existing = live.remove(key) ?: continue
            tombstones[key] = nowNs
            out += PriceLevelSnapshot(
                symbol = symbol, side = side, price = key.price,
                currentVolume = 0.0, previousVolume = existing.currentVolume,
                volumeAdded = 0.0, volumeRemoved = existing.currentVolume,
                firstSeenAtNs = existing.firstSeenAtNs, lastChangedAtNs = nowNs,
                ageNs = nowNs - existing.firstSeenAtNs, persistenceNs = 0L,
                replenishmentCount = existing.replenishmentCount, isReappeared = false,
                updateCount = existing.updateCount + 1, justRemoved = true
            )
        }

        return out
    }

    private fun pruneOldTombstones(nowNs: Long) {
        // Bounded cleanup so long-running sessions don't leak memory for prices
        // that were removed once and never came back. Not on the hot per-update
        // path in any O(book size) sense — this is O(tombstone count), and
        // tombstones are only created on removals, which are already rarer
        // than updates in a normal book.
        val it = tombstones.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowNs - e.value > tombstoneHorizonNs) it.remove()
        }
    }

    /**
     * MEMORY BOUND enforcement (Phase B requirement — see maxLevelsPerSymbolSide
     * kdoc above). Cleanup policy: if a (symbol, side) has more live levels
     * than the cap, evict the ones with the OLDEST lastChangedAtNs first
     * (least-recently-active = least useful for zone-building), until back
     * at the cap. This does NOT open a tombstone for evicted levels — an
     * eviction is a memory-management decision, not a real-world "this level
     * was removed from the book" event, so it must not be conflated with
     * [PriceLevelSnapshot.justRemoved]/re-add tracking.
     */
    private fun enforceMemoryBound(symbol: String, side: Side) {
        val keysForSide = live.keys.filter { it.symbol == symbol && it.side == side }
        if (keysForSide.size <= maxLevelsPerSymbolSide) return
        val excess = keysForSide.size - maxLevelsPerSymbolSide
        keysForSide
            .sortedBy { live[it]?.lastChangedAtNs ?: 0L }
            .take(excess)
            .forEach { live.remove(it) }
    }

    /** Current age/persistence for a level that hasn't changed recently, computed on demand (not stored per-tick). */
    fun ageAndPersistenceNs(symbol: String, side: Side, price: Double, nowNs: Long): Pair<Long, Long>? {
        val r = live[Key(symbol, side, price)] ?: return null
        return (nowNs - r.firstSeenAtNs) to (nowNs - r.lastChangedAtNs)
    }

    /**
     * Phase B addition: a full, non-mutating snapshot of every currently-live
     * level for [symbol] (both sides), regardless of whether it changed this
     * update. This is what [LiquidityZoneEngine] clusters into zones — it
     * needs the WHOLE current book shape, not just "what changed this
     * update" (which is what [onDepthUpdate]'s return value gives).
     *
     * volumeAdded/volumeRemoved are 0.0 and previousVolume==currentVolume
     * here by construction — this is a snapshot of current state, not a
     * diff event, so those fields are not meaningful for this call and are
     * set to their "no change" values rather than left to look like a real
     * diff happened.
     */
    fun snapshotAll(symbol: String, nowNs: Long): List<PriceLevelSnapshot> {
        return live.entries
            .filter { it.key.symbol == symbol }
            .map { (key, record) ->
                PriceLevelSnapshot(
                    symbol = symbol, side = key.side, price = key.price,
                    currentVolume = record.currentVolume, previousVolume = record.currentVolume,
                    volumeAdded = 0.0, volumeRemoved = 0.0,
                    firstSeenAtNs = record.firstSeenAtNs, lastChangedAtNs = record.lastChangedAtNs,
                    ageNs = nowNs - record.firstSeenAtNs, persistenceNs = nowNs - record.lastChangedAtNs,
                    replenishmentCount = record.replenishmentCount, isReappeared = false,
                    updateCount = record.updateCount, justRemoved = false
                )
            }
    }

    fun liveLevelCount(symbol: String): Int = live.keys.count { it.symbol == symbol }

    companion object {
        // 10 minutes of monotonic ns — deliberately generous default so a level
        // that vanishes and reappears within a normal DOM-churn timeframe is
        // still recognized as a "re-add", while ancient tombstones don't leak
        // forever. Not tuned against real data yet (no replay data exists as
        // of Phase A) — revisit in Phase 5-equivalent testing like every other
        // placeholder threshold in this codebase.
        const val TOMBSTONE_HORIZON_NS_DEFAULT = 10L * 60 * 1_000_000_000L

        // Defense-in-depth cap — see maxLevelsPerSymbolSide kdoc. 64 is
        // generous headroom over the ~10/side that actually arrives today
        // (QuoteNormalizer -> DepthBookCache default), so it should never
        // trigger in normal operation; it exists purely as a backstop.
        const val MAX_LEVELS_PER_SYMBOL_SIDE_DEFAULT = 64
    }
}
