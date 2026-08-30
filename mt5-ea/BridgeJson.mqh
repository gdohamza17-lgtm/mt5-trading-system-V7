//+------------------------------------------------------------------+
//| BridgeJson.mqh                                                    |
//| Owner: MT5 EA                                                     |
//| DELIBERATELY NOT a general-purpose JSON library. MQL5 has no      |
//| built-in JSON support, and the messages in mt5-bridge-protocol.md |
//| are all FLAT (no nesting, no arrays) by design specifically so    |
//| this kind of minimal parser is sufficient and auditable. If the   |
//| protocol ever needs nested/array fields, this file needs a real   |
//| rewrite — don't patch around that limitation here.                |
//+------------------------------------------------------------------+
#property strict

//--- escapes a string for safe embedding inside a JSON string value
string JsonEscape(const string s)
{
   string out = s;
   StringReplace(out, "\\", "\\\\");
   StringReplace(out, "\"", "\\\"");
   StringReplace(out, "\n", "\\n");
   StringReplace(out, "\r", "\\r");
   return out;
}

//--- finds the raw (unescaped-quotes-stripped) value span for "key": <value>
//--- handles quoted-string values and bare values (number/null) — nothing else
string JsonFindRawValue(const string json, const string key, bool &found)
{
   string pattern = "\"" + key + "\"";
   int keyPos = StringFind(json, pattern);
   if(keyPos < 0) { found = false; return ""; }

   int colonPos = StringFind(json, ":", keyPos + StringLen(pattern));
   if(colonPos < 0) { found = false; return ""; }

   int len = StringLen(json);
   int i = colonPos + 1;
   while(i < len)
   {
      ushort c = StringGetCharacter(json, i);
      if(c == ' ' || c == '\t' || c == '\n' || c == '\r') { i++; continue; }
      break;
   }
   if(i >= len) { found = false; return ""; }

   ushort first = StringGetCharacter(json, i);
   if(first == '"')
   {
      int start = i + 1;
      int j = start;
      while(j < len)
      {
         ushort cj = StringGetCharacter(json, j);
         if(cj == '\\') { j += 2; continue; }
         if(cj == '"') break;
         j++;
      }
      found = true;
      string raw = StringSubstr(json, start, j - start);
      StringReplace(raw, "\\\"", "\"");
      StringReplace(raw, "\\\\", "\\");
      return raw;
   }

   int start2 = i;
   int j2 = i;
   while(j2 < len)
   {
      ushort cj = StringGetCharacter(json, j2);
      if(cj == ',' || cj == '}' || cj == '\n' || cj == '\r') break;
      j2++;
   }
   found = true;
   string raw2 = StringSubstr(json, start2, j2 - start2);
   StringTrimLeft(raw2);
   StringTrimRight(raw2);
   return raw2;
}

bool JsonIsNull(const string json, const string key)
{
   bool found;
   string v = JsonFindRawValue(json, key, found);
   return found && v == "null";
}

string JsonGetString(const string json, const string key, const string def = "")
{
   bool found;
   string v = JsonFindRawValue(json, key, found);
   if(!found || v == "null") return def;
   return v;
}

double JsonGetDouble(const string json, const string key, const double def = 0.0)
{
   bool found;
   string v = JsonFindRawValue(json, key, found);
   if(!found || v == "null" || v == "") return def;
   return StringToDouble(v);
}

long JsonGetLong(const string json, const string key, const long def = 0)
{
   bool found;
   string v = JsonFindRawValue(json, key, found);
   if(!found || v == "null" || v == "") return def;
   return StringToInteger(v);
}

int JsonGetInt(const string json, const string key, const int def = 0)
{
   return (int)JsonGetLong(json, key, (long)def);
}

//+------------------------------------------------------------------+
//| Builders — match protocol.py's to_json() field-for-field.        |
//+------------------------------------------------------------------+

string JsonNumOrNull(const bool hasValue, const double value, const int digits = 5)
{
   if(!hasValue) return "null";
   return DoubleToString(value, digits);
}

string JsonStrOrNull(const bool hasValue, const string value)
{
   if(!hasValue) return "null";
   return "\"" + JsonEscape(value) + "\"";
}

string BuildExecutionResultJson(
   const string clientCommandId,
   const string status,          // "FILLED" | "REJECTED" | "PARTIAL_FILL" | "FAILED"
   const bool hasBrokerTicketId, const string brokerTicketId,
   const bool hasFilledPrice, const double filledPrice,
   const bool hasFilledLot, const double filledLot,
   const long executedAtMs,
   const bool hasErrorReason, const string errorReason
)
{
   string j = "{";
   j += "\"clientCommandId\":\"" + JsonEscape(clientCommandId) + "\",";
   j += "\"status\":\"" + status + "\",";
   j += "\"brokerTicketId\":" + JsonStrOrNull(hasBrokerTicketId, brokerTicketId) + ",";
   j += "\"filledPrice\":" + JsonNumOrNull(hasFilledPrice, filledPrice, 5) + ",";
   j += "\"filledLot\":" + JsonNumOrNull(hasFilledLot, filledLot, 2) + ",";
   j += "\"executedAtMs\":" + IntegerToString(executedAtMs) + ",";
   j += "\"errorReason\":" + JsonStrOrNull(hasErrorReason, errorReason);
   j += "}";
   return j;
}

string BuildPositionEventJson(
   const string eventType,       // "OPENED" | "UPDATED" | "CLOSED"
   const string positionId,
   const string symbol,
   const bool hasDirection, const string direction,
   const bool hasLot, const double lot,
   const bool hasEntryPrice, const double entryPrice,
   const bool hasGridLevel, const int gridLevel,
   const bool hasCurrentPnl, const double currentPnl,
   const long asOfMs
)
{
   string j = "{";
   j += "\"eventType\":\"" + eventType + "\",";
   j += "\"positionId\":\"" + JsonEscape(positionId) + "\",";
   j += "\"symbol\":\"" + JsonEscape(symbol) + "\",";
   j += "\"direction\":" + JsonStrOrNull(hasDirection, direction) + ",";
   j += "\"lot\":" + JsonNumOrNull(hasLot, lot, 2) + ",";
   j += "\"entryPrice\":" + JsonNumOrNull(hasEntryPrice, entryPrice, 5) + ",";
   j += "\"gridLevel\":" + (hasGridLevel ? IntegerToString(gridLevel) : "null") + ",";
   j += "\"currentPnl\":" + JsonNumOrNull(hasCurrentPnl, currentPnl, 2) + ",";
   j += "\"asOfMs\":" + IntegerToString(asOfMs);
   j += "}";
   return j;
}

string BuildAccountSnapshotJson(
   const double balance,
   const double equity,
   const double freeMargin,
   const bool hasMarginLevel, const double marginLevelPercent,
   const long asOfMs
)
{
   string j = "{";
   j += "\"balance\":" + DoubleToString(balance, 2) + ",";
   j += "\"equity\":" + DoubleToString(equity, 2) + ",";
   j += "\"freeMargin\":" + DoubleToString(freeMargin, 2) + ",";
   j += "\"marginLevelPercent\":" + JsonNumOrNull(hasMarginLevel, marginLevelPercent, 2) + ",";
   j += "\"asOfMs\":" + IntegerToString(asOfMs);
   j += "}";
   return j;
}
