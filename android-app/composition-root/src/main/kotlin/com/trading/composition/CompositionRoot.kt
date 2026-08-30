package com.trading.composition

import com.trading.engine1.Engine1Bootstrap
import com.trading.engine1.core.EventBus
import com.trading.engine2.depth.PriceLevelTracker
import com.trading.engine2.dom.DomEngine
import com.trading.engine2.flow.FlowEngine
import com.trading.engine2.flow.FlowZoneResponseTracker
import com.trading.engine2.liquidity.LiquidityEngine
import com.trading.engine2.microstructure.DepthAdjustedOfiCalculator
import com.trading.engine2.microstructure.MicropriceEngine
import com.trading.engine2.microstructure.MicrostructureFusionConfig
import com.trading.engine2.microstructure.MicrostructureFusionEngine
import com.trading.engine2.microstructure.OrderFlowImbalanceEngine
import com.trading.engine2.microstructure.QueueImbalanceEngine
import com.trading.engine2.model.MarketEvent
import com.trading.engine2.normalize.DepthBookCache
import com.trading.engine2.normalize.FreshnessGuard
import com.trading.engine2.normalize.QuoteNormalizer
import com.trading.engine2.normalize.SequenceTracker
import com.trading.engine2.normalize.SymbolRegistry
import com.trading.engine2.normalize.SymbolState
import com.trading.engine2.zones.AbsorptionDetector
import com.trading.engine2.zones.LiquidityZoneEngine
import com.trading.engine2.zones.SweepDetector
import com.trading.engine2.zones.WallClassifier
import com.trading.engine2.zones.ZoneStatus
import com.trading.engine2.zones.ReplenishmentTracker
import com.trading.engine3.entry.CampaignTracker
import com.trading.engine3.entry.EntryQualityScoreEngine
import com.trading.engine3.entry.EntryTimingStateMachine
import com.trading.engine3.entry.EvidenceSnapshot
import com.trading.engine3.entry.ExecutionFeasibilityGate
import com.trading.engine3.entry.HardVetoChecker
import com.trading.engine3.entry.OpportunityDetector
import com.trading.engine3.entry.RiskInterfaceBuilder
import com.trading.engine3.exitintel.ExitConfluenceEngine
import com.trading.engine3.exitintel.ExitDecisionEngine
import com.trading.engine3.exitintel.ProfitProtectionEngine
import com.trading.engine3.exitintel.ThesisHealthEngine
import com.trading.engine3.risk.DynamicLotSizer
import com.trading.engine3.risk.HardRiskVetoChecker
import com.trading.engine3.risk.LayerDecisionEngine
import com.trading.engine3.risk.PositionConstructionPlanner
import com.trading.engine3.risk.RiskAllocationMapper
import com.trading.engine3.risk.RiskBudgetController
import com.trading.engine3.risk.RiskRecalculator
import com.trading.accountstate.AccountStateLayer
import com.trading.engine4.transport.Mt5BridgeClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Instrumentation only (this round's ask): the raw per-source ages
 * relative to the current decision moment, plus the max spread across
 * the five signed microstructure sources -- for a future calibration
 * harness to collect against real XAUUSD replay data. Never used to gate
 * any decision itself; purely observational. Null fields mean that
 * source's cache was never populated (no QuoteTick processed yet).
 */
/** What to do with a held RiskBudgetController reservation after a
 * dispatched command's outcome is known (or isn't). See
 * CompositionRoot.classifyExecutionOutcome. */
enum class ExecutionOutcomeAction { KEEP_RESERVATION, RELEASE_RESERVATION, KEEP_UNRESOLVED }

data class MicrostructureSnapshotDiagnostics(
    val nowNs: Long,
    val ofiAgeNs: Long?,
    val queueImbalanceAgeNs: Long?,
    val depthAdjustedOfiAgeNs: Long?,
    val flowAgeNs: Long?,
    val micropriceAgeNs: Long?,
    /** max(timestamps) - min(timestamps) across whichever of the five are
     * present; null unless all five are present. In the CURRENT
     * architecture (all five cached from the same onQuoteTick call) this
     * is always 0 when non-null -- see the calibration-harness spec doc
     * for why the field still exists despite that. */
    val spreadAcrossSourcesNs: Long?
)

/**
 * Owner: Composition Root (Phase H20)
 *
 * WIRING ONLY — per explicit instruction, this class recomputes NOTHING.
 * Every number/decision it produces is delegated verbatim to the engines
 * built across Phase A-G. Its entire job is: own one instance of each
 * stateful engine, subscribe to [EventBus.market], and call each stage in
 * the documented order for every event, in the exact sequence dictated by
 * ownership/dependency (e.g. LiquidityZoneEngine reads [PriceLevelTracker]
 * AFTER DomEngine has updated it this same tick — see Phase A/B kdocs on
 * that exact ordering requirement).
 *
 * PATH (matches the requested pipeline exactly):
 *   cTrader Open API -> Engine1 -> EventBus.market -> QuoteNormalizer ->
 *   DepthBook -> [A: PriceLevelTracker/DomEngine] -> [B: LiquidityZoneEngine/
 *   WallClassifier] -> [C: SweepDetector/AbsorptionDetector/
 *   ReplenishmentTracker] -> [D: OFI/QueueImbalance/DepthAdjustedOFI/
 *   Microprice/Flow/MicrostructureFusion] -> [E: OpportunityDetector/
 *   EntryConfluence/timing/feasibility] -> [F: RiskBudget/DynamicLotSizer/
 *   LayerDecision] -> [G: ThesisHealth/ExitConfluence/ExitDecision] ->
 *   ExecutionCommand -> Engine4 (Mt5BridgeClient) -> Python Bridge -> MT5 EA.
 *
 * EXPLICIT, HONEST GAPS (per H23's requirement not to hide anything):
 * these are wiring TODOs this class deliberately leaves as constructor
 * parameters rather than inventing values for, because inventing them here
 * would be exactly the kind of "unsafe default" the whole project has
 * refused to do since the original forensic audit:
 *   1. [ContractSpecs] per symbol — this class receives a PROVIDER function,
 *      it does not fetch ProtoOASymbolByIdReq itself (Engine1 doesn't
 *      implement that fetch yet — Phase A's original finding, still open).
 *   2. [configuredMaxRiskBudget] — an operator-supplied number (F1), not
 *      derived here.
 *   3. Account/position state feedback — RESOLVED this pass for the
 *      fields that have one: [accountStateLayer] (read-only; CompositionRoot
 *      never ingests into it, only reads .accountState()/.gridState() —
 *      AccountStateLayer/MT5 remain the single source of truth). Still
 *      open: [hasUnresolvedPositionState] has no real feedback loop yet
 *      (see [pendingCommandBaskets] kdoc below) — permanently fails
 *      closed until an external caller wires [reportCommandResolution].
 *
 * P0-3 STATUS (see chat history for the full history this was derived
 * from): the chain below is REAL and reachable all the way through
 * LayerDecisionEngine.decide(). expectedEdge (opposing-zone distance),
 * distanceTriggerMet (priceEnteredZone adapter), and the real risk-veto
 * inputs (Gate 1) are all resolved. The ONE remaining gate,
 * microstructureAligned, is implemented and tested
 * (see [computeMicrostructureAligned]) but requires
 * [maxSynchronizationWindowNs] -- an empirical calibration parameter this
 * class deliberately does NOT default. When null (uncalibrated, the
 * default), microstructureAligned fails closed (always false), so
 * LayerDecisionEngine.decide() can never return ADD until a real,
 * calibrated window is supplied here -- not a silent default, an explicit
 * fail-closed state. ExecutionCommand construction and dispatch
 * (onExecutionCommand/mt5BridgeClient.sendCommand()) remain unbuilt --
 * decide()'s result is inspected/available but not yet acted on.
 */
class CompositionRoot(
    private val engine1Bootstrap: Engine1Bootstrap,
    private val eventBus: EventBus,
    private val symbolRegistry: SymbolRegistry,
    private val contractSpecsProvider: (symbol: String) -> com.trading.engine3.risk.ContractSpecs?,
    private val configuredMaxRiskBudget: Double,
    private val mt5BridgeClient: Mt5BridgeClient,
    private val onExecutionCommand: (symbol: String, command: com.trading.engine3.model.ExecutionCommand) -> Unit,
    /** Read-only. CompositionRoot calls only .accountState()/.gridState() —
     * it never ingests events into this layer, so MT5/account state has
     * exactly one path in: real events -> AccountStateLayer -> here. */
    private val accountStateLayer: AccountStateLayer,
    /**
     * Gate 1 fix: the operator-set risk config that already existed
     * (com.trading.engine3.model.RiskConfig, own kdoc: "INPUTS the
     * user/operator sets deliberately, not values Engine 3 invents") but
     * was never a CompositionRoot dependency before now -- maxExposureLots
     * and maxBasketRiskPercent were REAL, already-specified values sitting
     * unused while this class fed HardRiskVetoChecker disabled placeholders
     * instead. Not a new config concept; finally wiring an existing one in.
     */
    private val riskConfig: com.trading.engine3.model.RiskConfig,
    /**
     * Empirical calibration parameter for microstructureAligned's
     * synchronization check (see [computeMicrostructureAligned]).
     * Deliberately nullable with NO default beyond null: null means
     * "not yet calibrated," and microstructureAligned fails closed in
     * that state. Only a value derived from real XAUUSD replay data
     * (see the calibration-harness specification, chat history) should
     * ever be supplied here -- never an invented number.
     */
    private val maxSynchronizationWindowNs: Long? = null,
    /**
     * Instrumentation only, per this round's ask: fired once per
     * evaluation with the raw per-source ages relative to the decision
     * moment, for a future calibration harness to collect. Never
     * influences any decision -- purely observational.
     */
    private val onMicrostructureSnapshot: ((MicrostructureSnapshotDiagnostics) -> Unit)? = null
) {
    // --- Engine 2 (one instance per symbol would be more correct for a
    // multi-symbol deployment; this composition root is intentionally
    // single-symbol-first, matching Engine1Bootstrap's current default
    // symbol list of ["XAUUSD"] — multi-symbol fan-out is a straightforward
    // extension (map keyed by symbol) but out of scope for this pass). ---
    private val freshnessGuard = FreshnessGuard()
    private val sequenceTracker = SequenceTracker()
    private val symbolState = SymbolState()
    private val depthBookCache = DepthBookCache()
    private val quoteNormalizer = QuoteNormalizer(freshnessGuard, sequenceTracker, symbolRegistry, symbolState, depthBookCache)

    private val priceLevelTracker = PriceLevelTracker()
    private val domEngine = DomEngine(priceLevelTracker = priceLevelTracker)

    private val zoneWidth = 0.5 // placeholder — see Phase B kdoc, needs Replay calibration / ContractSpecs-derived value eventually
    private val liquidityZoneEngine = LiquidityZoneEngine(zoneWidth = zoneWidth)
    private val wallClassifier = WallClassifier(wallMinPeakVolume = 3.0)
    private val sweepDetector = SweepDetector(zoneWidth = zoneWidth)
    private val absorptionDetector = AbsorptionDetector(
        minVolumeForConsideration = 2.0, minDurationNs = 1_000_000_000L,
        strongDisplacementPerVolumeThreshold = 0.5, weakDisplacementPerVolumeThreshold = 0.1
    )
    private val replenishmentTracker = ReplenishmentTracker()
    private val liquidityEngine = LiquidityEngine(
        zoneEngine = liquidityZoneEngine, priceLevelTracker = priceLevelTracker, wallClassifier = wallClassifier,
        sweepDetector = sweepDetector, absorptionDetector = absorptionDetector, replenishmentTracker = replenishmentTracker
    )

    private val ofiEngine = OrderFlowImbalanceEngine()
    private val queueImbalanceEngine = QueueImbalanceEngine()
    private val depthAdjustedOfiCalculator = DepthAdjustedOfiCalculator()
    private val micropriceEngine = MicropriceEngine()
    private val flowEngine = FlowEngine()
    private val flowZoneResponseTracker = FlowZoneResponseTracker()
    private val fusionEngine = MicrostructureFusionEngine(MicrostructureFusionConfig(enableProvisionalFusion = false))

    // --- Engine 3 ---
    private val opportunityDetector = OpportunityDetector()
    private val confluenceEngine = EntryQualityScoreEngine()
    private val entryVetoChecker = HardVetoChecker()
    private val timingStateMachine = EntryTimingStateMachine()
    private val campaignTracker = CampaignTracker()
    private val feasibilityGate = ExecutionFeasibilityGate()
    private val riskInterfaceBuilder = RiskInterfaceBuilder()

    private val riskBudgetController = RiskBudgetController(configuredMaxRiskBudget)
    private val riskAllocationMapper = RiskAllocationMapper()
    // P0-2 APPROVED: reduction-fraction owner for the live REDUCE dispatch
    // path (see computeReductionLotsFromExposureFraction()'s kdoc). Config
    // left at its own class defaults deliberately -- those are the exact
    // PROVISIONAL, pending-Replay-calibration values PartialCloseConfig's
    // own kdoc documents; this composition does not re-tune or re-justify
    // them.
    private val partialCloseCalculator = com.trading.engine3.exitintel.PartialCloseCalculator()
    private val lotSizer = DynamicLotSizer()
    private val riskVetoChecker = HardRiskVetoChecker()
    private val positionPlanner = PositionConstructionPlanner()
    private val layerDecisionEngine = LayerDecisionEngine(riskBudgetController)
    private val riskRecalculator = RiskRecalculator()

    private val thesisHealthEngine = ThesisHealthEngine()
    private val exitConfluenceEngine = ExitConfluenceEngine()
    private val exitDecisionEngine = ExitDecisionEngine()
    private val profitProtectionEngine = ProfitProtectionEngine()

    private val scope = CoroutineScope(SupervisorJob())
    private val clock: com.trading.engine1.core.Clock = com.trading.engine1.core.SystemClock()

    // --- P0-3 bookkeeping additions (see class kdoc). Both are pure
    // in-memory bookkeeping, bounded by the number of live baskets/symbols
    // (inherently small — this is not an unbounded cache). Neither
    // invents a value; both fail closed when they don't have real data. ---

    /** Latest per-tick microstructure state, cached so evaluateOpportunities
     * (triggered by DepthUpdate, a DIFFERENT event stream than QuoteTick)
     * can read "the engines' latest state" -- exactly what onQuoteTick's
     * own pre-existing comment already said this class does, but never
     * actually stored anywhere until now. Null until at least one
     * QuoteTick has been processed for this symbol (single-symbol-first,
     * per this class's existing documented scope). */
    private var latestOfi: com.trading.engine2.microstructure.OfiState? = null
    private var latestOfiAtNs: Long? = null
    private var latestQueueImbalance: com.trading.engine2.microstructure.QueueImbalanceState? = null
    private var latestQueueImbalanceAtNs: Long? = null
    private var latestDepthAdjustedOfi: com.trading.engine2.microstructure.DepthAdjustedOfi? = null
    private var latestDepthAdjustedOfiAtNs: Long? = null
    private var latestMicroprice: com.trading.engine2.microstructure.MicropriceState? = null
    private var latestMicropriceAtNs: Long? = null
    private var latestFlow: com.trading.engine2.flow.FlowState? = null
    private var latestFlowAtNs: Long? = null

    /**
     * B — entryQualityAtOrigin bookkeeping (user-approved). Set once, the
     * moment a campaign/basket's FIRST successful confluence evaluation
     * happens; read by ThesisHealthEngine later to judge whether the
     * thesis that justified opening the basket still holds. Cleared when
     * [CampaignTracker] no longer reports that campaignId as an existing
     * campaign (i.e. the basket is fully closed) -- checked opportunistically
     * on each evaluation rather than via a separate close callback, since
     * CampaignTracker is already the source of truth for campaign identity.
     * NOT recomputed from current state -- exactly per instruction, this
     * is the ORIGIN snapshot, held fixed until the basket closes.
     * Bounded: one entry per live campaignId, campaigns are inherently few.
     */
    private val entryQualityAtOrigin = mutableMapOf<String, Double>()

    /**
     * B — in-flight command tracking (user-approved design (b): passive
     * bookkeeping only, CompositionRoot does NOT call
     * mt5BridgeClient.sendCommand() itself, to avoid double-dispatching a
     * real trade alongside whatever external caller already owns
     * [onExecutionCommand]'s actual send). A basketId enters this set the
     * moment [onExecutionCommand] fires for it, and is REMOVED ONLY by an
     * explicit call to [reportCommandResolution] with resolved=true --
     * never by a timeout, per instruction ("لا تستخدم timeout وحده
     * كإثبات resolution"). Until an external caller is wired to call
     * [reportCommandResolution], every basketId that ever gets a command
     * sent stays in here forever -- this is a disclosed, deliberate
     * fail-closed gap, not a bug: see class kdoc "P0-3 STATUS".
     */
    private val pendingCommandBaskets = mutableSetOf<String>()

    /** External feedback hook: whatever actually owns the real
     * sendCommand()/acknowledgement loop (outside this repo, see class
     * kdoc) must call this once a command's outcome is GENUINELY known --
     * a real FILLED/REJECTED/PARTIAL_FILL, or a confirmed
     * queryCommandStatus() reconciliation. Never call this on a bare
     * timeout. */
    fun reportCommandResolution(basketId: String, resolved: Boolean) {
        if (resolved) pendingCommandBaskets.remove(basketId)
    }

    /**
     * zoneId tracking (this round, user-approved): CompositionRoot-local,
     * not a PositionState/CriticalEvent model change -- MT5 has no concept
     * of "zones" (an Engine2-internal, client-side-only idea), so this can
     * never travel through the wire/bridge round-trip. Populated the
     * moment a real fill is confirmed (brokerTicketId known), using the
     * exact same "$symbol:$side:$lowerPrice" identity convention
     * AbsorptionDetector/ReplenishmentTracker already use internally for
     * zone identity -- not a new ID scheme.
     */
    private val positionZoneId = mutableMapOf<String, String>()
    /** Same population point as positionZoneId, keyed by basketId instead
     * of positionId -- gives evaluateExit() the most recent zone
     * associated with a basket without needing direct PositionStore
     * access (CompositionRoot only holds AccountStateLayer's read-only
     * accountState()/gridState(), by design -- see class kdoc). */
    private val basketLastZoneId = mutableMapOf<String, String>()

    /**
     * Small execution-failure tracker (this round, user-approved, minimal
     * per instruction): presence of an entry means "this basket's most
     * recent dispatched command failed/was rejected and hasn't been
     * superseded by a successful one yet." No time-decay window (which
     * would itself be an invented threshold) -- cleared only by an
     * explicit successful dispatch for that basket, never by elapsed time.
     */
    private val recentExecutionFailure = mutableSetOf<String>()

    /**
     * Starts the whole pipeline: begins Engine1, then collects
     * [EventBus.market] for the pipeline's lifetime. Each event is
     * processed synchronously within the collector — the same
     * single-threaded-per-symbol assumption every Phase A-G engine already
     * relies on (their internal maps are not thread-safe against concurrent
     * calls for the same symbol, by design, to avoid lock overhead in the
     * hot path).
     */
    fun start(useLiveHost: Boolean, symbols: List<String> = listOf("XAUUSD")) {
        // P0-1 fix: pass THIS instance's eventBus into Engine1Bootstrap so
        // Engine1's publisher and this class's collector share one bus —
        // previously Engine1Bootstrap silently built its own internal
        // EventBus and this call site never gave it a way to use ours.
        engine1Bootstrap.start(useLiveHost, symbols, eventBus)
        scope.launch {
            eventBus.market.collect { raw ->
                onRawEvent(raw)
            }
        }
    }

    private suspend fun onRawEvent(raw: com.trading.engine1.core.RawWireEvent) {
        // QuoteNormalizer's exact decode/normalize entry point is Engine1's
        // RawWireEvent -> MarketEvent boundary (Bridge 2, per MarketEvent.kt's
        // own contract comment) — this call is the ONE place RawWireEvent is
        // ever touched outside Engine1, matching that contract exactly.
        val marketEvent = quoteNormalizer.normalize(raw, clock.nowMs()) ?: return
        when (marketEvent) {
            is MarketEvent.QuoteTick -> onQuoteTick(marketEvent)
            is MarketEvent.DepthUpdate -> onDepthUpdate(marketEvent)
        }
    }

    private suspend fun onDepthUpdate(event: MarketEvent.DepthUpdate) {
        // DomEngine MUST run first — it owns the PriceLevelTracker.onDepthUpdate()
        // mutation; LiquidityEngine only READS from PriceLevelTracker via
        // snapshotAll() afterward (see LiquidityZoneEngine's kdoc on this
        // exact ordering requirement, established in Phase B).
        val domState = domEngine.onDepthUpdate(event)
        val bestBid = event.bidLevels.firstOrNull()?.price ?: return
        val bestAsk = event.askLevels.firstOrNull()?.price ?: return
        val liquidityState = liquidityEngine.onDepthUpdate(event, bestBid, bestAsk)

        // Feed Flow x Zone correlation (Phase D2) with any fresh zone evidence this update produced.
        for (zone in liquidityState.zones) {
            flowZoneResponseTracker.onZoneEvidence(zone, event.envelope.receivedAtNs)
        }

        evaluateOpportunities(event.symbol, domState, liquidityState, bestBid, bestAsk, event.envelope.receivedAtNs, event.envelope.receivedAtMs)
        evaluateExit(event.symbol, domState, liquidityState, event.envelope.receivedAtNs, event.envelope.receivedAtMs)
    }

    private fun onQuoteTick(event: MarketEvent.QuoteTick) {
        val ofiState = ofiEngine.onQuoteTick(event)
        val queueImbalanceState = queueImbalanceEngine.onQuoteTick(event)
        val depthAdjustedOfi = depthAdjustedOfiCalculator.compute(ofiState.rawSum, availableDepth = event.bidVolume + event.askVolume)
        val micropriceState = micropriceEngine.onQuoteTick(event)
        val flowState = flowEngine.onQuoteTick(event)
        flowZoneResponseTracker.onFlowUpdate(event.symbol, flowState, event.envelope.receivedAtNs)

        // P0-3 fix: these used to be computed and discarded every tick.
        // evaluateOpportunities() (triggered by DepthUpdate, a separate
        // event stream) needs "the engines' latest state" -- this cache IS
        // that latest state, exactly as this comment already promised
        // before any of it was actually stored anywhere.
        latestOfi = ofiState
        latestOfiAtNs = event.envelope.receivedAtNs
        latestQueueImbalance = queueImbalanceState
        latestQueueImbalanceAtNs = event.envelope.receivedAtNs
        latestDepthAdjustedOfi = depthAdjustedOfi
        latestDepthAdjustedOfiAtNs = event.envelope.receivedAtNs
        latestMicroprice = micropriceState
        latestMicropriceAtNs = event.envelope.receivedAtNs
        latestFlow = flowState
        latestFlowAtNs = event.envelope.receivedAtNs
    }

    /**
     * The actual A-G decision chain — called once per DepthUpdate (the
     * natural cadence zones change at), reading the LATEST already-computed
     * state from every Engine2/D engine rather than recomputing anything.
     *
     * P0-2 fix: bestBid/bestAsk are now the REAL values [onDepthUpdate]
     * already derived from the top of book (event.bidLevels/askLevels)
     * one call up — this used to hardcode 0.0/0.0 here instead of
     * threading them through, which is exactly the "placeholder market
     * price" pattern the audit forbids in a production decision path.
     * NO_TRADE (skip this zone) on non-positive bid/ask or a crossed/
     * inverted book, rather than let OpportunityDetector reason about an
     * invalid price.
     *
     * P0-3: chain now runs for real through DynamicLotSizer.computeLot().
     * It deliberately stops there — see class kdoc "P0-3 STATUS" for why
     * ExecutionFeasibilityGate onward cannot be reached honestly yet.
     */
    private suspend fun evaluateOpportunities(symbol: String, domState: com.trading.engine2.dom.DomState, liquidityState: com.trading.engine2.liquidity.LiquidityState, bestBid: Double, bestAsk: Double, nowNs: Long, eventReceivedAtMs: Long) {
        if (bestBid <= 0.0 || bestAsk <= 0.0 || bestBid >= bestAsk) {
            return // NO_TRADE: invalid/crossed top of book -- never hand a bad price to OpportunityDetector
        }
        for (zone in liquidityState.zones) {
            val detection = opportunityDetector.detect(symbol, zone, bestBid = bestBid, bestAsk = bestAsk, nowNs = nowNs)
            val opportunity = detection.opportunity ?: continue
            val direction = opportunity.direction ?: continue

            val campaignAssignment = campaignTracker.assignCampaign(symbol, direction, zone.lowerPrice, nowNs)
            timingStateMachine.startSession(opportunity.opportunityId, nowNs, opportunity.expiresAtNs, maxTriggerAgeNs = 30_000_000_000L)

            // --- P0-3: mechanical-only EvidenceSnapshot (see the P0-3
            // blocker matrix). Every field here is either a direct 1:1
            // read of an existing value, or a formula that already exists
            // and is documented elsewhere in this codebase (fuse()'s
            // computeMicropriceBias/classifyReplenishment). Everything
            // else is left null -- MISSING evidence, never guessed. ---
            val ofi = latestOfi
            val queueImbalance = latestQueueImbalance
            val depthAdjustedOfi = latestDepthAdjustedOfi
            val flow = latestFlow
            val microprice = latestMicroprice
            val fusion = if (ofi != null && queueImbalance != null && depthAdjustedOfi != null && flow != null && microprice != null) {
                fusionEngine.fuse(symbol, nowNs, domState.imbalance, queueImbalance, ofi, depthAdjustedOfi, flow, microprice, relevantZone = zone)
            } else null // no QuoteTick processed yet for this symbol -- genuinely missing, not fabricated

            val evidence = buildMechanicalEvidenceSnapshot(zone, fusion, ofi, queueImbalance, depthAdjustedOfi, flow, freshnessGuard.isFreshDepth(eventReceivedAtMs, clock.nowMs()))

            val confluence = confluenceEngine.evaluate(symbol, direction, evidence)

            // entryQualityAtOrigin bookkeeping (P0-3, user-approved design):
            // set once, the FIRST time this campaignId is seen, never
            // recomputed afterward. Cleared when CampaignTracker no longer
            // reports this campaign as live (basket fully closed).
            if (campaignAssignment.isNewCampaign) {
                entryQualityAtOrigin[campaignAssignment.campaignId] = confluence.qualityScore.score
            }

            val riskInterfaceInfo = riskInterfaceBuilder.build(opportunity, confluence)
            val allocation = riskAllocationMapper.mapToAllocationFraction(riskInterfaceInfo.confidence)
            val riskAmount = allocation.allocationFraction * configuredMaxRiskBudget // both already in the same deposit-currency units, per each class's own doc

            val specs = contractSpecsProvider(symbol) ?: continue // NO_TRADE: no real ContractSpecs source for this symbol
            val lotResult = lotSizer.computeLot(riskAmount, specs) // NOTE: known P1-1 gap (no invalidation-distance term) -- unchanged, not touched by this pass
            if (lotResult !is com.trading.engine3.risk.LotSizingResult.Valid) continue // NO_TRADE

            // --- expectedEdge (this round's fix): resolved as "distance to
            // the nearest valid OPPOSING liquidity zone ahead of the decision
            // price" -- selection rule reused verbatim from
            // OpportunityDetector's own existing eligibility criteria
            // (OPPOSING_ZONE_ELIGIBLE_STATUSES / minZoneStrengthForOpportunity),
            // NOT a new threshold. distanceToMarket is an existing,
            // already-computed, already-signed field (>0 = ahead of price) --
            // no new geometry invented. See buildOpposingZoneEdge below. ---
            val decisionPrice = if (direction == com.trading.accountstate.model.TradeDirection.BUY) bestAsk else bestBid
            // decisionTimestamp plumbing is intentionally NOT added yet:
            // there is nowhere real to carry it to. ExecutionCommand
            // doesn't have a decisionPrice/decisionTimestamp field, and no
            // command is constructed this round anyway (see STOP HERE
            // below) -- adding an unused local would be inert scaffolding,
            // not real plumbing. Revisit once LayerDecisionEngine unblocks
            // and an actual ExecutionCommand gets built downstream of this
            // point.
            val opposingSide = if (direction == com.trading.accountstate.model.TradeDirection.BUY) com.trading.engine2.depth.PriceLevelTracker.Side.ASK else com.trading.engine2.depth.PriceLevelTracker.Side.BID
            val expectedEdge = buildOpposingZoneEdge(liquidityState.zones, opposingSide, opportunityDetector)
                ?: continue // NO_TRADE: no eligible opposing zone ahead of price -- nothing to measure remaining opportunity against

            val feasibility = feasibilityGate.evaluate(
                com.trading.engine3.entry.ExecutionFeasibilityInputs(
                    currentSpread = domState.spread,
                    availableLiquidityAtBest = domState.bidVolume.coerceAtMost(domState.askVolume),
                    intendedVolume = lotResult.lot,
                    expectedEdge = expectedEdge,
                    currentPrice = decisionPrice
                )
            )

            // --- Real account state, read for the first time this session
            // (accountStateLayer was wired into the constructor in an
            // earlier P0-3 round but never consumed until now). Fail-closed
            // exactly like every other missing-data case in this file:
            // asOfMs <= 0 (AccountStateStore's own "never got real data"
            // sentinel) -> NO_TRADE, no fallback. ---
            val account = accountStateLayer.accountState()
            if (account.asOfMs <= 0L) continue // NO_TRADE: no real account snapshot has ever arrived
            val grid = accountStateLayer.gridState(symbol, direction) // P0-3 fix: this basket's own direction only, never blended with the opposite direction's exposure

            val riskVeto = riskVetoChecker.check(
                com.trading.engine3.risk.RiskVetoInputs(
                    contractSpecs = specs,
                    availableMargin = account.freeMargin,
                    requiredMargin = lotResult.marginRequired,
                    // Portfolio-level exposure fix (this round): audited
                    // and confirmed from source that maxExposureLots is an
                    // account/portfolio-wide cap (RiskEngine.checkGate()'s
                    // own "Total exposure" wording; HardRiskVetoChecker's
                    // own "capital/account-level" framing; RiskConfig's
                    // sibling maxBasketRiskPercent is the one explicitly
                    // qualified "the whole basket" -- this field isn't).
                    // BUY exposure + SELL exposure <= maxExposureLots, not
                    // each direction independently. totalExposureLots()
                    // sums across BOTH directions for this ONE cap only --
                    // deliberately NOT grid.totalLot (which stays
                    // direction-scoped for every basket-level decision
                    // below, e.g. computeBasketRiskPercent(account, grid)
                    // and LayerDecisionEngine's currentExposureLots, both
                    // unchanged and both correctly per-direction/basket-
                    // scoped or non-decisional -- see the chat report).
                    currentExposureLots = accountStateLayer.totalExposureLots(symbol),
                    // Gate 1 fix: RiskConfig.maxExposureLots is the real,
                    // already-existing, operator-set portfolio limit
                    // (default 5.0) -- not a broker per-order limit.
                    maxExposureLots = riskConfig.maxExposureLots,
                    // Gate 1 fix: computeBasketRiskPercent() is RiskEngine's
                    // own existing formula, extracted verbatim (only
                    // floating LOSS counts as risk) -- basketPnl/equity are
                    // both already-real values from accountStateLayer, no
                    // new formula invented.
                    basketRiskPercent = com.trading.engine3.risk.RiskEngine.computeBasketRiskPercent(account, grid),
                    maxBasketRiskPercent = riskConfig.maxBasketRiskPercent,
                    executionFeasible = feasibility.feasible,
                    marketDataFresh = freshnessGuard.isFreshDepth(eventReceivedAtMs, clock.nowMs()),
                    accountStateValid = true, // already gated above via asOfMs check
                    proposedVolume = lotResult.lot,
                    hasUnresolvedPositionState = campaignAssignment.campaignId in pendingCommandBaskets
                )
            )

            val veto = entryVetoChecker.check(
                com.trading.engine3.entry.VetoInputs(
                    marketDataFresh = freshnessGuard.isFreshDepth(eventReceivedAtMs, clock.nowMs()),
                    depthStateValid = true, // reaching this line already implies a valid DepthUpdate was processed
                    zoneValid = zone.status in com.trading.engine3.entry.OpportunityDetector.OPPOSING_ZONE_ELIGIBLE_STATUSES,
                    currentSpread = domState.spread,
                    maxAcceptableSpread = Double.MAX_VALUE, // MISSING: no existing max-acceptable-spread source anywhere in this codebase -- see report; left permissive (never vetoes on this alone) rather than inventing a cutoff
                    availableLiquidity = domState.bidVolume.coerceAtMost(domState.askVolume),
                    minimumRequiredLiquidity = lotResult.lot,
                    contractSpecsValid = true, // specs came from contractSpecsProvider, already non-null
                    riskGatePassed = !riskVeto.vetoed,
                    confluence = confluence,
                    opportunityExpired = nowNs > opportunity.expiresAtNs,
                    executionFeasible = feasibility.feasible
                )
            )

            // --- HardVetoChecker (the final entry aggregator) runs for
            // real. If it vetoes, stop here -- NO_TRADE, never proceed to
            // LayerDecisionEngine on a vetoed evaluation. ---
            if (veto.vetoed) continue

            val distanceTriggerMet = computePriceEnteredZone(zone, direction, bestBid, bestAsk)

            val ages = MicrostructureSnapshotDiagnostics(
                nowNs = nowNs,
                ofiAgeNs = latestOfiAtNs?.let { nowNs - it },
                queueImbalanceAgeNs = latestQueueImbalanceAtNs?.let { nowNs - it },
                depthAdjustedOfiAgeNs = latestDepthAdjustedOfiAtNs?.let { nowNs - it },
                flowAgeNs = latestFlowAtNs?.let { nowNs - it },
                micropriceAgeNs = latestMicropriceAtNs?.let { nowNs - it },
                spreadAcrossSourcesNs = listOfNotNull(latestOfiAtNs, latestQueueImbalanceAtNs, latestDepthAdjustedOfiAtNs, latestFlowAtNs, latestMicropriceAtNs)
                    .let { if (it.size == 5) it.max() - it.min() else null }
            )
            onMicrostructureSnapshot?.invoke(ages)

            // microstructureAligned: fails closed (false) whenever
            // maxSynchronizationWindowNs is null (uncalibrated) -- see
            // class kdoc. This is the ONLY thing standing between this
            // line and a real ADD decision; it is not silently defaulted.
            val microstructureAligned = maxSynchronizationWindowNs?.let { window ->
                computeMicrostructureAligned(
                    direction, latestOfi, latestOfiAtNs, latestQueueImbalance, latestQueueImbalanceAtNs,
                    latestDepthAdjustedOfi, latestDepthAdjustedOfiAtNs, latestFlow, latestFlowAtNs,
                    fusion?.micropriceBias, latestMicropriceAtNs,
                    zone.wall?.reliabilityScore, zone.status, nowNs, window
                )
            } ?: false

            val originQuality = entryQualityAtOrigin[campaignAssignment.campaignId] ?: continue // NO_TRADE: no recorded origin quality for this campaign
            val thesisHealth = thesisHealthEngine.evaluate(campaignAssignment.campaignId, originQuality, confluence)
            // Reuses ExitDecisionEngine's own existing MODERATE-or-worse
            // cutoff (moderateOrWorse streak tracking) as the line between
            // "still valid enough to add" and "not" -- not a new threshold,
            // the same cutoff already used elsewhere in this exact class family.
            val thesisValid = thesisHealth.overallSeverity < com.trading.engine3.exitintel.DegradationSeverity.MODERATE

            val marginAvailable = account.freeMargin >= lotResult.marginRequired

            val decision = layerDecisionEngine.decide(
                com.trading.engine3.risk.LayerDecisionInputs(
                    distanceTriggerMet = distanceTriggerMet,
                    thesisValid = thesisValid,
                    entryConfluenceStillValid = confluence.qualityScore.minimumEvidenceMet,
                    microstructureAligned = microstructureAligned,
                    executionFeasible = feasibility.feasible,
                    marginAvailable = marginAvailable,
                    proposedRiskAmount = riskAmount,
                    basketId = campaignAssignment.campaignId,
                    accountEquity = account.equity,
                    currentExposureLots = grid.totalLot,
                    availableMargin = account.freeMargin,
                    nowNs = nowNs
                )
            )

            // --- ADD dispatch: LayerDecisionEngine.decide() already called
            // RiskBudgetController.reserve() successfully by the time
            // `decision.decision == ADD` is reachable here -- verified by
            // re-reading LayerDecisionEngine.decide()'s body: reserve() is
            // the LAST step before returning ADD, and ADD is returned ONLY
            // from ReservationResult.Reserved. This block never calls
            // reserve() again -- it only decides whether to KEEP or RELEASE
            // the reservation decide() already made, based on what actually
            // happens when the command is sent. ---
            if (decision.decision == com.trading.engine3.risk.LayerDecision.ADD) {
                val command = com.trading.engine3.model.ExecutionCommand.OpenPosition(
                    symbol = symbol,
                    direction = direction,
                    lot = lotResult.lot,
                    gridLevel = campaignAssignment.layerNumber,
                    reason = decision.reasons.joinToString("; "),
                    basketId = campaignAssignment.campaignId,
                    decisionPrice = decisionPrice
                )
                onExecutionCommand(symbol, command) // existing notification hook, preserved as-is -- observability only, not the dispatch mechanism

                if (!mt5BridgeClient.isConnected) {
                    // Nothing was sent -- release immediately, no exposure
                    // was ever created, holding the reservation would be
                    // pure phantom risk-budget consumption.
                    riskBudgetController.release(campaignAssignment.campaignId)
                } else {
                    pendingCommandBaskets.add(campaignAssignment.campaignId)
                    val result = try {
                        mt5BridgeClient.sendCommand(command)
                    } catch (e: IllegalStateException) {
                        null // disconnected between the isConnected check and the call -- treat exactly like the null/unknown case below
                    }
                    when (val outcome = classifyExecutionOutcome(result)) {
                        ExecutionOutcomeAction.KEEP_UNRESOLVED -> Unit // stays in pendingCommandBaskets, see class kdoc
                        ExecutionOutcomeAction.RELEASE_RESERVATION -> {
                            reportCommandResolution(campaignAssignment.campaignId, resolved = true)
                            riskBudgetController.release(campaignAssignment.campaignId)
                            recentExecutionFailure.add(campaignAssignment.campaignId) // this round: feeds executionOrAccountProblem
                        }
                        ExecutionOutcomeAction.KEEP_RESERVATION -> {
                            reportCommandResolution(campaignAssignment.campaignId, resolved = true)
                            recentExecutionFailure.remove(campaignAssignment.campaignId) // a real fill supersedes any prior failure
                            result?.brokerTicketId?.let { positionZoneId[it] = "${zone.symbol}:${zone.side}:${zone.lowerPrice}" }
                            basketLastZoneId[campaignAssignment.campaignId] = "${zone.symbol}:${zone.side}:${zone.lowerPrice}"
                        }
                    }
                }
            }

            // --- decision is fully computed and, for ADD, dispatched
            // through the real Mt5BridgeClient.sendCommand() path above.
            // Close-side is evaluated separately, per basket, in
            // evaluateExit() below -- called once per DepthUpdate,
            // alongside this function, not from inside it. ---
        }
    }

    /**
     * Close-side evaluation (this round): runs once per DepthUpdate for
     * any basket currently open on [symbol], per GridState (real,
     * accountStateLayer-sourced -- ground truth, not CampaignTracker's
     * own bookkeeping). Wires FOUR of the FIVE previously-unresolved
     * HardExitConditions fields using only existing strategy semantics
     * (see chat history for the full trace):
     *   - hardInvalidation: NOT wired this round -- see note below.
     *   - severeThesisReversal: computeSevereThesisReversal()
     *   - unacceptableRisk: computeUnacceptableRisk()
     *   - executionOrAccountProblem: computeExecutionOrAccountProblem()
     *   - staleDataUnverifiable: reuses freshnessGuard, same as everywhere else
     *   - zoneFailureWithStrongOpposingEvidence: computeZoneFailureWithStrongOpposingEvidence()
     * currentExecutionFeasible is explicitly `false` -- isolated per
     * instruction, NOT silently permissive. Verified by inspection that
     * ExitDecisionEngine.decide()'s current logic never reads
     * BasketExitContext.currentExecutionFeasible at all, so this has zero
     * effect on today's decision -- but the value itself is never a lie:
     * if that logic is ever extended to consume this field, `false` must
     * be revisited first, not silently inherited as if it meant something.
     *
     * hardInvalidation is NOT computed this round -- it needs the SAME
     * origin-zone lookup as zoneFailureWithStrongOpposingEvidence but a
     * different, not-yet-traced rule (this round's audit only covered the
     * five fields you listed); left `false` (fail-closed omission, not a
     * silent "never invalidated" claim) pending its own trace.
     *
     * Dispatch: FULL_CLOSE -> ExecutionCommand.CloseBasket, real, sent
     * through the same sendCommand() path as entry, reservation released
     * via riskBudgetController.release() (a closing basket's risk is
     * freed, matching P0-4's single-authority design). REDUCE is
     * evaluated and logged but NOT dispatched -- ExitDecisionResult
     * carries no fraction, and the only fraction-producing mechanism
     * (ProfitProtectionEngine) is a separate trigger, not REDUCE's own;
     * dispatching would mean inventing a fraction. See chat report.
     */
    /**
     * P0-3 fix (this round): outer per-symbol entry point, unchanged
     * signature/call site (still called once per DepthUpdate from
     * onDepthUpdate() below). BEFORE this round this function WAS the
     * exit-evaluation logic directly, reading a single collapsed
     * GridState via `accountStateLayer.gridState(symbol)` and deriving
     * `direction` from it (`grid.direction ?: return`) -- meaning only
     * ONE direction (whichever GridState arbitrarily reported) was ever
     * evaluated for exit/invalidation per tick, even when both a BUY and
     * a SELL basket were genuinely open on the same symbol. The other
     * direction's HARD_INVALIDATION, thesis health, everything in
     * ExitDecisionEngine -- never ran for it while hidden behind the
     * "reported" direction.
     *
     * AFTER this round: this function iterates every direction that
     * currently has an open basket for [symbol] (accountStateLayer.
     * activeDirections()) and evaluates each one independently and
     * completely through evaluateExitForDirection() below, which is the
     * exact previous logic, unaltered except for reading its
     * (symbol, direction)-scoped GridState instead of a collapsed one.
     * BUY and SELL, if both open, are now two separate, fully-independent
     * evaluations per tick -- neither can hide the other.
     */
    private suspend fun evaluateExit(symbol: String, domState: com.trading.engine2.dom.DomState, liquidityState: com.trading.engine2.liquidity.LiquidityState, nowNs: Long, eventReceivedAtMs: Long) {
        for (direction in accountStateLayer.activeDirections(symbol)) {
            evaluateExitForDirection(symbol, direction, domState, liquidityState, nowNs, eventReceivedAtMs)
        }
    }

    private suspend fun evaluateExitForDirection(symbol: String, direction: com.trading.accountstate.model.TradeDirection, domState: com.trading.engine2.dom.DomState, liquidityState: com.trading.engine2.liquidity.LiquidityState, nowNs: Long, eventReceivedAtMs: Long) {
        val grid = accountStateLayer.gridState(symbol, direction) // P0-3 fix: this basket's own direction only
        if (grid.layerCount <= 0) return // activeDirections() and gridState() are both point-in-time reads -- the basket may have fully closed between the two calls; that's fine, nothing to evaluate
        val basketId = campaignTracker.currentCampaignId(symbol, direction) ?: return // no tracked campaign -- can't correlate risk/thesis-origin, skip this tick
        val originQuality = entryQualityAtOrigin[basketId] ?: return // no recorded origin -- can't evaluate thesis health honestly, skip

        val originZoneId = basketLastZoneId[basketId]
        val originZone = originZoneId?.let { id -> liquidityState.zones.find { "${it.symbol}:${it.side}:${it.lowerPrice}" == id } }
        if (originZone == null) return // can't rebuild honest evidence without the zone this basket's most recent layer came from -- skip this tick rather than guess

        val ofi = latestOfi; val queueImbalance = latestQueueImbalance; val dao = latestDepthAdjustedOfi
        val flow = latestFlow; val microprice = latestMicroprice
        val fusion = if (ofi != null && queueImbalance != null && dao != null && flow != null && microprice != null) {
            fusionEngine.fuse(symbol, nowNs, domState.imbalance, queueImbalance, ofi, dao, flow, microprice, relevantZone = originZone)
        } else null
        val evidence = buildMechanicalEvidenceSnapshot(
            originZone, fusion, ofi, queueImbalance, dao, flow,
            freshnessGuard.isFreshDepth(eventReceivedAtMs, clock.nowMs())
        )
        val currentConfluence = confluenceEngine.evaluate(symbol, direction, evidence)
        val thesisHealth = thesisHealthEngine.evaluate(basketId, originQuality, currentConfluence)

        val account = accountStateLayer.accountState()
        if (account.asOfMs <= 0L) return // NO_TRADE-equivalent for exits: no real account snapshot, skip

        val staleDataUnverifiable = !freshnessGuard.isFreshDepth(eventReceivedAtMs, clock.nowMs())
        val basketRiskPercent = com.trading.engine3.risk.RiskEngine.computeBasketRiskPercent(account, grid)
        val opposingSide = if (direction == com.trading.accountstate.model.TradeDirection.BUY) com.trading.engine2.depth.PriceLevelTracker.Side.ASK else com.trading.engine2.depth.PriceLevelTracker.Side.BID
        val opposingEdge = buildOpposingZoneEdge(liquidityState.zones, opposingSide, opportunityDetector)

        val flowReversalConfirmed = computeFlowReversalConfirmed(flow)
        val hardInvalidation = computeHardInvalidation(originZone.status, opposingEdge, flowReversalConfirmed, thesisHealth.overallSeverity, computeSevereThesisReversal(thesisHealth))

        val hardConditions = com.trading.engine3.exitintel.HardExitConditions(
            hardInvalidation = hardInvalidation,
            severeThesisReversal = computeSevereThesisReversal(thesisHealth),
            unacceptableRisk = computeUnacceptableRisk(basketRiskPercent, riskConfig.maxBasketRiskPercent),
            executionOrAccountProblem = computeExecutionOrAccountProblem(account, riskConfig.minMarginLevelPercent, basketId in recentExecutionFailure),
            staleDataUnverifiable = staleDataUnverifiable,
            zoneFailureWithStrongOpposingEvidence = computeZoneFailureWithStrongOpposingEvidence(originZoneId, liquidityState.zones, opposingEdge)
        )

        val exitConfluence = exitConfluenceEngine.evaluate(
            com.trading.engine3.exitintel.ExitConfluenceInputs(
                thesisHealthResult = thesisHealth,
                currentSpread = domState.spread, // observed/logged only -- never a veto, per this round's Execution Health spec
                maxAcceptableSpread = Double.MAX_VALUE, // spread is deliberately never a veto -- see class kdoc; this is not a silently-permissive placeholder, it's the actual specification
                liquidityFailureDetected = originZone.status == com.trading.engine2.zones.ZoneStatus.CANCELLED || originZone.status == com.trading.engine2.zones.ZoneStatus.SWEPT,
                staleData = staleDataUnverifiable
            )
        )

        // Exit Execution Health, per this round's spec -- separate from
        // WHY (ExitDecisionEngine) and HOW MUCH (reduction sizing).
        // Spread is intentionally NOT a parameter -- never a veto.
        val executionHealthy = computeExitExecutionHealthy(
            bridgeConnected = mt5BridgeClient.isConnected,
            hasUnresolvedCommand = basketId in pendingCommandBaskets,
            hasRecentExecutionFailure = basketId in recentExecutionFailure,
            availableLiquidity = domState.bidVolume.coerceAtMost(domState.askVolume),
            requiredLiquidity = grid.totalLot,
            accountStateValid = account.asOfMs > 0L
        )

        val basketContext = com.trading.engine3.exitintel.BasketExitContext(
            averagePrice = grid.averageEntryPrice,
            totalVolume = grid.totalLot,
            basketPnl = grid.basketPnl,
            currentRiskPercent = basketRiskPercent,
            remainingRiskBudget = (configuredMaxRiskBudget * com.trading.engine3.risk.RiskBudget.HARD_CAP_FRACTION) - riskBudgetController.totalAllocated(),
            layerCount = grid.layerCount,
            currentExecutionFeasible = false // still unused by ExitDecisionEngine.decide()'s logic (re-verified) -- Execution Health is enforced separately, at dispatch time, below
        )

        val exitDecision = exitDecisionEngine.decide(basketId, hardConditions, exitConfluence, thesisHealth, basketContext)

        // P0-1 FIX (forensic finding, prior round): Execution Health gates
        // ordinary DISPATCH (can we physically/safely send this right now,
        // for a decision that isn't an emergency), separate from WHY
        // ExitDecisionEngine decided something is needed.
        //
        // Prior behavior (WRONG, now removed): `if (!executionHealthy)
        // return` applied unconditionally, including to hardTriggered
        // (hardInvalidation and the other five HardExitConditions)
        // FULL_CLOSE decisions. That meant an emergency close could be
        // silently discarded -- never even reaching onExecutionCommand /
        // pendingCommandBaskets / sendCommand -- whenever liquidity was
        // thin, a prior command was still unresolved, a recent failure was
        // recorded, or the bridge was disconnected. Required invariant:
        // HARD_INVALIDATION (and every other hard condition) -> FULL_CLOSE
        // -> ATTEMPT EMERGENCY CLOSE. Ordinary execution-health checks must
        // never suppress that attempt.
        //
        // Fix: the health gate now applies ONLY to non-hardTriggered
        // decisions (REDUCE, and the soft/streak-based FULL_CLOSE that
        // ExitDecisionEngine reaches without any hard condition firing --
        // an ordinary, non-emergency close that should still respect
        // normal execution caution, unchanged from prior behavior).
        // hardTriggered decisions always fall through to attempt dispatch.
        //
        // This does not weaken the "cannot send" case: Mt5BridgeClient.
        // sendCommand() itself still throws IllegalStateException when
        // disconnected (its own Safety Layer check, untouched here), the
        // FULL_CLOSE branch below already catches exactly that exception
        // and treats the result as null, and classifyExecutionOutcome(null)
        // already resolves to KEEP_UNRESOLVED -- basketId stays in
        // pendingCommandBaskets, i.e. the emergency-close intent is
        // recorded and stays reconcilable (see reportCommandResolution /
        // P1-5's reconnect-reconciliation loop) instead of being silently
        // discarded. onExecutionCommand + pendingCommandBaskets.add also
        // now run before that attempt for a hardTriggered close exactly as
        // they already did for the non-gated path, so the intent is
        // recorded even on the branch that used to return before ever
        // reaching this code. Extracted as computeShouldAttemptDispatch()
        // (companion object, below) so the gate itself -- not just its
        // downstream consequences -- is directly unit-testable, matching
        // this file's existing convention for every other decision
        // predicate (computeHardInvalidation, computeExitExecutionHealthy,
        // etc.).
        if (!computeShouldAttemptDispatch(executionHealthy, exitDecision.hardTriggered)) return

        when (exitDecision.decision) {
            com.trading.engine3.exitintel.ExitDecision.HOLD -> Unit

            com.trading.engine3.exitintel.ExitDecision.FULL_CLOSE -> {
                val originalTotalLot = grid.totalLot
                val command = com.trading.engine3.model.ExecutionCommand.CloseBasket(symbol = symbol, direction = direction, reason = exitDecision.reasons.joinToString("; ")) // P0-3 fix: direction now carried through, never left for the bridge to guess
                onExecutionCommand(symbol, command)
                pendingCommandBaskets.add(basketId)
                val result = try { mt5BridgeClient.sendCommand(command) } catch (e: IllegalStateException) { null }
                when (classifyExecutionOutcome(result)) {
                    ExecutionOutcomeAction.KEEP_UNRESOLVED -> Unit
                    ExecutionOutcomeAction.RELEASE_RESERVATION -> {
                        reportCommandResolution(basketId, resolved = true)
                        recentExecutionFailure.add(basketId)
                    }
                    ExecutionOutcomeAction.KEEP_RESERVATION -> {
                        // P1-A fix: classifyExecutionOutcome() now guarantees
                        // KEEP_RESERVATION implies result != null and
                        // result.filledLot != null && > 0.0 -- but never
                        // trust a collaborator's contract blindly (same
                        // discipline as P0-2's computeReductionLotsFromExposureFraction).
                        // Defensively re-validate here too; if this is ever
                        // violated (e.g. a future edit to
                        // classifyExecutionOutcome breaks the invariant),
                        // do NOT fabricate a quantity and do NOT resolve or
                        // release -- fall through exactly like
                        // KEEP_UNRESOLVED (no reportCommandResolution, no
                        // releasePartial), leaving basketId pending for
                        // reconciliation, never guessing.
                        val filledLot = result?.filledLot
                        if (filledLot != null && filledLot > 0.0) {
                            reportCommandResolution(basketId, resolved = true)
                            recentExecutionFailure.remove(basketId)
                            // Actual volume reconciliation: release risk
                            // proportional to what ACTUALLY closed
                            // (result.filledLot), not the full amount --
                            // CloseBasket can itself return PARTIAL_FILL
                            // (P0-6), so a blanket full-release would be wrong.
                            val actualClosedFraction = (filledLot / originalTotalLot).coerceIn(0.0, 1.0)
                            riskBudgetController.releasePartial(basketId, actualClosedFraction * riskBudgetController.allocatedFor(basketId))
                        }
                    }
                }
            }

            com.trading.engine3.exitintel.ExitDecision.REDUCE -> {
                val specs = contractSpecsProvider(symbol)
                // P0-2 APPROVED chain: ExitDecision.REDUCE -> PartialCloseCalculator
                // -> reduction fraction -> actualCurrentExposureLots * fraction ->
                // broker-normalized reduction volume -> execution -> reconciliation.
                // thesisHealth.thesisHealth and exitConfluence.exitQuality are both
                // already computed above (shared with ExitDecisionEngine.decide()
                // and the hard-condition evaluation) -- no new signal is invented
                // here. No basketPnl anywhere in this chain (see the "no profit
                // gate" test).
                val partialClose = partialCloseCalculator.compute(thesisHealth.thesisHealth, exitConfluence.exitQuality)
                val reductionLots = specs?.let {
                    computeReductionLotsFromExposureFraction(
                        reductionFraction = partialClose.fraction,
                        currentExposureLots = grid.totalLot, // ACTUAL current exposure, live read -- never cached
                        minVolume = it.minVolume, maxVolume = it.maxVolume, volumeStep = it.volumeStep
                    )
                }
                if (reductionLots == null || reductionLots <= 0.0) return // nothing executable to reduce by -- NOT a fabricated fraction

                val originalTotalLot = grid.totalLot
                val fraction = (reductionLots / originalTotalLot).coerceIn(0.0, 1.0)
                val command = com.trading.engine3.model.ExecutionCommand.PartialCloseBasket(symbol = symbol, fractionToClose = fraction, direction = direction, reason = exitDecision.reasons.joinToString("; ")) // P0-3 fix: direction now carried through
                onExecutionCommand(symbol, command)
                pendingCommandBaskets.add(basketId)
                val result = try { mt5BridgeClient.sendCommand(command) } catch (e: IllegalStateException) { null }
                when (classifyExecutionOutcome(result)) {
                    ExecutionOutcomeAction.KEEP_UNRESOLVED -> Unit
                    ExecutionOutcomeAction.RELEASE_RESERVATION -> {
                        reportCommandResolution(basketId, resolved = true)
                        recentExecutionFailure.add(basketId)
                    }
                    ExecutionOutcomeAction.KEEP_RESERVATION -> {
                        // P1-A fix: same defensive re-validation as the
                        // FULL_CLOSE branch above -- never fabricate a
                        // quantity, never resolve/release on an invalid
                        // filledLot.
                        val filledLot = result?.filledLot
                        if (filledLot != null && filledLot > 0.0) {
                            reportCommandResolution(basketId, resolved = true)
                            recentExecutionFailure.remove(basketId)
                            val actualClosedFraction = (filledLot / originalTotalLot).coerceIn(0.0, 1.0)
                            riskBudgetController.releasePartial(basketId, actualClosedFraction * riskBudgetController.allocatedFor(basketId))
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        scope.cancel()
    }

    companion object {
        /**
         * Extracted as a pure, standalone, internally-visible function
         * purely so it's unit-testable without constructing the entire
         * CompositionRoot dependency graph (Engine1Bootstrap, Mt5BridgeClient,
         * AccountStateLayer, etc). Zero behavior change from the inline
         * version this replaced — see EvidenceMappingTest.kt for the P0-3
         * mechanical-mapping regression tests this enables.
         *
         * P0-3 blocker-matrix mapping, mechanical fields ONLY:
         *   wallReliability        = zone.wall?.reliabilityScore (documented formula)
         *   ofi/queueImbalance/depthAdjustedOfi/flowNetPressure = direct 1:1 reads
         *   sweepOutcome           = fusion.sweep.name (SweepSummary; NOT the
         *                            EvidenceSnapshot doc-comment's example
         *                            strings -- verified the one real consumer,
         *                            EntryQualityScoreEngine.classifyDirectional,
         *                            uses this purely as free text, never
         *                            string-compared)
         *   replenishmentLevel     = fusion.replenishment.name (ReplenishmentLevel;
         *                            classifyReplenishment's existing, documented
         *                            bucket rule -- not invented here)
         *   micropriceBias         = fusion.micropriceBias (computeMicropriceBias's
         *                            existing, documented tanh formula)
         *   absorptionConfidence   = zone.absorptionEvidence?.confidence (documented field)
         *   freshnessValid         = caller-supplied (freshnessGuard.isFreshDepth(...))
         *
         * Everything else (sweepImpliedDirection, absorptionDirection,
         * replenishmentDirection, priceResponseConfirmed, regimeValid) is
         * ALWAYS null -- Category C in the P0-3 blocker matrix, no
         * documented derivation exists anywhere in this codebase. Never
         * defaulted to bullish/bearish, never bucketed from a raw value
         * that doesn't already have a documented bucket rule.
         */
        internal fun buildMechanicalEvidenceSnapshot(
            zone: com.trading.engine2.zones.LiquidityZone,
            fusion: com.trading.engine2.microstructure.MicrostructureFusionState?,
            ofi: com.trading.engine2.microstructure.OfiState?,
            queueImbalance: com.trading.engine2.microstructure.QueueImbalanceState?,
            depthAdjustedOfi: com.trading.engine2.microstructure.DepthAdjustedOfi?,
            flow: com.trading.engine2.flow.FlowState?,
            freshnessValid: Boolean?
        ): EvidenceSnapshot = EvidenceSnapshot(
            liquidityZoneConfirmed = true,
            wallReliability = zone.wall?.reliabilityScore,
            ofi = ofi?.ofi,
            queueImbalance = queueImbalance?.queueImbalance,
            depthAdjustedOfi = depthAdjustedOfi?.value,
            sweepOutcome = fusion?.sweep?.takeIf { it != com.trading.engine2.microstructure.SweepSummary.NONE }?.name,
            sweepImpliedDirection = null,
            absorptionDirection = null,
            absorptionConfidence = zone.absorptionEvidence?.confidence,
            replenishmentLevel = fusion?.replenishment?.takeIf { it != com.trading.engine2.microstructure.ReplenishmentLevel.NONE }?.name,
            replenishmentDirection = null,
            flowNetPressure = flow?.netPressure,
            micropriceBias = fusion?.micropriceBias,
            priceResponseConfirmed = null,
            freshnessValid = freshnessValid,
            regimeValid = null
        )

        /**
         * expectedEdge, per this round's exact specification: "distance
         * from the current/decision reference price to the nearest valid
         * OPPOSING liquidity zone ahead of that price." Every filter here
         * reuses an EXISTING rule, none invented:
         *   - side: opposing = ASK for a BUY opportunity, BID for a SELL one
         *   - status: [OpportunityDetector.OPPOSING_ZONE_ELIGIBLE_STATUSES]
         *     (the exact same set OpportunityDetector already uses for its
         *     own "is this zone forward-relevant" check)
         *   - strength: >= [OpportunityDetector.minZoneStrengthForOpportunity]
         *     (the exact same configured instance value, not a new copy)
         *   - "ahead of price": zone.distanceToMarket > 0 -- this field's
         *     own existing, documented sign convention (">0 = zone not yet
         *     reached"), not a new geometric computation
         * "Nearest" = minimum distanceToMarket among the remaining
         * candidates. Returns null when no eligible opposing zone exists --
         * this is NOT_TRADE, never a fabricated fallback distance.
         */
        internal fun buildOpposingZoneEdge(
            zones: List<com.trading.engine2.zones.LiquidityZone>,
            opposingSide: com.trading.engine2.depth.PriceLevelTracker.Side,
            opportunityDetector: com.trading.engine3.entry.OpportunityDetector
        ): Double? = zones
            .asSequence()
            .filter { it.side == opposingSide }
            .filter { it.status in com.trading.engine3.entry.OpportunityDetector.OPPOSING_ZONE_ELIGIBLE_STATUSES }
            .filter { it.strength >= opportunityDetector.minZoneStrengthForOpportunity }
            .filter { it.distanceToMarket > 0.0 }
            .minByOrNull { it.distanceToMarket }
            ?.distanceToMarket
        /**
         * Pure classification of what to do with a held risk reservation
         * after mt5BridgeClient.sendCommand() returns, extracted so it's
         * unit-testable without mocking the WebSocket/coroutine stack.
         * null (genuinely unresolved, per Mt5BridgeClient's own contract)
         * must never release -- the trade may have actually filled.
         *
         * P1-A fix (this round, confirmed read-only-sweep finding): FILLED
         * and PARTIAL_FILL used to map to KEEP_RESERVATION on status alone,
         * with the caller then reading `result.filledLot ?: 0.0` --
         * ExecutionResultMessage.filledLot is genuinely nullable (see
         * BridgeJsonCodec.decodeExecutionResult(), which can decode a
         * FILLED/PARTIAL_FILL status with a missing/null filledLot; no
         * cross-field validation prevents that combination) and nothing
         * prevented a decoded value of exactly 0.0 or negative either. The
         * `?: 0.0` silently treated "unknown how much filled" as "confirmed
         * zero filled", releasing ZERO of the risk budget reservation even
         * though status said the position closed -- corrupting
         * RiskBudgetController's ledger.
         *
         * Fix: FILLED/PARTIAL_FILL now requires filledLot to be present
         * AND strictly positive to be treated as KEEP_RESERVATION. A
         * FILLED/PARTIAL_FILL result with a missing, zero, or negative
         * filledLot is an INVALID execution result -- classified as
         * KEEP_UNRESOLVED, the exact same "stay pending, never release,
         * never fabricate a quantity, let reconciliation resolve it later"
         * treatment already given to a null result. No new state was
         * added to ExecutionOutcomeAction -- this reuses the existing,
         * already-safe KEEP_UNRESOLVED semantics rather than inventing a
         * new one.
         */
        internal fun classifyExecutionOutcome(result: com.trading.engine4.model.ExecutionResultMessage?): ExecutionOutcomeAction =
            when (result?.status) {
                null -> ExecutionOutcomeAction.KEEP_UNRESOLVED
                com.trading.engine4.model.ExecutionStatus.REJECTED, com.trading.engine4.model.ExecutionStatus.FAILED -> ExecutionOutcomeAction.RELEASE_RESERVATION
                com.trading.engine4.model.ExecutionStatus.FILLED, com.trading.engine4.model.ExecutionStatus.PARTIAL_FILL ->
                    if (result.filledLot != null && result.filledLot > 0.0) ExecutionOutcomeAction.KEEP_RESERVATION
                    else ExecutionOutcomeAction.KEEP_UNRESOLVED // P1-A fix: invalid filledLot on a FILLED/PARTIAL_FILL result is an invalid result, never a confirmed zero
            }

        /**
         * severeThesisReversal, resolved this round: EXISTS_AND_COMPUTED.
         * ThesisHealthEngine.buildSignals() already emits exactly this
         * signal (name="sudden_reversal", severity=SEVERE, when
         * delta < -0.20 -- that threshold already existed in
         * ThesisHealthEngine, not invented here). Pure wiring, zero new logic.
         */
        internal fun computeSevereThesisReversal(thesisHealth: com.trading.engine3.exitintel.ThesisHealthResult): Boolean =
            thesisHealth.signals.any { it.name == "sudden_reversal" }

        /**
         * unacceptableRisk, resolved this round: EXISTS_AND_COMPUTED.
         * Reuses RiskEngine.computeBasketRiskPercent() (Gate 1, this
         * session) and RiskConfig.maxBasketRiskPercent (real, operator-set)
         * -- the exact same comparison RiskEngine.checkGate() itself
         * already makes. Pure wiring, zero new threshold.
         */
        internal fun computeUnacceptableRisk(basketRiskPercent: Double, maxBasketRiskPercent: Double): Boolean =
            basketRiskPercent >= maxBasketRiskPercent

        /**
         * executionOrAccountProblem, resolved this round: PARTIAL ->
         * assembled from two existing/newly-added-but-non-invented
         * signals, per the audit: (a) RiskEngine's own existing margin
         * check (account.marginLevelPercent < config.minMarginLevelPercent),
         * (b) this round's small execution-failure tracker (presence only,
         * no time-decay threshold invented).
         */
        internal fun computeExecutionOrAccountProblem(
            account: com.trading.accountstate.model.AccountState,
            minMarginLevelPercent: Double,
            hasRecentExecutionFailure: Boolean
        ): Boolean =
            (account.marginLevelPercent != null && account.marginLevelPercent < minMarginLevelPercent) || hasRecentExecutionFailure

        /**
         * zoneFailureWithStrongOpposingEvidence, resolved this round:
         * PARTIAL -> both halves reuse existing pieces exactly. "Zone
         * failure" = the position's own origin zone (looked up via this
         * round's positionZoneId tracking + identity match against the
         * CURRENT liquidityState.zones, same "$symbol:$side:$lowerPrice"
         * convention used elsewhere) has reached INVALIDATED/CANCELLED.
         * "Strong opposing evidence" = buildOpposingZoneEdge() (this
         * session's own function, same eligibility/strength reuse) finds
         * a qualifying opposing zone. If the origin zone can't be found at
         * all in the current snapshot, this returns false (conservative --
         * NOT found is not proof of failure, just absence from this tick).
         */
        internal fun computeZoneFailureWithStrongOpposingEvidence(
            originZoneId: String?,
            currentZones: List<com.trading.engine2.zones.LiquidityZone>,
            opposingEdge: Double?
        ): Boolean {
            if (originZoneId == null) return false
            val originZone = currentZones.find { "${it.symbol}:${it.side}:${it.lowerPrice}" == originZoneId } ?: return false
            val zoneFailed = originZone.status == com.trading.engine2.zones.ZoneStatus.INVALIDATED || originZone.status == com.trading.engine2.zones.ZoneStatus.CANCELLED
            return zoneFailed && opposingEdge != null
        }

        /**
         * flowReversalConfirmed, per this round's hardInvalidation spec:
         * reuses FlowState.reversalDetected verbatim -- own doc: "True
         * only when the sign flipped strongly within the rolling window,
         * not just any small fluctuation around zero." Not a new signal.
         */
        internal fun computeFlowReversalConfirmed(flow: com.trading.engine2.flow.FlowState?): Boolean =
            flow?.reversalDetected ?: false

        /**
         * hardInvalidation, per this round's exact two-path specification.
         * Path A: origin zone structurally failed (INVALIDATED/CANCELLED)
         *   AND a qualifying opposing zone exists AND (reversal confirmed
         *   OR thesis severity is SEVERE).
         * Path B: severe thesis reversal AND flow reversal confirmed.
         * Neither path fires on a single weak signal alone -- each
         * requires at least two independent conditions to agree.
         */
        internal fun computeHardInvalidation(
            originZoneStatus: com.trading.engine2.zones.ZoneStatus?,
            opposingEdge: Double?,
            flowReversalConfirmed: Boolean,
            thesisSeverity: com.trading.engine3.exitintel.DegradationSeverity,
            severeThesisReversal: Boolean
        ): Boolean {
            val originFailed = originZoneStatus == com.trading.engine2.zones.ZoneStatus.INVALIDATED || originZoneStatus == com.trading.engine2.zones.ZoneStatus.CANCELLED
            val pathA = originFailed && opposingEdge != null &&
                (flowReversalConfirmed || thesisSeverity == com.trading.engine3.exitintel.DegradationSeverity.SEVERE)
            val pathB = severeThesisReversal && flowReversalConfirmed
            return pathA || pathB
        }

        /**
         * Exit Execution Health, per this round's spec: normal execution
         * conditions usable right now. Spread is deliberately NOT a
         * parameter here -- it is never a veto for closing, observed/
         * logged elsewhere only.
         */
        internal fun computeExitExecutionHealthy(
            bridgeConnected: Boolean,
            hasUnresolvedCommand: Boolean,
            hasRecentExecutionFailure: Boolean,
            availableLiquidity: Double,
            requiredLiquidity: Double,
            accountStateValid: Boolean
        ): Boolean =
            bridgeConnected && !hasUnresolvedCommand && !hasRecentExecutionFailure &&
                availableLiquidity >= requiredLiquidity && accountStateValid

        /**
         * P0-1 fix. Whether evaluateExit() should proceed past the
         * execution-health gate to attempt dispatch.
         *
         * A hardTriggered decision (hardInvalidation or any of the other
         * five HardExitConditions -- see ExitDecisionEngine.decide()) is
         * an account/execution-level emergency fact, not ordinary
         * evidence. It must always attempt dispatch: ordinary health
         * checks (thin liquidity, a recent unrelated execution failure,
         * an unresolved prior command, spread -- which was never even a
         * parameter) must never suppress that attempt. This is NOT the
         * same as "bridge disconnected has no effect": sendCommand()
         * itself still throws when physically disconnected, and that
         * path already resolves to KEEP_UNRESOLVED (recorded, reconcilable
         * -- see pendingCommandBaskets), never a silent HOLD.
         *
         * A non-hardTriggered decision (REDUCE, or the soft/streak-based
         * FULL_CLOSE) is ordinary, non-emergency dispatch and keeps
         * respecting the full execution-health gate, unchanged.
         */
        internal fun computeShouldAttemptDispatch(executionHealthy: Boolean, hardTriggered: Boolean): Boolean =
            executionHealthy || hardTriggered

        /**
         * REDUCE quantity, per this round's approved composition. Reuses
         * three existing formulas verbatim, none altered:
         *   RiskAllocationMapper.mapToAllocationFraction (fed live thesis
         *   quality instead of an entry-time signal -- same input TYPE,
         *   same function) -> target allocation
         *   -> excess = currentAllocatedRisk - targetAllocatedRisk (>=0 only)
         *   -> excessLots = excessRisk / tickValuePerLot (same division
         *      DynamicLotSizer already performs)
         * Invariants enforced: never negative/increasing (coerceAtLeast(0)),
         * never exceeds actual current exposure (coerceAtMost), respects
         * broker min/step/max, returns null (NO reduction) rather than a
         * fabricated value when data is missing or the result would be
         * unexecutable (below broker minimum).
         *
         * ============================================================
         * P0-2 AUDIT FINDING -- MISSING_SPECIFICATION, NOT PATCHED.
         * Re-audited per this round's forensic instruction. Reproduced
         * against source; do not remove this note without re-verifying.
         *
         * Traced exact units, source to source:
         *   - RiskBudgetController.allocatedFor(basketId): sums
         *     RiskReservation.amount for that basket. Every reservation
         *     is created by LayerDecisionEngine.decide() with
         *     amount = LayerDecisionInputs.proposedRiskAmount, which is
         *     populated at the one call site (evaluateEntry, this file)
         *     as `allocation.allocationFraction * configuredMaxRiskBudget`.
         *     configuredMaxRiskBudget is an operator-supplied deposit-
         *     currency number (this class's own kdoc, "EXPLICIT, HONEST
         *     GAPS" item 2). So currentAllocatedRisk here is a DEPOSIT-
         *     CURRENCY DOLLAR AMOUNT (a slice of the configured risk
         *     budget), never lots, and NOT "current actual [lot]
         *     exposure" as the approved P0-2 semantic names it.
         *   - RiskAllocationMapper.mapToAllocationFraction()'s own kdoc
         *     is explicit: "Maps signal strength to a FRACTION OF THE
         *     CONFIGURED RISK BUDGET (never raw lot size directly --
         *     that's DynamicLotSizer's job, downstream of this)." So
         *     targetAllocatedRisk here is also a dollar amount, not a
         *     lot-denominated "target allowable exposure".
         *   - tickValuePerLot (ContractSpecs.tickValuePerLot()) =
         *     tickSize * lotSize * conversionRate: the deposit-currency
         *     value of ONE TICK of price movement for ONE LOT. It has
         *     no risk-distance / price-excursion term in it anywhere --
         *     confirmed by reading ContractSpecs.kt in full, and by
         *     grepping this entire codebase for any stop-loss / risk-
         *     distance / price-excursion concept: there is none. This
         *     strategy has no fixed stop-loss; it exits on zone/thesis/
         *     flow signals (ExitDecisionEngine), not a price distance.
         *
         * Consequence: `excessRisk / tickValuePerLot` divides a DOLLAR
         * risk-budget excess by a DOLLAR-per-tick-per-lot sensitivity.
         * Dimensionally this yields tick*lot, not lot, UNLESS a 1-tick
         * adverse move is silently being treated as the relevant risk
         * distance for the whole reservation -- which nothing in this
         * codebase asserts and which would be a strategically meaningless
         * distance for a zone/thesis-exit strategy. The approved P0-2
         * semantic ("current actual exposure - target allowable exposure
         * = reduction volume", the 0.80/0.50/0.30 lot-denominated
         * example) calls for a LOT-denominated target exposure; nothing
         * upstream of this function produces one. currentExposureLots is
         * only used here as a clamp (coerceAtMost), never as the actual
         * subtrahend the approved semantic specifies.
         *
         * Per this round's explicit instruction ("Do NOT invent a risk-
         * distance formula... stop and report the exact missing semantic
         * input rather than producing a mathematically convenient but
         * dimensionally invalid result"): NOT PATCHED. The missing input
         * is a lot-denominated (or distance-denominated, with a defined
         * distance) target allowable exposure -- e.g. either (a) redefine
         * RiskAllocationMapper's output to be interpreted directly as a
         * lot fraction of currentExposureLots for reduction purposes
         * (bypassing tickValuePerLot entirely), or (b) supply the actual
         * risk distance this strategy uses per basket so a dollar budget
         * can be converted to lots correctly. Which one is the intended
         * design is a strategy decision, not a code-audit decision -- it
         * needs to come from whoever owns the strategy spec, not from this
         * remediation pass. Note DynamicLotSizer.computeLot() (entry-side
         * ADD sizing) performs the exact same `riskAmount / tickValuePerLot`
         * division and has the identical gap; it is documented, not
         * touched, for the same reason (out of P0-2's REDUCE-sizing scope,
         * same root cause, same missing input, needs the same design
         * decision before either call site can be fixed).
         *
         * What IS confirmed correct and left as-is: the partial-fill /
         * staleness requirement ("second REDUCE must calculate from the
         * ACTUAL remaining exposure, not a stale prior value"). Both
         * currentAllocatedRisk (via allocatedFor(), updated by
         * releasePartial() using the broker's actual filled lot on
         * resolution) and currentExposureLots (via grid.totalLot, re-read
         * fresh from accountStateLayer.gridState() at the top of every
         * evaluateExit() call) are live reads, never cached across ticks
         * -- see the two `P0-2 -- ... uses ACTUAL remaining exposure`
         * tests below, which exercise this directly.
         * ============================================================
         *
         * SUPERSEDED for the live REDUCE dispatch path as of this round
         * (approved: "use PartialCloseCalculator as the reduction-fraction
         * owner" -- see computeReductionLotsFromExposureFraction() below,
         * now what evaluateExit()'s ExitDecision.REDUCE branch actually
         * calls). This function is kept, unmodified, ONLY because: (a) its
         * MISSING_SPECIFICATION finding above is itself audit history that
         * must stay traceable, not silently deleted, and (b) its own
         * existing tests are still valid regression coverage of the exact
         * (flagged) behavior described above -- "do not remove existing
         * passing tests" per this round's scope rule. It is dead code from
         * evaluateExit()'s perspective from this round forward; do not
         * wire it back in without resolving the P0-2 dimensional finding
         * above first.
         */
        internal fun computeReductionLots(
            currentAllocatedRisk: Double,
            thesisHealthScore: Double,
            configuredMaxRiskBudget: Double,
            riskAllocationMapper: com.trading.engine3.risk.RiskAllocationMapper,
            tickValuePerLot: Double?,
            currentExposureLots: Double,
            minVolume: Double,
            maxVolume: Double,
            volumeStep: Double
        ): Double? {
            if (tickValuePerLot == null || tickValuePerLot <= 0.0) return null
            if (currentExposureLots <= 0.0) return null
            val targetFraction = riskAllocationMapper.mapToAllocationFraction(thesisHealthScore).allocationFraction
            val targetAllocatedRisk = targetFraction * configuredMaxRiskBudget
            val excessRisk = (currentAllocatedRisk - targetAllocatedRisk).coerceAtLeast(0.0)
            if (excessRisk <= 0.0) return null // thesis still justifies at least the current allocation -- nothing to reduce
            val excessLots = (excessRisk / tickValuePerLot).coerceAtMost(currentExposureLots).coerceAtMost(maxVolume)
            val stepped = kotlin.math.floor(excessLots / volumeStep) * volumeStep
            val bounded = stepped.coerceIn(0.0, currentExposureLots)
            if (bounded < minVolume) return null // below broker minimum -- cannot be executed, do not round up
            return bounded
        }

        /**
         * P0-2 APPROVED FIX -- the live REDUCE sizing path, replacing
         * computeReductionLots() above (superseded, kept for audit
         * history only -- see its header note).
         *
         * Required chain (as approved): ExitDecision.REDUCE ->
         * PartialCloseCalculator -> reduction fraction ->
         * actualCurrentExposureLots * fraction -> broker-normalized
         * reduction volume -> actual execution -> reconciliation. This
         * function is exactly the middle two steps (fraction ->
         * lots -> broker-normalized volume); the caller (evaluateExit's
         * REDUCE branch) owns computing the fraction via
         * PartialCloseCalculator.compute() and the execution/
         * reconciliation steps either side of it.
         *
         * Units, proven from source (see the P0-2 chat report for the
         * full trace): PartialCloseCalculator.compute()'s
         * PartialCloseDecision.fraction is an EXPOSURE fraction --
         * `remainingExposureFraction = 1.0 - fraction` is its own
         * field name and its own math, never multiplied against any
         * dollar quantity anywhere in PartialCloseAndProfitProtection.kt.
         * That's the dimensional fix: no tickValuePerLot division, no
         * risk-budget quantity anywhere in this function -- exposure
         * fraction times exposure lots is dimensionally lots, directly.
         *
         * PROVISIONAL, NOT PRESENTED AS FINAL: PartialCloseCalculator's
         * own kdoc is explicit -- "PROVISIONAL mapping (explicit
         * instruction): fraction scales with how strong the exit case is
         * AND how far thesis health has fallen -- not a fixed percentage.
         * The formula and its two weights are placeholders pending Replay
         * calibration." Its defaults (minFraction=0.2, maxFraction=0.75,
         * exitQualityWeight=0.6, thesisWeaknessWeight=0.4) are NOT
         * re-derived, re-justified, or presented as validated strategy
         * constants by this function or by wiring it into REDUCE -- this
         * function only consumes whatever fraction PartialCloseCalculator
         * (unmodified) hands it. If/when those constants are calibrated
         * from Replay data, this call site inherits the new values
         * automatically; nothing here needs to change.
         *
         * Required invariant (0 < reductionLots <= actualCurrentExposureLots)
         * holds STRUCTURALLY, not by a clamp bolted on after the fact:
         * fraction is bounded to [minFraction, maxFraction] ⊂ (0,1) by
         * PartialCloseCalculator.compute()'s own coerceIn -- this function
         * defensively re-validates that bound anyway (never trust a
         * collaborator's contract blindly) and returns null rather than
         * proceed if it's ever violated. currentExposureLots > 0 is
         * required up front. The volume-step/min/max broker-normalization
         * (round down to step, clamp to [minVolume, maxVolume], never
         * exceed actual exposure) mirrors the exact pattern already used
         * by computeReductionLots() and DynamicLotSizer.computeLot(), not
         * a new rounding convention.
         *
         * NO PROFIT GATE: this function has no basketPnl parameter, and
         * neither does PartialCloseCalculator.compute(thesisHealth,
         * exitQuality) upstream of it, nor ExitDecisionEngine.decide()'s
         * REDUCE path (streak-based, driven by thesisHealth.overallSeverity
         * only) that triggers this call in the first place. A basket in
         * loss and a basket in profit with identical thesisHealth/
         * exitQuality reach this function with identical inputs and get
         * an identical fraction -- see the "no profit gate" test below,
         * which exercises this directly with both a losing and a
         * profitable basket context.
         */
        internal fun computeReductionLotsFromExposureFraction(
            reductionFraction: Double,
            currentExposureLots: Double,
            minVolume: Double,
            maxVolume: Double,
            volumeStep: Double
        ): Double? {
            if (currentExposureLots <= 0.0) return null
            // Defensive re-validation of PartialCloseCalculator's own
            // contract (fraction ∈ (0,1) by construction) -- never trust a
            // collaborator's invariant blindly, per this codebase's
            // existing discipline (see e.g. ContractSpecs.effectiveConversionRate's
            // "callers MUST treat null as cannot proceed" convention).
            if (reductionFraction <= 0.0 || reductionFraction >= 1.0) return null
            val rawLots = (reductionFraction * currentExposureLots).coerceAtMost(currentExposureLots).coerceAtMost(maxVolume)
            val stepped = kotlin.math.floor(rawLots / volumeStep) * volumeStep
            val bounded = stepped.coerceIn(0.0, currentExposureLots)
            if (bounded < minVolume) return null // below broker minimum -- cannot be executed, do not round up
            return bounded
        }

        internal fun computePriceEnteredZone(
            zone: com.trading.engine2.zones.LiquidityZone,
            direction: com.trading.accountstate.model.TradeDirection,
            bestBid: Double,
            bestAsk: Double
        ): Boolean {
            val bestPrice = if (direction == com.trading.accountstate.model.TradeDirection.BUY) bestBid else bestAsk
            return bestPrice in zone.lowerPrice..zone.upperPrice
        }

        /**
         * microstructureAligned, per this round's exact specification:
         * a strict, unanimous 5/5 execution-trigger gate over the signed
         * evidence sources -- NOT the same thing as confluence scoring.
         *
         *   - OFI, QueueImbalance, DepthAdjustedOFI, Flow, Microprice: each
         *     must be non-null AND agree with [direction], using
         *     EntryQualityScoreEngine.signAgreesWithDirection -- the exact
         *     existing sign-agreement primitive, reused verbatim, not
         *     reimplemented or loosened into a magnitude score.
         *   - Aggregation is unanimous (all 5), never majority -- no new
         *     threshold introduced.
         *   - WallReliability is a STRUCTURAL validity condition, not a
         *     sixth directional vote: "remains valid" is read as "a wall
         *     assessment exists for this zone" (wallReliability != null) --
         *     no magnitude/reliability-score cutoff is invented, since none
         *     exists anywhere in this codebase for this purpose.
         *   - Zone eligibility reuses the exact same
         *     OpportunityDetector.OPPOSING_ZONE_ELIGIBLE_STATUSES set
         *     already used for zone-eligibility everywhere else this round.
         *   - Sweep/Absorption are excluded entirely, per instruction --
         *     their raw-event -> direction mapping remains unresolved
         *     (Category C) and is NOT invented here. Their unavailability
         *     must never read as a positive confirmation, which is why
         *     they simply aren't part of this gate's inputs at all.
         *   - Synchronization: [maxSynchronizationWindowNs] is a REQUIRED
         *     parameter (no default) -- deliberately NOT calibrated here.
         *     This function is instrumentation-ready and fully tested
         *     against a supplied window, but no production call site in
         *     this codebase supplies a real, calibrated value yet (see the
         *     chat report for exactly what remains blocked).
         */
        internal fun computeMicrostructureAligned(
            direction: com.trading.accountstate.model.TradeDirection,
            ofi: com.trading.engine2.microstructure.OfiState?, ofiAtNs: Long?,
            queueImbalance: com.trading.engine2.microstructure.QueueImbalanceState?, queueImbalanceAtNs: Long?,
            depthAdjustedOfi: com.trading.engine2.microstructure.DepthAdjustedOfi?, depthAdjustedOfiAtNs: Long?,
            flow: com.trading.engine2.flow.FlowState?, flowAtNs: Long?,
            micropriceBias: Double?, micropriceAtNs: Long?,
            wallReliability: Double?,
            zoneStatus: com.trading.engine2.zones.ZoneStatus,
            nowNs: Long,
            maxSynchronizationWindowNs: Long
        ): Boolean {
            val sign = if (direction == com.trading.accountstate.model.TradeDirection.BUY) 1.0 else -1.0

            if (zoneStatus !in com.trading.engine3.entry.OpportunityDetector.OPPOSING_ZONE_ELIGIBLE_STATUSES) return false
            if (wallReliability == null) return false // structural validity condition, not a directional vote

            val timestamps = listOfNotNull(ofiAtNs, queueImbalanceAtNs, depthAdjustedOfiAtNs, flowAtNs, micropriceAtNs)
            if (timestamps.size < 5) return false // any missing source fails the unanimous gate
            val spanNs = timestamps.max() - timestamps.min()
            if (spanNs > maxSynchronizationWindowNs) return false // sources not from the same decision snapshot
            if (timestamps.any { nowNs - it > maxSynchronizationWindowNs }) return false // stale relative to the decision moment itself

            val ofiAgrees = ofi?.let { EntryQualityScoreEngine.signAgreesWithDirection(it.ofi, sign) } ?: false
            val queueAgrees = queueImbalance?.let { EntryQualityScoreEngine.signAgreesWithDirection(it.queueImbalance, sign) } ?: false
            val daoAgrees = depthAdjustedOfi?.let { EntryQualityScoreEngine.signAgreesWithDirection(it.value, sign) } ?: false
            val flowAgrees = flow?.let { EntryQualityScoreEngine.signAgreesWithDirection(it.netPressure, sign) } ?: false
            // Microprice uses micropriceBias (the fusion-derived, tanh-
            // normalized [-1,1] value) -- NOT the raw MicropriceState
            // fields -- because that is exactly what
            // classifySigned("Microprice", e.micropriceBias, ...) already
            // uses as "confirms direction" everywhere else this value is
            // consumed. Using a different field here would silently define
            // a second, inconsistent meaning of microprice confirmation.
            val micropriceAgrees = micropriceBias?.let { EntryQualityScoreEngine.signAgreesWithDirection(it, sign) } ?: false

            return ofiAgrees && queueAgrees && daoAgrees && flowAgrees && micropriceAgrees
        }
    }
}
