# Clipboard stability

- Keep normal clipboard reads and history collection independent from server availability. Serialize local history writes and only update the deduplication cursor after a confirmed save; retry a transient write at most once.
- Use a separate explicit setting for automatic writes from remote sync. Missing/old configuration defaults to false; still receive, store and optionally download remote history. Leave explicit paste/download actions untouched.
- Verify old settings, foreground and background receives, option changes during a transfer, and history ordering while offline. No new Android permissions or hooks.

## Remote text notification

- Offer a separate Android setting, off by default. Display a bounded preview only for new remote text. Hide the notification behind the lock screen, and require an unlocked device before writing.
- The native, non-exported copy action is bound to exactly one current item in memory for up to five minutes. Disabling the feature or replacing the item invalidates stale actions. Suppress the echo of this explicit remote copy in automatic upload. Images and files retain the existing manual copy path.
