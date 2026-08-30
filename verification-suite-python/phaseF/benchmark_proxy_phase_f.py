import os
"""PROXY BENCHMARK ONLY -- Python 3, this sandbox. NOT a JVM/Kotlin number. JVM/Kotlin performance verification remains PENDING."""
import time, sys
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "phaseF"))
from risk_engine import (ContractSpecs, DynamicLotSizer, RiskBudgetController, LayerDecisionEngine, LayerDecisionInputs, RiskAllocationMapper)

N = 100_000
specs = ContractSpecs("XAUUSD", 2, 100.0, 0.01, 50.0, 0.01, "USD", "USD", None, 1000.0)
sizer = DynamicLotSizer()
mapper = RiskAllocationMapper()
controller = RiskBudgetController(configured_max_risk_budget=1_000_000_000.0)  # large enough that 100k tiny reservations across 1000 baskets never hit the cap, isolating the raw performance measurement from cap-rejection branching
engine = LayerDecisionEngine(controller)

start = time.perf_counter()
for i in range(N):
    mapper.map_to_allocation_fraction(0.75)
    sizer.compute_lot(25.0, specs)
    engine.decide(LayerDecisionInputs(
        distance_trigger_met=True, thesis_valid=True, entry_confluence_still_valid=True,
        microstructure_aligned=True, execution_feasible=True, margin_available=True,
        proposed_risk_amount=1.0, basket_id=f"b_{i % 1000}", account_equity=50000.0,
        current_exposure_lots=1.0, available_margin=20000.0, now_ns=i))
elapsed = time.perf_counter() - start
print(f"N={N} full risk decision cycles (allocation mapping + lot sizing + layer decision + reservation)")
print(f"Total: {elapsed:.4f}s, {elapsed/N*1e6:.3f} us/cycle (Python proxy, NOT JVM)")
print()
print("JVM/Kotlin performance verification = PENDING.")
