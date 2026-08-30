package com.trading.engine3.model

/**
 * NOTE: AccountState / PositionState / GridState / TradeDirection are
 * DELIBERATELY NOT defined in this file anymore. Per the "producer owns the
 * contract" convention (same one used for MarketState in Engine 2), those
 * types are now owned by the Account State Layer (com.trading.accountstate.model)
 * since that's the layer that actually PRODUCES them from critical events.
 * Engine 3 only ever imports and reads them — see RiskEngine.kt / GridEngine.kt
 * / ExitEngine.kt / DecisionEngine.kt for the import.
 *
 * This file now holds ONLY what Engine 3 itself owns: its own risk
 * configuration, which is an input Engine 3's operator sets deliberately,
 * not something any other layer produces.
 */

/**
 * Risk configuration — the constraints Decision must respect. These are
 * INPUTS the user/operator sets deliberately, not values Engine 3 invents.
 */
data class RiskConfig(
    val riskPercentPerTrade: Double = 0.5,   // % of equity risked per new layer — PLACEHOLDER DEFAULT, confirm with user
    val maxLayers: Int = 10,
    val maxBasketRiskPercent: Double = 15.0, // max % of equity the whole basket may risk
    val maxExposureLots: Double = 5.0,
    val minMarginLevelPercent: Double = 150.0,
    val minLayerDistancePriceUnits: Double = 0.5, // must be tuned per-symbol (see Engine 2 caveats on volatility)
    val minConfidenceToEnter: Double = 0.4,
    val minConfidenceToAddLayer: Double = 0.5
)
