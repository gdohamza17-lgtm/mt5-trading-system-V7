# V5 CHANGE MANIFEST — full history, V3 baseline through V5

This supersedes the old V4_CHANGE_MANIFEST.md content (kept at the same
filename for continuity). Nothing prior was deleted or rewritten silently —
this file restates the complete, cumulative record.

## PART 1 — V3 → V4 (already delivered as mt5-trading-system-v4.zip)

### Production Kotlin — behavior changed
- engine1-receiving/.../Engine1Bootstrap.kt — P0-1: EventBus no longer built internally; shared via constructor param
- account-state-layer/.../store/AccountStateStore.kt — P0-7: stale-snapshot-overwrite gate (asOfMs)
- bridge-service/bridge_service/idempotency.py — added unmark()
- bridge-service/bridge_service/server.py — write-failure blackhole fix; durable-result-check-first (duplicate-execution fix); hmac.compare_digest
- bridge-service/bridge_service/file_ipc.py — path-traversal validation
- mt5-ea/BridgeCommandHandler.mqh — P0-4: DONE_PARTIAL close correctly reported as PARTIAL_FILL with real ResultVolume(); P0-6: CloseBasket/PartialCloseBasket verify actual ResultRetcode()/ResultVolume() per position, never trust requested amount
- mt5-ea/BridgeExpert.mq5 — P0-5: partial-close UPDATED events now carry real remaining volume
- account-state-layer/.../model/CriticalEvent.kt — P0-5: PositionUpdated gained a lot field
- account-state-layer/.../store/PositionStore.kt — P0-5: applyUpdated propagates lot; P1-3: per-position ordering gate (lastEventAtMs) + closedAtMs tombstones
- account-state-layer/.../model/AccountModels.kt — P1-3: PositionState gained lastEventAtMs

### Production Kotlin — doc-only, zero behavior change
- engine3-decision/.../risk/RiskBudgetController.kt — corrected a false kdoc claim re: GridEngine bypass

### Build/config — all new
- Root settings.gradle.kts, build.gradle.kts, gradle.properties.example
- 6× module build.gradle.kts (engine1-receiving, engine2-analysis com.android.library; engine3-decision, account-state-layer kotlin("jvm") — evidence-based conversion; engine4-execution, composition-root com.android.library)
- Old *.snippet files left in place untouched, not deleted

### Test infrastructure
- verification-suite-python/phaseB, phaseC — hardcoded absolute path fixed to relative
- bridge-service/tests/test_idempotency.py, test_file_ipc.py — new cases
- 4 new Kotlin test files (EventBusIntegrationTest, AccountStateStoreTest, EvidenceMappingTest, RiskAuthorityInvariantTest)

### Standing blockers carried into V4
P0-3 partial (stopped at ExecutionFeasibilityGate), expectedEdge undefined, GridEngine/RiskEngine/DecisionEngine dead code untouched, DynamicLotSizer P1-1 untouched.

Full detail: see the in-chat P0 CONSOLIDATION AUDIT delivered alongside V4.

---

## PART 2 — V4 → V5 (this delivery, everything below is new since V4 was zipped)

### Trade State Integrity Gate (verification-only, no production logic changed by the gate itself)
- New: verification-suite-python/trade-state-integrity-gate/ — kotlin_proxy.py, mql5_proxy.py (both explicitly labeled PYTHON PROXY, not real Kotlin/MQL5 execution), and 7 scenario tests (Lifecycle-001, Basket-002, Recovery-003, Duplicate-004, OutOfOrder-005, NullLot-006, CrossLayer-007) — all PASS, actually executed.
- Real fix found and applied from this gate: `account-state-layer/.../store/PositionStore.kt` had NO ordering guard on applyUpdated() until this pass (P1-3, listed in Part 1 above because it landed in the same file — the fix itself was authored in this V4→V5 round, reusing AccountStateStore's existing asOfMs convention).

### expectedEdge — resolved (opposing-zone distance)
- `engine3-decision/.../entry/OpportunityDetector.kt` — widened visibility of `minZoneStrengthForOpportunity` and `OPPOSING_ZONE_ELIGIBLE_STATUSES` (reuse, zero value change)
- `composition-root/.../CompositionRoot.kt` — `buildOpposingZoneEdge()`: real bid/ask-relative opposing-zone distance, reusing existing eligibility/strength rules and `LiquidityZone.distanceToMarket`'s existing sign convention
- New test: OpposingZoneEdgeTest.kt

### distanceTriggerMet — resolved (priceEnteredZone adapter)
- `CompositionRoot.kt` — `computePriceEnteredZone()`, reusing EntryZoneBuilder's exact existing bestPrice-selection + documented zone-entry range
- New test: DistanceTriggerMetTest.kt

### Gate 1 — real risk-veto inputs (maxExposureLots, basketRiskPercent, maxBasketRiskPercent)
- `engine3-decision/.../risk/RiskEngine.kt` — extracted `computeBasketRiskPercent()` verbatim from its own pre-existing inline formula (pure extraction)
- `CompositionRoot.kt` — wired real `RiskConfig` (new constructor dependency) into `HardRiskVetoChecker` inputs, replacing two previously self-disabling placeholder checks
- New tests added to RiskAuthorityInvariantTest.kt

### microstructureAligned — implemented, deliberately not yet activatable
- `engine3-decision/.../entry/EntryQualityScoreEngine.kt` — extracted `signAgreesWithDirection()` verbatim from `classifySigned` (pure extraction)
- `CompositionRoot.kt` — `computeMicrostructureAligned()`: unanimous 5/5 sign-agreement gate + `MicrostructureSnapshotDiagnostics` instrumentation + `onMicrostructureSnapshot` callback + `maxSynchronizationWindowNs: Long? = null` constructor param (fails closed when uncalibrated — never defaulted to a number)
- New: docs/audit-and-development-reports/10_Synchronization_Window_Calibration_Spec.md (methodology only, no number)
- New test: MicrostructureAlignedTest.kt

### Entry dispatch — LayerDecisionEngine wired to real MT5 dispatch
- `engine3-decision/.../model/ExecutionCommand.kt` — added `clientCommandId` (base class) and `basketId`/`decisionPrice` (OpenPosition only) — all with defaults, zero existing call sites broken (verified GridEngine/ExitEngine's named-arg construction)
- `engine4-execution/.../mapper/ExecutionCommandMapper.kt` — real bug fixed: default `clientCommandId` now derives from the command itself instead of generating an independent, uncorrelatable UUID
- `CompositionRoot.kt` — real `LayerDecisionEngine.decide()` call; ADD dispatch through `mt5BridgeClient.sendCommand()`; `classifyExecutionOutcome()` (new pure function, tested) governs risk-reservation release/keep
- New test: ExecutionOutcomeTest.kt

### Exit side — HOLD/REDUCE/FULL_CLOSE/HARD_INVALIDATION wired
- `engine3-decision/.../entry/CampaignTracker.kt` — added `currentCampaignId()`, a genuinely read-only lookup (existing `assignCampaign` has side effects)
- `CompositionRoot.kt` — `evaluateExit()`: real per-basket exit evaluation on every DepthUpdate; `computeSevereThesisReversal()`, `computeUnacceptableRisk()`, `computeExecutionOrAccountProblem()`, `computeZoneFailureWithStrongOpposingEvidence()`, `computeFlowReversalConfirmed()`, `computeHardInvalidation()` (two-path spec), `computeExitExecutionHealthy()` (spread never a veto — not present in the function signature at all), `computeReductionLots()` (dynamic REDUCE sizing via RiskAllocationMapper + tick-value division, zero fixed fraction)
- `zoneId` tracking (`positionZoneId`, `basketLastZoneId`) and a minimal execution-failure tracker (`recentExecutionFailure`) — both CompositionRoot-local, not model changes (MT5 has no zone concept, could never cross the wire)
- New tests: ExitConditionsTest.kt, HardInvalidationAndReductionTest.kt

### Real bugs caught and fixed while implementing (not from a compiler — from manual re-verification)
- `confluence.minimumEvidenceMet` → corrected to `confluence.qualityScore.minimumEvidenceMet` (would have been a compile error)
- `domState.bestBidVolume`/`bestAskVolume` → corrected to `bidVolume`/`askVolume`
- `freshnessGuard.isFreshDepth(nowNs, nowNs)` self-comparison (always "fresh") → corrected to `(eventReceivedAtMs, clock.nowMs())`
- `microprice.deviationFromMidpoint` → corrected to `micropriceBias` (matching the one existing place microprice confirmation is actually defined)
- Two self-inflicted str_replace corruptions in CompositionRoot.kt (a duplicated function signature, an orphaned kdoc) — caught by immediate re-view and fixed before proceeding

## Standing blockers, V5 (unchanged categories, narrower scope than V4)
- `maxSynchronizationWindowNs` — still null, still fails closed, by design (needs real XAUUSD replay data)
- No Android Service / CompositionRoot entry point anywhere in this repo (confirmed again this round — zero Application/Service/Activity classes, zero AndroidManifest.xml)
- Automatic reconnect→enumerate→reconcile loop — still doesn't exist
- `hardInvalidation`'s "price acceptance beyond boundary" sub-signal — explicitly excluded from this version's spec (not required per this round's approved two-path definition)
- Kotlin/MQL5: UNVERIFIED — TOOLCHAIN throughout, no exceptions
- No strategy rule, entry rule, exit rule, risk formula, or execution semantic was invented anywhere in this project across both V4 and V5 — every formula used is either pre-existing and reused verbatim, or explicitly left unresolved and reported as such.
