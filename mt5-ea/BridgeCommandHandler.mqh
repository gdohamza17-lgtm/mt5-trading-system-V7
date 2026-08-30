//+------------------------------------------------------------------+
//| BridgeCommandHandler.mqh                                          |
//| Owner: MT5 EA                                                     |
//| Executes ONLY what it's told — no market analysis, no re-deciding.|
//| Per master spec section 27/10: this layer receives                |
//| ExecutionCommand-equivalents and executes, nothing more.          |
//+------------------------------------------------------------------+
#property strict
#include <Trade\Trade.mqh>
#include "BridgeConfig.mqh"

CTrade bridgeTrade;

struct BridgeExecutionOutcome
{
   string status;             // FILLED | REJECTED | PARTIAL_FILL | FAILED
   bool   hasBrokerTicketId;
   string brokerTicketId;
   bool   hasFilledPrice;
   double filledPrice;
   bool   hasFilledLot;
   double filledLot;
   bool   hasErrorReason;
   string errorReason;
};

void BridgeOutcomeInit(BridgeExecutionOutcome &o)
{
   o.status = "FAILED";
   o.hasBrokerTicketId = false; o.brokerTicketId = "";
   o.hasFilledPrice = false; o.filledPrice = 0;
   o.hasFilledLot = false; o.filledLot = 0;
   o.hasErrorReason = true; o.errorReason = "Unhandled command type";
}

//+------------------------------------------------------------------+
//| Direction validation fix (this round). BEFORE this fix, every one |
//| of the three call sites below used `(direction == "BUY") ? X : Y`,|
//| meaning ANY malformed, empty, mis-cased, or unexpected direction  |
//| string SILENTLY fell through to the SELL/POSITION_TYPE_SELL       |
//| branch -- a malformed command from an upstream bug (JSON parse   |
//| error, a future Kotlin enum rename, encoding corruption over the |
//| wire) would never be rejected; it would silently place or target |
//| a SELL order/position instead of failing loudly. This is exactly |
//| the "smart guess instead of NO TRADE" failure mode this file's   |
//| own header explicitly disclaims ("per master spec section 27/10:|
//| ... executes, nothing more") and that OPEN_POSITION's existing   |
//| non-positive-lot / symbol-not-available checks already reject    |
//| loudly for other malformed inputs -- direction had no equivalent |
//| check. Fixed once, here, reused by all three call sites: returns |
//| true only for the exact strings "BUY" or "SELL"; anything else   |
//| (empty, "buy" lowercase, "SEL", garbage, a future 3rd enum value)|
//| is rejected, never defaulted.                                    |
//+------------------------------------------------------------------+
bool BridgeParseDirection(const string direction, ENUM_POSITION_TYPE &outType)
{
   if(direction == "BUY") { outType = POSITION_TYPE_BUY; return true; }
   if(direction == "SELL") { outType = POSITION_TYPE_SELL; return true; }
   return false;
}

//+------------------------------------------------------------------+
//| OPEN_POSITION                                                     |
//+------------------------------------------------------------------+
// FIX (per audit): gridLevel used to be lost after open — MT5 has no
// native field for it. It is now encoded into the position's comment as
// "GL:<n>" at open time, and decoded back out of POSITION_COMMENT in
// OnTradeTransaction (see BridgeExpert.mq5). This closes the gap where
// OPENED position events always reported gridLevel=0.
BridgeExecutionOutcome BridgeExecuteOpen(const string symbol, const string direction, const double lot, const int gridLevel)
{
   BridgeExecutionOutcome o; BridgeOutcomeInit(o);

   // Direction validation fix (this round): reject anything that isn't
   // exactly "BUY" or "SELL" BEFORE any order is sent -- see
   // BridgeParseDirection()'s header comment above for why this exists.
   ENUM_POSITION_TYPE wantType;
   if(!BridgeParseDirection(direction, wantType))
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "Invalid direction (expected exactly \"BUY\" or \"SELL\"): \"" + direction + "\"";
      return o;
   }

   if(lot <= 0)
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "Non-positive lot: " + DoubleToString(lot, 2);
      return o;
   }
   if(!SymbolSelect(symbol, true))
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "Symbol not available in Market Watch: " + symbol;
      return o;
   }

   string comment = "GL:" + IntegerToString(gridLevel);
   bridgeTrade.SetExpertMagicNumber(BRIDGE_MAGIC_NUMBER);
   bool sent = (wantType == POSITION_TYPE_BUY)
      ? bridgeTrade.Buy(lot, symbol, 0, 0, 0, comment)
      : bridgeTrade.Sell(lot, symbol, 0, 0, 0, comment);

   uint retcode = bridgeTrade.ResultRetcode();
   if(!sent || (retcode != TRADE_RETCODE_DONE && retcode != TRADE_RETCODE_DONE_PARTIAL))
   {
      o.status = "FAILED";
      o.hasErrorReason = true;
      o.errorReason = "OrderSend failed, retcode=" + IntegerToString(retcode) + " (" + bridgeTrade.ResultRetcodeDescription() + ")";
      return o;
   }

   o.status = (retcode == TRADE_RETCODE_DONE) ? "FILLED" : "PARTIAL_FILL";

   // FIX (per audit): ResultDeal() alone is a deal ticket, NOT reliably the
   // resulting POSITION ticket in every account mode. Every deal carries a
   // DEAL_POSITION_ID field that MT5 sets correctly to the actual affected
   // position in BOTH netting and hedging modes — that is the correct,
   // mode-independent way to resolve the position ticket. Falls back to the
   // raw deal ticket only if the history lookup fails for some reason
   // (flagged via errorReason so it's never a silent wrong assumption).
   ulong dealTicket = bridgeTrade.ResultDeal();
   ulong resolvedPositionId = dealTicket;
   bool positionIdResolved = false;
   if(HistorySelect(TimeCurrent() - 60, TimeCurrent() + 60) && HistoryDealSelect(dealTicket))
   {
      resolvedPositionId = (ulong)HistoryDealGetInteger(dealTicket, DEAL_POSITION_ID);
      positionIdResolved = true;
   }

   o.hasBrokerTicketId = true;
   o.brokerTicketId = IntegerToString(resolvedPositionId);
   if(!positionIdResolved)
   {
      o.hasErrorReason = true;
      o.errorReason = "WARNING: could not resolve DEAL_POSITION_ID via history lookup — brokerTicketId falls back to raw deal ticket " + IntegerToString(dealTicket) + ", verify manually";
   }
   o.hasFilledPrice = true; o.filledPrice = bridgeTrade.ResultPrice();
   o.hasFilledLot = true; o.filledLot = bridgeTrade.ResultVolume();
   return o;
}

//+------------------------------------------------------------------+
//| CLOSE_POSITION                                                    |
//+------------------------------------------------------------------+
BridgeExecutionOutcome BridgeExecuteClosePosition(const string positionIdStr)
{
   BridgeExecutionOutcome o; BridgeOutcomeInit(o);

   ulong ticket = (ulong)StringToInteger(positionIdStr);
   if(!PositionSelectByTicket(ticket))
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "Position ticket not found (already closed?): " + positionIdStr;
      return o;
   }

   bool ok = bridgeTrade.PositionClose(ticket);
   uint retcode = bridgeTrade.ResultRetcode();

   if(!ok || (retcode != TRADE_RETCODE_DONE && retcode != TRADE_RETCODE_DONE_PARTIAL))
   {
      o.status = "FAILED";
      o.hasErrorReason = true;
      o.errorReason = "PositionClose failed, retcode=" + IntegerToString(retcode) + " (" + bridgeTrade.ResultRetcodeDescription() + ")";
      return o;
   }

   // P0-4 fix: DONE_PARTIAL means the broker only closed PART of this
   // position -- reporting that as a blanket "FILLED" with the
   // pre-close requested volume (the old behavior) told the rest of the
   // system the position was fully gone when it wasn't. Mirrors the
   // OPEN path's existing correct pattern exactly.
   o.status = (retcode == TRADE_RETCODE_DONE) ? "FILLED" : "PARTIAL_FILL";
   o.hasBrokerTicketId = true; o.brokerTicketId = positionIdStr;
   o.hasFilledPrice = true; o.filledPrice = bridgeTrade.ResultPrice();
   o.hasFilledLot = true; o.filledLot = bridgeTrade.ResultVolume();
   return o;
}

//+------------------------------------------------------------------+
//| CLOSE_BASKET — every open position for this symbol + our magic   |
//| + POSITION_TYPE matching [direction] ("BUY" or "SELL")            |
//+------------------------------------------------------------------+
// P0-3 fix (this round): BEFORE this round, this function selected by
// symbol + magic ONLY -- no direction filter existed anywhere in it, so
// a CLOSE_BASKET intended for one direction closed EVERY position for
// the symbol, both directions, unconditionally. If a BUY basket and a
// SELL basket were both open on the same symbol (permitted by
// CampaignTracker/OpportunityDetector -- see the P0-3 chat report),
// closing BUY would also close SELL. AFTER this round: [direction] is
// required and filtered via POSITION_TYPE, MT5's own native per-ticket
// field -- no new encoding invented, same pattern already used on the
// outbound position-sync side (see BridgeExpert.mq5's existing
// `(PositionGetInteger(POSITION_TYPE) == POSITION_TYPE_BUY) ? "BUY" :
// "SELL"` conversion) and the same "BUY"/direction string convention
// BridgeExecuteOpen() above already uses.
BridgeExecutionOutcome BridgeExecuteCloseBasket(const string symbol, const string direction)
{
   BridgeExecutionOutcome o; BridgeOutcomeInit(o);
   // Direction validation fix (this round): reject anything that isn't
   // exactly "BUY" or "SELL" BEFORE scanning any position -- previously
   // `(direction == "BUY") ? POSITION_TYPE_BUY : POSITION_TYPE_SELL`
   // silently treated any malformed direction as SELL, which for a
   // basket-close command means a malformed/corrupted command could
   // silently close SELL positions when BUY (or nothing at all) was
   // actually intended. See BridgeParseDirection()'s header comment.
   ENUM_POSITION_TYPE wantType;
   if(!BridgeParseDirection(direction, wantType))
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "Invalid direction (expected exactly \"BUY\" or \"SELL\"): \"" + direction + "\"";
      return o;
   }
   int closedCount = 0;
   int failCount = 0;
   double totalRequestedLot = 0;
   double totalActualClosedLot = 0; // P0-6: ground truth, from ResultVolume() per position, never assumed
   bool hadPartialFill = false;

   for(int i = PositionsTotal() - 1; i >= 0; i--)
   {
      ulong ticket = PositionGetTicket(i);
      if(!PositionSelectByTicket(ticket)) continue;
      if(PositionGetString(POSITION_SYMBOL) != symbol) continue;
      if(PositionGetInteger(POSITION_MAGIC) != BRIDGE_MAGIC_NUMBER) continue;
      if((ENUM_POSITION_TYPE)PositionGetInteger(POSITION_TYPE) != wantType) continue; // P0-3 fix: the direction filter

      totalRequestedLot += PositionGetDouble(POSITION_VOLUME);

      bool ok = bridgeTrade.PositionClose(ticket);
      uint retcode = bridgeTrade.ResultRetcode();
      // P0-6 fix: a bool true from PositionClose() does NOT mean the
      // full position closed -- retcode can be DONE_PARTIAL, and the
      // actual closed volume for THIS position is ResultVolume(), not
      // whatever was requested.
      if(ok && (retcode == TRADE_RETCODE_DONE || retcode == TRADE_RETCODE_DONE_PARTIAL))
      {
         closedCount++;
         totalActualClosedLot += bridgeTrade.ResultVolume();
         if(retcode == TRADE_RETCODE_DONE_PARTIAL) hadPartialFill = true;
      }
      else
      {
         failCount++;
      }
   }

   if(closedCount == 0 && failCount == 0)
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "No open " + direction + " positions found for symbol " + symbol;
      return o;
   }
   if(failCount > 0 && closedCount == 0)
   {
      o.status = "FAILED";
      o.hasErrorReason = true; o.errorReason = "All " + IntegerToString(failCount) + " close attempts failed";
      return o;
   }

   bool allFullyClosed = (failCount == 0) && !hadPartialFill && (totalActualClosedLot >= totalRequestedLot - 0.0001);
   o.status = allFullyClosed ? "FILLED" : "PARTIAL_FILL";
   o.hasFilledLot = true; o.filledLot = totalActualClosedLot; // the REAL total closed volume, not the requested one
   o.hasErrorReason = failCount > 0;
   if(failCount > 0) o.errorReason = IntegerToString(failCount) + " of " + IntegerToString(closedCount + failCount) + " positions failed to close";
   return o;
}

//+------------------------------------------------------------------+
//| PARTIAL_CLOSE_BASKET — close `fraction` of total lot for symbol  |
//| + POSITION_TYPE matching [direction], filtered BEFORE the target  |
//| lot (totalLot * fraction) is even computed -- see P0-3 note below |
//+------------------------------------------------------------------+
BridgeExecutionOutcome BridgeExecutePartialCloseBasket(const string symbol, const double fraction, const string direction)
{
   BridgeExecutionOutcome o; BridgeOutcomeInit(o);
   // Direction validation fix (this round): same reasoning as
   // BridgeExecuteCloseBasket above -- reject malformed direction before
   // any ticket is even scanned, rather than silently treating it as SELL.
   ENUM_POSITION_TYPE wantType;
   if(!BridgeParseDirection(direction, wantType))
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "Invalid direction (expected exactly \"BUY\" or \"SELL\"): \"" + direction + "\"";
      return o;
   }

   if(fraction <= 0 || fraction >= 1)
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "fractionToClose out of (0,1) range: " + DoubleToString(fraction, 4);
      return o;
   }

   double totalLot = 0;
   ulong tickets[]; ArrayResize(tickets, 0);
   double lots[]; ArrayResize(lots, 0);

   // P0-3 fix (this round): BEFORE this round, this loop selected by
   // symbol + magic only, so `tickets[]`/`totalLot` (and therefore
   // `target` below) were built from BOTH directions' positions mixed
   // together -- ticket selection walked PositionsTotal() index order,
   // NOT grouped by direction, so a PARTIAL_CLOSE_BASKET meant for BUY
   // could select and close SELL tickets, potentially INCREASING net
   // directional exposure instead of reducing it. AFTER this round: the
   // POSITION_TYPE filter runs INSIDE this same accumulation loop --
   // tickets[]/lots[]/totalLot are direction-homogeneous by construction
   // before `target` is ever computed, not filtered afterward.
   for(int i = PositionsTotal() - 1; i >= 0; i--)
   {
      ulong ticket = PositionGetTicket(i);
      if(!PositionSelectByTicket(ticket)) continue;
      if(PositionGetString(POSITION_SYMBOL) != symbol) continue;
      if(PositionGetInteger(POSITION_MAGIC) != BRIDGE_MAGIC_NUMBER) continue;
      if((ENUM_POSITION_TYPE)PositionGetInteger(POSITION_TYPE) != wantType) continue; // P0-3 fix: the direction filter, applied BEFORE target is computed

      int n = ArraySize(tickets);
      ArrayResize(tickets, n + 1);
      ArrayResize(lots, n + 1);
      tickets[n] = ticket;
      lots[n] = PositionGetDouble(POSITION_VOLUME);
      totalLot += lots[n];
   }

   if(totalLot <= 0)
   {
      o.status = "REJECTED";
      o.hasErrorReason = true; o.errorReason = "No open " + direction + " positions found for symbol " + symbol;
      return o;
   }

   double target = totalLot * fraction; // totalLot is already direction-filtered -- target can never reach across into the other direction's tickets
   double closedSoFar = 0; // P0-6: ground truth from ResultVolume(), never the requested amount
   int failCount = 0;

   for(int i = 0; i < ArraySize(tickets) && closedSoFar < target; i++)
   {
      double remaining = target - closedSoFar;
      bool ok;
      uint retcode;
      if(lots[i] <= remaining)
      {
         ok = bridgeTrade.PositionClose(tickets[i]);
      }
      else
      {
         ok = bridgeTrade.PositionClosePartial(tickets[i], remaining);
      }
      retcode = bridgeTrade.ResultRetcode();
      // P0-6 fix: whichever branch above ran, the ACTUAL closed amount
      // for this attempt is ResultVolume() -- not lots[i]/remaining. A
      // DONE_PARTIAL retcode means less than requested actually closed.
      if(ok && (retcode == TRADE_RETCODE_DONE || retcode == TRADE_RETCODE_DONE_PARTIAL))
      {
         closedSoFar += bridgeTrade.ResultVolume();
      }
      else
      {
         failCount++;
      }
   }

   if(closedSoFar <= 0)
   {
      o.status = "FAILED";
      o.hasErrorReason = true; o.errorReason = "Partial close achieved 0 lots (fail count=" + IntegerToString(failCount) + ")";
      return o;
   }

   o.status = (closedSoFar >= target - 0.0001) ? "FILLED" : "PARTIAL_FILL";
   o.hasFilledLot = true; o.filledLot = closedSoFar;
   o.hasErrorReason = failCount > 0;
   if(failCount > 0) o.errorReason = IntegerToString(failCount) + " individual close attempts failed during partial close";
   return o;
}
