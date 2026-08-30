"""
P1-A fix — PYTHON PROXY test, actually executed.

Proves classifyExecutionOutcome() never fabricates a "confirmed zero" fill
when filledLot is missing/invalid on a FILLED/PARTIAL_FILL result -- the
exact 5 required adversarial scenarios plus the "unchanged" sanity checks
for every status this function classifies, mirroring
ExecutionOutcomeTest.kt exactly.
"""
import sys, os
sys.path.insert(0, os.path.dirname(__file__))
from kotlin_proxy import classify_execution_outcome

passed = 0
failed = 0


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print(f"PASS: {name}")
    else:
        failed += 1
        print(f"FAIL: {name}  -- {detail}")


# === Required adversarial scenarios ===

check("1. FILLED + null filledLot -> KEEP_UNRESOLVED, never a confirmed zero",
      classify_execution_outcome("FILLED", None) == "KEEP_UNRESOLVED")

check("2. PARTIAL_FILL + null filledLot -> KEEP_UNRESOLVED",
      classify_execution_outcome("PARTIAL_FILL", None) == "KEEP_UNRESOLVED")

check("3a. FILLED + zero filledLot -> KEEP_UNRESOLVED (structurally decodable, self-contradictory)",
      classify_execution_outcome("FILLED", 0.0) == "KEEP_UNRESOLVED")
check("3b. FILLED + negative filledLot -> KEEP_UNRESOLVED",
      classify_execution_outcome("FILLED", -0.5) == "KEEP_UNRESOLVED")
check("3c. PARTIAL_FILL + zero filledLot -> KEEP_UNRESOLVED",
      classify_execution_outcome("PARTIAL_FILL", 0.0) == "KEEP_UNRESOLVED")
check("3d. PARTIAL_FILL + negative filledLot -> KEEP_UNRESOLVED",
      classify_execution_outcome("PARTIAL_FILL", -0.1) == "KEEP_UNRESOLVED")

check("4. valid FILLED (positive filledLot) -> KEEP_RESERVATION, unchanged",
      classify_execution_outcome("FILLED", 0.30) == "KEEP_RESERVATION")

check("5. valid PARTIAL_FILL (positive filledLot) -> KEEP_RESERVATION, unchanged",
      classify_execution_outcome("PARTIAL_FILL", 0.15) == "KEEP_RESERVATION")

# === Every other status, unaffected by this fix (no double-release / no new state transition) ===

check("null result -> KEEP_UNRESOLVED, unchanged", classify_execution_outcome(None, None) == "KEEP_UNRESOLVED")
check("REJECTED -> RELEASE_RESERVATION regardless of filledLot, unchanged",
      classify_execution_outcome("REJECTED", None) == "RELEASE_RESERVATION" and
      classify_execution_outcome("REJECTED", 0.0) == "RELEASE_RESERVATION")
check("FAILED -> RELEASE_RESERVATION regardless of filledLot, unchanged",
      classify_execution_outcome("FAILED", None) == "RELEASE_RESERVATION" and
      classify_execution_outcome("FAILED", 5.0) == "RELEASE_RESERVATION")

# === No double release / no new state: exactly 3 possible outcomes exist, never a 4th ===
all_outcomes = {
    classify_execution_outcome(None, None),
    classify_execution_outcome("REJECTED", None),
    classify_execution_outcome("FAILED", None),
    classify_execution_outcome("FILLED", None),
    classify_execution_outcome("FILLED", 0.0),
    classify_execution_outcome("FILLED", 1.0),
    classify_execution_outcome("PARTIAL_FILL", None),
    classify_execution_outcome("PARTIAL_FILL", 1.0),
}
check("no new state introduced -- only the 3 pre-existing outcomes ever appear",
      all_outcomes == {"KEEP_UNRESOLVED", "RELEASE_RESERVATION", "KEEP_RESERVATION"},
      f"got {all_outcomes}")

print(f"\nTOTAL: {passed} passed, {failed} failed")
sys.exit(1 if failed else 0)
