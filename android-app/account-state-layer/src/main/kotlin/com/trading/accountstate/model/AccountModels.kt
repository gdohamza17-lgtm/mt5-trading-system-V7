package com.trading.accountstate.model

/**
 * Owner: Account State Layer — this is the PRODUCER of these types, per the
 * same "producer owns the contract" convention used for MarketState in
 * Engine 2. Engine 3 (Decision) and Engine 4 (Execution) both import these
 * from here; neither defines its own copy.
 */
data class AccountState(
    val balance: Double,
    val equity: Double,
    val freeMargin: Double,
    val marginLevelPercent: Double?,
    val asOfMs: Long // when this snapshot was last updated — lets consumers judge staleness
)

enum class TradeDirection { BUY, SELL }

data class PositionState(
    val positionId: String,
    val symbol: String,
    val direction: TradeDirection,
    val lot: Double,
    val entryPrice: Double,
    val currentPnl: Double,
    val gridLevel: Int,
    // P1-3 fix: mirrors AccountState.asOfMs exactly, one level down (per
    // position instead of per account). Lets PositionStore reject a
    // same/older event the same way AccountStateStore already does.
    val lastEventAtMs: Long
)

/** Aggregated view of the current basket for one symbol — derived from open PositionStates, never stored independently. */
data class GridState(
    val symbol: String,
    val direction: TradeDirection?, // null if no open basket
    val layerCount: Int,
    val averageEntryPrice: Double,
    val totalLot: Double,
    val basketPnl: Double,
    val lastLayerPrice: Double?
)
