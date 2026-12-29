# YClipboard diagnostics

Settings → Logs → View combined diagnostics / Export combined diagnostics ZIP.

The ZIP contains a configuration/status snapshot, sampled JS events and app-side native events. It deliberately does not include the original console or Kotlin text logs. Those remain available under Export original detailed logs with a privacy warning. Review any raw log archive before sharing it.

The structured logs cover provider access and fallback, event/polling transitions, text/image/file writes, remote refresh and SignalR, clipboard uploads/downloads, history CRUD/synchronization and transfers, background task and recovery lifecycle, network routing, SMS forwarding, Gboard status/probe/import, config import/export, overlay and application updates.

Events include the source, component, operation, outcome, UTC timestamp, and only allowlisted numeric/Boolean/enum metadata. A configured provider is not proof it can read the clipboard. Event outcomes distinguish unavailable from blocked. Raw clipboard values, file names/paths/hashes, SMS codes, server URLs and authentication data are not arguments to the structured writer.

Repeated identical events are sampled; state transitions are retained. Each JS/native diagnostic file is capped at approximately 1 MiB per day and rotates when full. Diagnostic retention is seven days, with cleanup on subsequent logging. App-observed native service status is included; the external LSPosed manager, SystemUI/Gboard process logcat and the root daemon's own process logs are not independently collected. Gboard is probed only if already enabled and running in the configured scope, without starting the keyboard or reading history.

The existing Mobile debug UI and ordinary raw log level settings are preserved. Structured diagnostics are independent of the normal log level so warnings, recovery and status changes remain available.

For clipboard collection, `clipboard/detect/empty` means no collectable content was returned, while `unchanged` means the content matched the monitor's last observation. `listener/signal/silent` means foreground verification found a change without a corresponding event during the read, even though the Root or LSPosed listener was connected. Foreground verification uses the configured reader every five seconds and does not change provider priority or background access.

The sync snapshot includes `autoApplyRemoteClipboard`. Receiving or downloading an item is not evidence that the Android clipboard was written. Upgraded configurations without an explicit opt-in receive remote items without automatic application. Manual copy remains separate.

The optional remote text notification is separate from automatic clipboard writes. The notification is hidden on the lock screen. Its Copy action is only valid while its in-memory item is current (up to five minutes); if Android restarts the process, use history to copy it instead. Neither previews nor action data are written to diagnostic logs.
