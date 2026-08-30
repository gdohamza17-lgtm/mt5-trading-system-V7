package com.trading.engine1.symbols

import java.util.concurrent.ConcurrentHashMap

/**
 * Owner: Engine 1 (Receiving) — the ONLY place in the whole system that
 * knows cTrader's numeric symbolId. Populated once per session via
 * ProtoOASymbolsListReq/Res (sent right after Account Auth succeeds, before
 * any subscription), then used to translate every subsequent symbolId on
 * the wire (SpotEvent, DepthEvent) into a symbolName string BEFORE the
 * event crosses Bridge 2 into Engine 2/QuoteNormalizer.
 *
 * DESIGN DECISION (per audit discussion): symbolId does NOT propagate past
 * Engine 1/2's normalization boundary. Engine 2, Engine 3, Engine 4, the
 * Bridge Service, and the MT5 EA all use symbolName strings (e.g.
 * "XAUUSD") exclusively — because MT5 itself only understands string
 * symbol names, not cTrader's numeric IDs. Keeping symbolId contained here
 * avoids a much larger refactor across engines that don't need to know it
 * exists.
 */
class SymbolRegistry {
    private val idToName = ConcurrentHashMap<Long, String>()
    private val nameToId = ConcurrentHashMap<String, Long>()

    /** Called once per (id, name) pair while processing ProtoOASymbolsListRes. */
    fun register(symbolId: Long, symbolName: String) {
        idToName[symbolId] = symbolName
        nameToId[symbolName] = symbolId
    }

    fun nameFor(symbolId: Long): String? = idToName[symbolId]

    fun idFor(symbolName: String): Long? = nameToId[symbolName]

    /** True once at least one ProtoOASymbolsListRes has been processed. */
    fun isPopulated(): Boolean = idToName.isNotEmpty()

    fun knownSymbolCount(): Int = idToName.size
}
