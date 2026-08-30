"""
Executable validation of the ReplayCapture JSON-Lines WIRE FORMAT (field
names, null handling for a missing exchangeTs, nested level arrays, order
preservation across multiple lines). This validates the FORMAT design using
Python's json module, not Kotlin's org.json binding specifically -- but the
format itself (what fields exist, how null/arrays are represented) is
language-independent, and this is the one part of the Replay Capture design
that actually can be executed and checked in this sandbox.
"""
import json

lines = []

# Simulate ReplayCapture.encodeQuoteTick output
quote = {
    "type": "QUOTE_TICK", "symbol": "XAUUSD",
    "sourceTimestampMs": 1700000000100, "localReceivedAtMs": 1700000000000,
    "localReceivedAtNs": 123456789, "sequenceId": 1, "streamId": "quotes:XAUUSD",
    "bid": 2400.10, "ask": 2400.30, "bidVolume": 1.5, "askVolume": 2.0,
}
lines.append(json.dumps(quote))

# Simulate ReplayCapture.encodeDepthUpdate output, with a NULL source timestamp
# (the case where cTrader didn't supply one -- must round-trip as null, not 0)
depth = {
    "type": "DEPTH_UPDATE", "symbol": "XAUUSD",
    "sourceTimestampMs": None, "localReceivedAtMs": 1700000000050,
    "localReceivedAtNs": 123456999, "sequenceId": 2, "streamId": "quotes:XAUUSD",
    "bidLevels": [{"price": 2400.10, "volume": 1.5}, {"price": 2400.00, "volume": 0.8}],
    "askLevels": [{"price": 2400.30, "volume": 2.0}],
}
lines.append(json.dumps(depth))

# Write + read back as JSON-Lines, exactly as ReplayCapture/ReplayPlayer would.
path = "/tmp/replay_format_check.jsonl"
with open(path, "w") as f:
    for line in lines:
        f.write(line + "\n")

decoded = []
with open(path) as f:
    for line in f:
        line = line.strip()
        if line:
            decoded.append(json.loads(line))

ok = True
def check(name, cond):
    global ok
    print(("PASS: " if cond else "FAIL: ") + name)
    ok = ok and cond

check("order preserved: quote first", decoded[0]["type"] == "QUOTE_TICK")
check("order preserved: depth second", decoded[1]["type"] == "DEPTH_UPDATE")
check("quote fields intact", decoded[0]["bid"] == 2400.10 and decoded[0]["askVolume"] == 2.0)
check("null source timestamp round-trips as null (not 0)", decoded[1]["sourceTimestampMs"] is None)
check("nested bid levels array intact, order preserved", decoded[1]["bidLevels"][0]["price"] == 2400.10 and decoded[1]["bidLevels"][1]["price"] == 2400.00)
check("nested ask levels array intact", decoded[1]["askLevels"][0]["volume"] == 2.0)
check("sequenceId round-trips as int, not string", isinstance(decoded[0]["sequenceId"], int))

print()
print("ALL PASS" if ok else "SOME FAILED")
