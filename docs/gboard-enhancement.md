# Gboard clipboard enhancement

This is an Android-only optional section in YClipboard, not another APK or another clipboard provider mode. It requires an API 102 LSPosed framework with remote preferences. Add Google Gboard (`com.google.android.inputmethod.latin`) to the YClipboard scope and start or restart Gboard once. The section is disabled by default and can be toggled independently of Root, LSPosed SystemUI, Shizuku and overlay modes.

- Native Gboard history: extend recognized recent/unpinned, non-promotion queries to 10–500 rows and 1–90 days. Explicit age cleanup is extended only for the exact recognized three-clause selection; original cleanup is never made more aggressive. Pinned and manual-deletion queries are untouched. Gboard may have additional internal UI caps or provider overloads not matched by this release.
- Sensitive clip protection: uses Android's explicit sensitive metadata within Gboard only. This can affect Gboard's native paste. It does not read keystrokes or try to infer passwords from text. Old history may contain sensitive content.
- Manual import: separately opt in, open Gboard's native clipboard panel, return to Settings and request a bounded text preview. The operation targets only a declared, observed Gboard clipboard collection URI, uses the recognized text schema, and returns a maximum of 30 text items (up to 4000 chars each). Select items and explicitly confirm import. Unknown schemas fail closed. Images, files, pinned metadata, and continuous database-to-database transfer are not implemented. Existing YClipboard history and system clipboard functionality remain available.
- Deduplication: import uses the existing SyncClipboard canonical text hash and regular long-text file representation, skips matching history including deleted records, and does not set the system clipboard. If history sync is enabled, explicitly imported records follow the existing server sync policy.
- No background history export, direct private database writes, world-readable config, new network connection, or keyboard-input capture. Preview IPC uses a signature-protected, package-targeted broadcast and bounded reply. Config is stored in framework remote preferences, not in the existing provider settings. Hook diagnostics report registered vs actual matched operations without clipboard text.

## Source and compatibility references

The implementation was informed by the Gboard provider query and retention approach in [KeyFlux](https://github.com/NawafCode/KeyFlux) (MIT) and the libxposed API 102 service/remote preference APIs. It uses its own strict selection recognition and package-scoped discovery; it does not include KeyFlux's other keyboard features or its DexKit list/adapter reconstruction. Other Gboard history projects were analyzed as design references only.

## Device validation

1. Check that the same APK launches with the module disabled, that existing YClipboard modes/sync still work, and Gboard's original clipboard works.
2. Add Gboard in LSPosed scope, restart Gboard once, open the new settings section. Check injected-process count and refresh hook diagnostics.
3. Enable retention and open Gboard's own history. Check the query-match and cleanup-match diagnostics independently. Verify pinned/manual deletions and any internal Gboard display limits.
4. Enable manual import, reopen native Gboard history, request a preview and select a few safe, non-sensitive items including one already in YClipboard. Confirm duplicate is skipped. Try turning off the feature, an unsupported schema, and a process restart.
5. Confirm sensitive-marked clips are unavailable to Gboard with protection enabled, then disable protection and test native behavior. Verify Root/SystemUI provider selection remains unchanged and configuration changes do not require a device reboot.
