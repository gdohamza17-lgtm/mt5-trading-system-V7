import os
import sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseF"))
from risk_engine import (
    ContractSpecs, DynamicLotSizer, LotSizingValid, LotSizingNoTrade,
    RiskAllocationMapper, RiskAllocationConfig, AllocationTier, HARD_CAP_FRACTION,
    RiskBudgetController, Reserved, Rejected,
    HardRiskVetoChecker, RiskVetoInputs, RiskVetoReason
)

NS = 1_000_000_000
passed = 0
failed = 0


def check(name, cond):
    global passed, failed
    if cond:
        passed += 1
        print(f"PASS: {name}")
    else:
        failed += 1
        print(f"FAIL: {name}")


valid_specs = ContractSpecs(
    symbol="XAUUSD", digits=2, lot_size=100.0, min_volume=0.01, max_volume=50.0, volume_step=0.01,
    quote_currency="USD", deposit_currency="USD", conversion_rate_to_deposit=None, margin_requirement_per_lot=1000.0
)
invalid_specs = ContractSpecs(
    symbol="XAUUSD", digits=2, lot_size=100.0, min_volume=0.01, max_volume=50.0, volume_step=0.01,
    quote_currency="EUR", deposit_currency="USD", conversion_rate_to_deposit=None, margin_requirement_per_lot=1000.0
)

# 1. weak signal -> low allocation
mapper = RiskAllocationMapper()
r_weak = mapper.map_to_allocation_fraction(0.2)
check("F11.1 weak signal (0.2) -> low allocation, WEAK tier", r_weak.allocation_fraction < 0.05 and r_weak.tier == AllocationTier.WEAK)

# 2. strong signal -> higher allocation
r_strong = mapper.map_to_allocation_fraction(0.8)
check("F11.2 strong signal (0.8) -> meaningfully higher allocation than weak", r_strong.allocation_fraction > r_weak.allocation_fraction)
check("F11.2 strong signal -> STRONG tier", r_strong.tier == AllocationTier.STRONG)

# 3. exceptional signal -> allocation approaches cap
r_exceptional = mapper.map_to_allocation_fraction(0.95)
check("F11.3 exceptional signal (0.95) -> allocation at the cap", abs(r_exceptional.allocation_fraction - HARD_CAP_FRACTION) < 1e-9)
check("F11.3 exceptional tier", r_exceptional.tier == AllocationTier.EXCEPTIONAL)

# 4. allocation never exceeds 90% even for signal=1.0
r_max = mapper.map_to_allocation_fraction(1.0)
check("F11.4 allocation NEVER exceeds 90% cap even at signal=1.0", r_max.allocation_fraction <= HARD_CAP_FRACTION)

# 5. insufficient margin -> veto
checker = HardRiskVetoChecker()
result = checker.check(RiskVetoInputs(
    contract_specs=valid_specs, available_margin=100.0, required_margin=5000.0,
    current_exposure_lots=1.0, max_exposure_lots=5.0, basket_risk_percent=2.0, max_basket_risk_percent=15.0,
    execution_feasible=True, market_data_fresh=True, account_state_valid=True, proposed_volume=1.0,
    has_unresolved_position_state=False))
check("F11.5 insufficient margin -> vetoed", result.vetoed and RiskVetoReason.INSUFFICIENT_MARGIN in result.reasons)

# 6. invalid ContractSpecs -> veto
result = checker.check(RiskVetoInputs(
    contract_specs=invalid_specs, available_margin=10000.0, required_margin=1000.0,
    current_exposure_lots=1.0, max_exposure_lots=5.0, basket_risk_percent=2.0, max_basket_risk_percent=15.0,
    execution_feasible=True, market_data_fresh=True, account_state_valid=True, proposed_volume=1.0,
    has_unresolved_position_state=False))
check("F11.6 invalid ContractSpecs (unresolved currency conversion) -> vetoed", result.vetoed and RiskVetoReason.CONTRACT_SPECS_INVALID in result.reasons)

# 7. existing exposure reduces remaining allocation
controller = RiskBudgetController(configured_max_risk_budget=10000.0)
controller.reserve("basket1", 3000.0, account_equity=50000.0, current_exposure=1.0, available_margin=20000.0, now_ns=0)
budget_after_first = controller.snapshot(50000.0, 1.0, 20000.0)
check("F11.7 existing reservation reduces remainingRisk", budget_after_first.remaining_risk < 10000.0 * HARD_CAP_FRACTION)

# 8. new layer further reduces remaining allocation
controller.reserve("basket1", 2000.0, account_equity=50000.0, current_exposure=2.0, available_margin=18000.0, now_ns=1 * NS)
budget_after_second = controller.snapshot(50000.0, 2.0, 18000.0)
check("F11.8 second layer further reduces remainingRisk", budget_after_second.remaining_risk < budget_after_first.remaining_risk)
check("F11.8 allocatedRisk correctly accumulates (3000+2000=5000)", budget_after_second.allocated_risk == 5000.0)

# 9. closing a layer restores available capacity correctly
controller.release_partial("basket1", 2000.0)
budget_after_release = controller.snapshot(50000.0, 1.0, 20000.0)
check("F11.9 partial release restores capacity correctly (back to 3000 allocated)", budget_after_release.allocated_risk == 3000.0)
controller.release("basket1")
budget_after_full_release = controller.snapshot(50000.0, 0.0, 20000.0)
check("F11.9b full release restores all capacity", budget_after_full_release.allocated_risk == 0.0)

# 10. actual fill differs from expected -> state recalculates (see test_phase_f_basket.py for the full RiskBasketState version; here: raw recalculation function)
from risk_engine import RiskRecalculator, ActualFillResult
recalc = RiskRecalculator()
fills = [ActualFillResult(filled_volume=0.5, filled_price=2400.3, margin_used=500.0),  # actual differs from an originally "expected" 2400.0/0.5
         ActualFillResult(filled_volume=0.3, filled_price=2401.1, margin_used=300.0)]
total_vol, avg_price = recalc.recalculate_position(fills)
check("F11.10 recalculation uses ACTUAL fills, not an expected placeholder", abs(total_vol - 0.8) < 1e-9 and abs(avg_price - ((0.5*2400.3+0.3*2401.1)/0.8)) < 1e-6)

# 11. strong signal + bad execution -> veto (execution feasibility overrides a good signal)
result = checker.check(RiskVetoInputs(
    contract_specs=valid_specs, available_margin=10000.0, required_margin=1000.0,
    current_exposure_lots=1.0, max_exposure_lots=5.0, basket_risk_percent=2.0, max_basket_risk_percent=15.0,
    execution_feasible=False, market_data_fresh=True, account_state_valid=True, proposed_volume=1.0,
    has_unresolved_position_state=False))
check("F11.11 strong signal but execution NOT feasible -> vetoed regardless", result.vetoed and RiskVetoReason.SPREAD_OR_EXECUTION_FAILURE in result.reasons)

# 12. strong signal + stale data -> veto
result = checker.check(RiskVetoInputs(
    contract_specs=valid_specs, available_margin=10000.0, required_margin=1000.0,
    current_exposure_lots=1.0, max_exposure_lots=5.0, basket_risk_percent=2.0, max_basket_risk_percent=15.0,
    execution_feasible=True, market_data_fresh=False, account_state_valid=True, proposed_volume=1.0,
    has_unresolved_position_state=False))
check("F11.12 strong signal but stale data -> vetoed regardless", result.vetoed and RiskVetoReason.STALE_DATA in result.reasons)

# Bonus: DynamicLotSizer with valid vs invalid specs (directly exercises the audit-flagged pointValuePerLot fix)
sizer = DynamicLotSizer()
r = sizer.compute_lot(25.0, valid_specs)  # tickValuePerLot=1.0 here, so 25.0 risk -> 25 lots, within [0.01, 50] maxVolume
check("bonus: DynamicLotSizer with valid specs -> Valid result, real lot computed (not a naive default)", isinstance(r, LotSizingValid) and r.lot > 0)
r2 = sizer.compute_lot(500.0, invalid_specs)
check("bonus: DynamicLotSizer with invalid specs (unresolved currency) -> NoTrade, NEVER a silent unsafe default", isinstance(r2, LotSizingNoTrade))

print()
print(f"TOTAL: {passed} passed, {failed} failed")
if failed > 0:
    exit(1)
