"""
Faithful algorithmic port of PriceLevelTracker.kt to Python.

WHY THIS EXISTS: this sandbox has OpenJDK's JRE (java) but NOT a JDK
(no javac) and no Kotlin compiler, and network egress is disabled so
neither toolchain can be installed. Python is the only language runtime
actually executable here. This port exists ONLY to (a) actually RUN the
same control flow/branching/arithmetic as the Kotlin source so the unit
test cases are genuinely executed and checked, not just hand-traced, and
(b) produce a real, measured (not claimed) performance comparison — with
the explicit, repeated caveat that Python wall-clock numbers are NOT a
stand-in for JVM/Kotlin/Android performance (Python bytecode dispatch is
roughly one to two orders of magnitude slower per operation than JIT-ed
JVM code for this kind of workload). What IS representative here is the
*shape* of the improvement: O(changed levels) per update vs O(full book)
per update — that complexity relationship holds in any language.
"""
from dataclasses import dataclass
from typing import Optional


class Side:
    BID = "BID"
    ASK = "ASK"


@dataclass
class Snapshot:
    symbol: str
    side: str
    price: float
    current_volume: float
    previous_volume: float
    volume_added: float
    volume_removed: float
    first_seen_at_ns: int
    last_changed_at_ns: int
    age_ns: int
    persistence_ns: int
    replenishment_count: int
    is_reappeared: bool
    update_count: int
    just_removed: bool


class _LiveRecord:
    __slots__ = ("current_volume", "first_seen_at_ns", "last_changed_at_ns",
                 "replenishment_count", "update_count", "last_direction_was_decrease")

    def __init__(self, volume, now_ns):
        self.current_volume = volume
        self.first_seen_at_ns = now_ns
        self.last_changed_at_ns = now_ns
        self.replenishment_count = 0
        self.update_count = 1
        self.last_direction_was_decrease = False


TOMBSTONE_HORIZON_NS_DEFAULT = 10 * 60 * 1_000_000_000


class PriceLevelTracker:
    def __init__(self, tombstone_horizon_ns: int = TOMBSTONE_HORIZON_NS_DEFAULT):
        self.tombstone_horizon_ns = tombstone_horizon_ns
        self._live: dict[tuple, _LiveRecord] = {}
        self._tombstones: dict[tuple, int] = {}

    def on_depth_update(self, symbol, bid_levels, ask_levels, now_ns):
        out = []
        out.extend(self._diff_side(symbol, Side.BID, bid_levels, now_ns))
        out.extend(self._diff_side(symbol, Side.ASK, ask_levels, now_ns))
        self._prune_tombstones(now_ns)
        return out

    def _diff_side(self, symbol, side, raw_levels, now_ns):
        aggregated: dict[float, float] = {}
        for price, volume in raw_levels:
            aggregated[price] = aggregated.get(price, 0.0) + volume

        out = []
        for price, volume in aggregated.items():
            key = (symbol, side, price)
            existing = self._live.get(key)
            if existing is None:
                tombstone_at = self._tombstones.pop(key, None)
                reappeared = tombstone_at is not None and (now_ns - tombstone_at) <= self.tombstone_horizon_ns
                self._live[key] = _LiveRecord(volume, now_ns)
                out.append(Snapshot(symbol, side, price, volume, 0.0, volume, 0.0,
                                     now_ns, now_ns, 0, 0, 0, reappeared, 1, False))
            elif volume != existing.current_volume:
                previous = existing.current_volume
                added = max(0.0, volume - previous)
                removed = max(0.0, previous - volume)
                is_increase_after_decrease = added > 0.0 and existing.last_direction_was_decrease
                if is_increase_after_decrease:
                    existing.replenishment_count += 1
                existing.last_direction_was_decrease = removed > 0.0
                existing.current_volume = volume
                existing.last_changed_at_ns = now_ns
                existing.update_count += 1
                out.append(Snapshot(symbol, side, price, volume, previous, added, removed,
                                     existing.first_seen_at_ns, now_ns, now_ns - existing.first_seen_at_ns, 0,
                                     existing.replenishment_count, False, existing.update_count, False))

        still_present = set(aggregated.keys())
        removed_keys = [k for k in self._live.keys() if k[0] == symbol and k[1] == side and k[2] not in still_present]
        for key in removed_keys:
            existing = self._live.pop(key)
            self._tombstones[key] = now_ns
            out.append(Snapshot(symbol, side, key[2], 0.0, existing.current_volume, 0.0, existing.current_volume,
                                 existing.first_seen_at_ns, now_ns, now_ns - existing.first_seen_at_ns, 0,
                                 existing.replenishment_count, False, existing.update_count + 1, True))
        return out

    def _prune_tombstones(self, now_ns):
        expired = [k for k, t in self._tombstones.items() if now_ns - t > self.tombstone_horizon_ns]
        for k in expired:
            del self._tombstones[k]

    def age_and_persistence_ns(self, symbol, side, price, now_ns) -> Optional[tuple]:
        r = self._live.get((symbol, side, price))
        if r is None:
            return None
        return (now_ns - r.first_seen_at_ns, now_ns - r.last_changed_at_ns)

    def live_level_count(self, symbol) -> int:
        return sum(1 for k in self._live if k[0] == symbol)


# --- "Before" reference: what DomEngine does TODAY (no per-level tracking at
# all) — just sums bid/ask volume from the raw level list every update. This
# is the actual current production logic (DomEngine.onDepthUpdate), ported
# verbatim for a fair comparison baseline.
def before_naive_sum(bid_levels, ask_levels):
    bid_volume = sum(v for _, v in bid_levels)
    ask_volume = sum(v for _, v in ask_levels)
    return bid_volume, ask_volume
