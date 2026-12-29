# Clipboard monitor recovery

1. Model an event transport which connects but never delivers events, and a foreground transition during an in-flight read.
2. Keep the existing provider order and clipboard data protections. During Android foreground only, use a 5-second verification read for connected Root/LSPosed listeners. An event is still the fast path; pause every watchdog from the background or when transport stops. Queue foreground rechecks rather than dropping them.
3. Distinguish empty/unchanged/failed reads and changes found by foreground verification without a delivery. Do not log clipboard payloads. Confirm recovery, no duplicate callback, no background watchdog, and no changes to Gboard or stored data.
