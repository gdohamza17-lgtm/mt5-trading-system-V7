//+------------------------------------------------------------------+
//| BridgeConfig.mqh                                                  |
//| Owner: MT5 EA — shared paths/constants.                           |
//| All paths are relative to the MQL5 "Common\Files" root because we |
//| use FILE_COMMON everywhere: an external process (the Python       |
//| Bridge Service) needs a stable OS path independent of which       |
//| specific terminal instance/ID is running, and FILE_COMMON gives   |
//| that (typically under                                             |
//| C:\Users\<user>\AppData\Roaming\MetaQuotes\Terminal\Common\Files\) |
//| MUST match IPC_BASE_DIR in the Bridge Service's .env exactly.     |
//+------------------------------------------------------------------+
#property strict

#define BRIDGE_ROOT              "bridge\\"
#define BRIDGE_INBOX_DIR         "bridge\\commands_inbox\\"
#define BRIDGE_PROCESSING_DIR    "bridge\\commands_processing\\"
#define BRIDGE_ACK_DIR           "bridge\\commands_ack\\"
#define BRIDGE_POSITION_EVENTS_DIR "bridge\\position_events\\"
#define BRIDGE_ACCOUNT_SNAPSHOT  "bridge\\account_snapshot.json"

// Poll interval for scanning commands_inbox — MUST match POLL_INTERVAL_MS
// in the Bridge Service's .env (150ms default there). This is a TRIGGER
// frequency, not a latency guarantee — measure actual round-trip time,
// don't assume it from this number (per master spec section 28).
#define BRIDGE_TIMER_INTERVAL_MS 150

// How many timer ticks between account snapshot writes (150ms * 7 ~= 1s).
#define BRIDGE_ACCOUNT_SNAPSHOT_EVERY_N_TICKS 7

// Magic number used to tag every position this EA opens, so
// OnTradeTransaction can distinguish "our" positions from any others that
// might exist on the same account (manual trades, other EAs).
#define BRIDGE_MAGIC_NUMBER 990011
