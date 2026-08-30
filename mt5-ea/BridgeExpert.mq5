//+------------------------------------------------------------------+
//| BridgeExpert.mq5                                                   |
//| Owner: MT5 EA — top-level entry point.                            |
//|                                                                    |
//| Per master spec section 27/10: this EA does NOT analyze the       |
//| market or make trading decisions. It only:                       |
//|   1. Polls commands_inbox for instructions from the Bridge Service |
//|   2. Executes them via BridgeCommandHandler                       |
//|   3. Reports results (ack) and position/account truth back        |
//|                                                                    |
//| KNOWN RELIABILITY GAP (documented, not silent) — REDUCED by audit  |
//| fix, not eliminated: a command file is now MOVED to                |
//| commands_processing (not deleted) before execution, and recovered  |
//| on next EA startup if the process dies mid-flight (see              |
//| RecoverOrphanedProcessingCommands()). This means a crash no longer  |
//| loses the record of a command entirely — but MT5 gives no reliable |
//| way to determine whether the trade itself executed before the      |
//| crash, so recovery reports an explicit "FAILED / unverified"        |
//| outcome rather than guessing. A human must check MT5 trade history |
//| for any recovered command before assuming its true outcome. This   |
//| remaining ambiguity is the same class of gap as the tracked        |
//| QUERY_COMMAND_STATUS TODO — see docs/testing-plan.md Phase 3.       |
//+------------------------------------------------------------------+
#property strict
#property version   "1.00"

#include "BridgeConfig.mqh"
#include "BridgeJson.mqh"
#include "BridgeFileIO.mqh"
#include "BridgeCommandHandler.mqh"

int g_tickCounter = 0;

//+------------------------------------------------------------------+
int OnInit()
{
   if(!BridgeFolderEnsure(BRIDGE_ROOT) ||
      !BridgeFolderEnsure(BRIDGE_INBOX_DIR) ||
      !BridgeFolderEnsure(BRIDGE_PROCESSING_DIR) ||
      !BridgeFolderEnsure(BRIDGE_ACK_DIR) ||
      !BridgeFolderEnsure(BRIDGE_POSITION_EVENTS_DIR))
   {
      Print("BridgeExpert: failed to ensure bridge folders exist under Common\\Files\\");
      return INIT_FAILED;
   }

   // FIX (per audit): recover from any command left in commands_processing
   // by a previous crash/restart BEFORE this run starts processing new
   // commands. We cannot know whether an orphaned command executed or not
   // (that ambiguity is inherent — see file-level comment above), so we
   // report it explicitly as FAILED with a clear reason rather than staying
   // silent, and quarantine the file instead of losing it entirely.
   RecoverOrphanedProcessingCommands();

   EventSetMillisecondTimer(BRIDGE_TIMER_INTERVAL_MS);
   Print("BridgeExpert: initialized, polling every ", BRIDGE_TIMER_INTERVAL_MS, "ms");
   return INIT_SUCCEEDED;
}

void OnDeinit(const int reason)
{
   EventKillTimer();
}

//+------------------------------------------------------------------+
void OnTimer()
{
   g_tickCounter++;

   ProcessInboxCommands();

   if(g_tickCounter % BRIDGE_ACCOUNT_SNAPSHOT_EVERY_N_TICKS == 0)
   {
      WriteAccountSnapshot();
      WriteOpenPositionPnlUpdates();
   }
}

//+------------------------------------------------------------------+
//| Scans commands_inbox for new command files, MOVES each into      |
//| commands_processing (not delete!) before executing, then deletes |
//| the processing copy only after the ack is successfully written.  |
//|                                                                    |
//| FIX (per audit) vs the old delete-immediately approach: this no   |
//| longer loses all record of a command if the EA crashes between    |
//| pickup and ack. On restart, RecoverOrphanedProcessingCommands()   |
//| finds it and reports an explicit uncertain-outcome ack instead of |
//| total silence. Duplicate processing is still prevented exactly as |
//| before — the file is out of commands_inbox the instant it's      |
//| picked up, so a second poll cycle can never see it again.        |
//+------------------------------------------------------------------+
void ProcessInboxCommands()
{
   string filename;
   long findHandle = FileFindFirst(BRIDGE_INBOX_DIR + "*.json", filename, FILE_COMMON);
   if(findHandle == INVALID_HANDLE) return;

   do
   {
      if(StringFind(filename, ".tmp") >= 0) continue;

      string inboxPath = BRIDGE_INBOX_DIR + filename;
      string processingPath = BRIDGE_PROCESSING_DIR + filename;

      // Move BEFORE reading/executing — this is the atomic "claim" step
      // that guarantees exactly-once pickup from commands_inbox.
      if(!BridgeMoveFile(inboxPath, processingPath))
      {
         Print("BridgeExpert: failed to move ", inboxPath, " to processing — will retry next tick");
         continue;
      }

      bool ok;
      string content = BridgeReadFileBinary(processingPath, ok);
      if(!ok)
      {
         Print("BridgeExpert: could not read claimed command file ", processingPath, " — leaving for recovery on restart");
         continue;
      }

      HandleCommandJson(content, processingPath);
   }
   while(FileFindNext(findHandle, filename));

   FileFindClose(findHandle);
}

void HandleCommandJson(const string json, const string processingPath)
{
   string clientCommandId = JsonGetString(json, "clientCommandId");
   if(clientCommandId == "")
   {
      Print("BridgeExpert: received command with no clientCommandId — cannot ack, quarantining: ", json);
      BridgeDeleteFile(processingPath); // nothing more we can do with an unidentifiable command
      return;
   }

   string type = JsonGetString(json, "type");
   string symbol = JsonGetString(json, "symbol");
   string direction = JsonGetString(json, "direction");
   double lot = JsonGetDouble(json, "lot");
   int gridLevel = JsonGetInt(json, "gridLevel");
   string positionId = JsonGetString(json, "positionId");
   double fraction = JsonGetDouble(json, "fractionToClose");

   BridgeExecutionOutcome outcome;

   if(type == "OPEN_POSITION")
      outcome = BridgeExecuteOpen(symbol, direction, lot, gridLevel);
   else if(type == "CLOSE_POSITION")
      outcome = BridgeExecuteClosePosition(positionId);
   else if(type == "CLOSE_BASKET")
      outcome = BridgeExecuteCloseBasket(symbol, direction); // P0-3 fix: previously `direction` was parsed above and discarded here
   else if(type == "PARTIAL_CLOSE_BASKET")
      outcome = BridgeExecutePartialCloseBasket(symbol, fraction, direction); // P0-3 fix: same
   else
   {
      BridgeOutcomeInit(outcome);
      outcome.status = "REJECTED";
      outcome.hasErrorReason = true;
      outcome.errorReason = "Unknown command type: " + type;
   }

   long executedAtMs = BridgeNowMs();
   string ackJson = BuildExecutionResultJson(
      clientCommandId, outcome.status,
      outcome.hasBrokerTicketId, outcome.brokerTicketId,
      outcome.hasFilledPrice, outcome.filledPrice,
      outcome.hasFilledLot, outcome.filledLot,
      executedAtMs,
      outcome.hasErrorReason, outcome.errorReason
   );

   string ackPath = BRIDGE_ACK_DIR + clientCommandId + ".json";
   if(!BridgeAtomicWrite(ackPath, ackJson))
   {
      Print("BridgeExpert: FAILED to write ack for ", clientCommandId, " — leaving processing copy for recovery on restart");
      return; // deliberately do NOT delete processingPath — recovery will pick it up
   }

   // Ack written successfully — safe to remove the processing copy now.
   BridgeDeleteFile(processingPath);
}

//+------------------------------------------------------------------+
//| Runs once at EA startup. Any file still in commands_processing    |
//| means the EA was picked-up-but-not-acked when it last stopped     |
//| (crash, manual removal from chart, terminal close, etc). We       |
//| cannot know whether the trade actually executed before the crash  |
//| — that ambiguity is real and documented, not hidden. We report an |
//| explicit FAILED ack with a clear reason so Android/Engine 3 gets  |
//| a signal instead of silence, then quarantine the file (not        |
//| delete) so a human can audit what happened.                       |
//+------------------------------------------------------------------+
void RecoverOrphanedProcessingCommands()
{
   string filename;
   long findHandle = FileFindFirst(BRIDGE_PROCESSING_DIR + "*.json", filename, FILE_COMMON);
   if(findHandle == INVALID_HANDLE) return;

   int recoveredCount = 0;
   do
   {
      string processingPath = BRIDGE_PROCESSING_DIR + filename;
      bool ok;
      string content = BridgeReadFileBinary(processingPath, ok);
      string clientCommandId = ok ? JsonGetString(content, "clientCommandId") : "";

      if(clientCommandId != "")
      {
         string ackJson = BuildExecutionResultJson(
            clientCommandId, "FAILED",
            false, "",
            false, 0,
            false, 0,
            BridgeNowMs(),
            true, "EA restarted while this command was in flight — actual outcome on the broker is UNVERIFIED. Check MT5 trade history manually before assuming this did or didn't execute."
         );
         BridgeAtomicWrite(BRIDGE_ACK_DIR + clientCommandId + ".json", ackJson);
         Print("BridgeExpert: recovered orphaned command ", clientCommandId, " — reported as FAILED/unverified, quarantining source file");
      }
      else
      {
         Print("BridgeExpert: found unreadable/unidentifiable orphaned file in processing dir: ", filename);
      }

      // Quarantine rather than delete — keeps a physical record for manual audit.
      string quarantinePath = BRIDGE_ROOT + "quarantine\\" + filename;
      BridgeFolderEnsure(BRIDGE_ROOT + "quarantine\\");
      BridgeMoveFile(processingPath, quarantinePath);
      recoveredCount++;
   }
   while(FileFindNext(findHandle, filename));

   FileFindClose(findHandle);
   if(recoveredCount > 0)
      Print("BridgeExpert: recovered ", recoveredCount, " orphaned command(s) from a previous run");
}

//+------------------------------------------------------------------+
//| Position truth reporting — decoupled from command execution so it |
//| also catches broker-side changes (SL/TP autoclose, manual trades  |
//| with our magic number, etc), not just our own commands.          |
//+------------------------------------------------------------------+
void OnTradeTransaction(const MqlTradeTransaction &trans, const MqlTradeRequest &request, const MqlTradeResult &result)
{
   if(trans.type != TRADE_TRANSACTION_DEAL_ADD) return;

   ulong dealTicket = trans.deal;
   if(!HistoryDealSelect(dealTicket)) return;

   long dealMagic = HistoryDealGetInteger(dealTicket, DEAL_MAGIC);
   if(dealMagic != BRIDGE_MAGIC_NUMBER) return; // only report positions this EA manages

   string symbol = HistoryDealGetString(dealTicket, DEAL_SYMBOL);
   ENUM_DEAL_ENTRY entryType = (ENUM_DEAL_ENTRY)HistoryDealGetInteger(dealTicket, DEAL_ENTRY);
   ulong positionId = HistoryDealGetInteger(dealTicket, DEAL_POSITION_ID);
   long asOfMs = BridgeNowMs();

   if(entryType == DEAL_ENTRY_IN)
   {
      if(!PositionSelectByTicket(positionId)) return;
      string direction = (PositionGetInteger(POSITION_TYPE) == POSITION_TYPE_BUY) ? "BUY" : "SELL";
      double lot = PositionGetDouble(POSITION_VOLUME);
      double entryPrice = PositionGetDouble(POSITION_PRICE_OPEN);

      // FIX (per audit): gridLevel is now decoded from the position comment
      // ("GL:<n>", written at open time in BridgeExecuteOpen) instead of
      // always reporting 0. Falls back to 0 only if the comment is missing
      // or unparseable (e.g. a manually-opened position with our magic
      // number by coincidence, or comment stripped by the broker).
      int gridLevel = BridgeParseGridLevelFromComment(PositionGetString(POSITION_COMMENT));

      string json = BuildPositionEventJson(
         "OPENED", IntegerToString(positionId), symbol,
         true, direction, true, lot, true, entryPrice,
         true, gridLevel, false, 0.0, asOfMs
      );
      string path = BRIDGE_POSITION_EVENTS_DIR + IntegerToString(asOfMs) + "_" + IntegerToString(positionId) + "_opened.json";
      BridgeAtomicWrite(path, json);
   }
   else if(entryType == DEAL_ENTRY_OUT || entryType == DEAL_ENTRY_OUT_BY)
   {
      if(PositionSelectByTicket(positionId))
      {
         double pnl = PositionGetDouble(POSITION_PROFIT);
         // P0-5 fix: this branch fires on ANY partial exit deal where the
         // position still exists (a partial close) -- the position's
         // volume has changed. Previously hasLot=false meant this event
         // never told the rest of the system that, so a stale pre-partial-
         // close lot silently stuck around all the way through
         // PositionStore/AccountState/GridState.
         double remainingLot = PositionGetDouble(POSITION_VOLUME);
         string json = BuildPositionEventJson(
            "UPDATED", IntegerToString(positionId), symbol,
            false, "", true, remainingLot, false, 0,
            false, 0, true, pnl, asOfMs
         );
         string path = BRIDGE_POSITION_EVENTS_DIR + IntegerToString(asOfMs) + "_" + IntegerToString(positionId) + "_updated.json";
         BridgeAtomicWrite(path, json);
      }
      else
      {
         string json = BuildPositionEventJson(
            "CLOSED", IntegerToString(positionId), symbol,
            false, "", false, 0, false, 0,
            false, 0, false, 0.0, asOfMs
         );
         string path = BRIDGE_POSITION_EVENTS_DIR + IntegerToString(asOfMs) + "_" + IntegerToString(positionId) + "_closed.json";
         BridgeAtomicWrite(path, json);
      }
   }
}

//+------------------------------------------------------------------+
//| Periodic account truth — independent of trade events since       |
//| balance/equity/margin drift continuously with price.             |
//+------------------------------------------------------------------+
void WriteAccountSnapshot()
{
   double balance = AccountInfoDouble(ACCOUNT_BALANCE);
   double equity = AccountInfoDouble(ACCOUNT_EQUITY);
   double freeMargin = AccountInfoDouble(ACCOUNT_MARGIN_FREE);
   double marginLevel = AccountInfoDouble(ACCOUNT_MARGIN_LEVEL);
   bool hasMarginLevel = (AccountInfoDouble(ACCOUNT_MARGIN) > 0); // margin level is meaningless/0 with no open margin used

   string json = BuildAccountSnapshotJson(balance, equity, freeMargin, hasMarginLevel, marginLevel, BridgeNowMs());
   BridgeAtomicWrite(BRIDGE_ACCOUNT_SNAPSHOT, json);
}

//+------------------------------------------------------------------+
//| Periodic PnL refresh for our open positions — deal events alone   |
//| don't capture continuous unrealized P/L drift between trades.     |
//+------------------------------------------------------------------+
void WriteOpenPositionPnlUpdates()
{
   long asOfMs = BridgeNowMs();
   for(int i = PositionsTotal() - 1; i >= 0; i--)
   {
      ulong ticket = PositionGetTicket(i);
      if(!PositionSelectByTicket(ticket)) continue;
      if(PositionGetInteger(POSITION_MAGIC) != BRIDGE_MAGIC_NUMBER) continue;

      string symbol = PositionGetString(POSITION_SYMBOL);
      double pnl = PositionGetDouble(POSITION_PROFIT);
      // P0-5 fix (defense in depth, same reasoning as the deal-event path
      // above): also carry current volume on the periodic PnL refresh, so
      // any lot change is reflected even if a deal-event UPDATED message
      // was ever missed.
      double currentLot = PositionGetDouble(POSITION_VOLUME);

      string json = BuildPositionEventJson(
         "UPDATED", IntegerToString(ticket), symbol,
         false, "", true, currentLot, false, 0,
         false, 0, true, pnl, asOfMs
      );
      string path = BRIDGE_POSITION_EVENTS_DIR + IntegerToString(asOfMs) + "_" + IntegerToString(ticket) + "_pnl.json";
      BridgeAtomicWrite(path, json);
   }
}

//+------------------------------------------------------------------+
//| Approximate epoch-ms. CAVEAT (be honest, not falsely precise):    |
//| MQL5 has no direct wall-clock-ms-since-epoch function. TimeGMT()  |
//| has 1-SECOND resolution only — the sub-second part below is      |
//| approximated from GetTickCount(), which is NOT synced to wall     |
//| clock (it's ms since terminal/system start). Treat asOfMs as      |
//| accurate to about ±1 second, not true millisecond precision, when |
//| comparing against Android/Bridge Service timestamps.              |
//+------------------------------------------------------------------+
long BridgeNowMs()
{
   return (long)TimeGMT() * 1000 + (long)(GetTickCount() % 1000);
}

//+------------------------------------------------------------------+
//| Decodes the "GL:<n>" tag written into the position comment at    |
//| open time. Returns 0 (with no error signal available here — the  |
//| caller just gets 0) if the comment doesn't match the expected    |
//| shape, e.g. a pre-existing manually-opened position.             |
//+------------------------------------------------------------------+
int BridgeParseGridLevelFromComment(const string comment)
{
   string prefix = "GL:";
   int pos = StringFind(comment, prefix);
   if(pos < 0) return 0;
   string numPart = StringSubstr(comment, pos + StringLen(prefix));
   return (int)StringToInteger(numPart);
}
