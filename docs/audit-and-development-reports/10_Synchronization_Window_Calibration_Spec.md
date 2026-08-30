# Synchronization-Window Calibration Harness — Specification

Status: SPECIFICATION ONLY. No harness code exists yet. This document
describes what one would need to build to responsibly derive a real value
for `CompositionRoot.maxSynchronizationWindowNs`, currently `null`
(uncalibrated, fails closed) by design — see `CompositionRoot`'s kdoc and
the P0-3 chat history.

## Why this exists
`computeMicrostructureAligned()` requires a synchronization-window
parameter to decide whether five per-source timestamps (`latestOfiAtNs`,
`latestQueueImbalanceAtNs`, `latestDepthAdjustedOfiAtNs`, `latestFlowAtNs`,
`latestMicropriceAtNs`) represent "the same decision snapshot." No
existing value anywhere in this codebase specifies this number, and one
must not be invented (see the P0-3 audit history for why). It has to come
from measurement against real market behavior.

## Current architecture note (documented, not a harness result)
As implemented today, all five sources are cached inside **one**
`onQuoteTick()` call, from the same `MarketEvent.QuoteTick`. Their
intra-event timestamp spread is therefore always exactly zero at the
moment they're cached — `MicrostructureSnapshotDiagnostics.spreadAcrossSourcesNs`
will read `0` whenever all five are populated, under the current wiring.
The window parameter exists anyway as **future protection**: if any of
these five engines is ever updated independently of the others (a
plausible future architecture change — e.g. per-engine async pipelines,
or additional data sources with their own cadence), the synchronization
check becomes load-bearing rather than a no-op. Calibration is about the
**staleness-relative-to-decision-moment** side of the check
(`nowNs - timestamp > window`), which is meaningful today, not the
cross-source spread side, which currently is not.

## What the harness needs to measure
1. **Input**: a recorded XAUUSD tick/depth replay stream (matching the
   existing project convention — see `docs/testing-plan.md` and the
   Phase A-H verification-suite structure — this harness should follow
   the same "recorded real data, not synthetic" discipline already
   established there).
2. **Instrumentation already available**: `CompositionRoot`'s
   `onMicrostructureSnapshot` callback (this round's addition) fires
   `MicrostructureSnapshotDiagnostics` on every evaluation reaching that
   point in the pipeline — `ofiAgeNs`, `queueImbalanceAgeNs`,
   `depthAdjustedOfiAgeNs`, `flowAgeNs`, `micropriceAgeNs`,
   `spreadAcrossSourcesNs`. A harness wires this callback and logs every
   emission alongside the eventual outcome (did `LayerDecisionEngine`
   return ADD? did the resulting trade perform well?).
3. **What "correct" would mean**: a window small enough that a genuinely
   stale source (price already moved meaningfully since that source's
   last update) is excluded, but large enough that XAUUSD's normal tick
   cadence during its most active sessions doesn't spuriously starve the
   gate (i.e., microstructureAligned should almost never fail *solely*
   because five real-time sources couldn't all be re-derived within an
   artificially tight window). This is an empirical trade-off requiring
   real tick-rate distribution data from replay, not a guess.
4. **Output**: a recommended `maxSynchronizationWindowNs` value (or a
   distribution/range with a documented rationale), to be supplied
   explicitly to `CompositionRoot`'s constructor — never hardcoded inside
   `computeMicrostructureAligned` or `CompositionRoot` itself.

## What this document is not
Not a threshold. Not a recommendation of any specific number. Not
implemented code. It exists so that when real XAUUSD replay data and a
harness are available, calibration has a clear, pre-agreed methodology
rather than being decided ad hoc.
