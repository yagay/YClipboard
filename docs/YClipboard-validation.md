# YClipboard validation

- Upstream tree: `06a9cc4beaa6274b6f35b593d182201229947ece` (exact upstream import), main commit `9f67c4d2700e21918d93962cef5d72712a8de0bc`.
- Root and API 102 providers are experimental. They currently perform text snapshots with timed local IPC; unavailable and empty are distinct.
- No new storage or network code in privileged process, no clipboard data logged; sensitive marked clips return blocked.
- Image URI permissions, multi-file clipboard, dedicated Root networking daemon, native event-driven subscriptions, and device-specific SELinux behavior need additional implementation/verification.
- Local Expo prebuild succeeded; Gradle 9.0.0 distribution download failed with `java.net.SocketException: Network is unreachable`. Android SDK also not installed in this environment. No APK or native compile is claimed.
- Device regression: test both authorized modes, denial, disable, clipboard marked sensitive, empty text, app force stop, network change, local/remote loop suppression, and existing Shizuku/overlay/manual sharing/history synchronization. Confirm that system UI never crashes and Root transport disconnects when changing away from Root.

- Final JS/TS checks: lint, type-check, plugin build and document formatting completed; Jest 57/57 suites and 470/470 tests passed.
