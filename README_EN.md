<h1 align="center">YClipboard</h1>

YClipboard is based on Jeric-X/SyncClipboard Mobile and retains its features and MIT license. The Android application ID is `com.yagay.yclipboard`.

[GitHub Actions](https://github.com/yagay/YClipboard/actions/workflows/yclipboard-debug.yml?query=branch%3Arewrite) builds a self-contained arm64-v8a Debug APK for `rewrite` as the `YClipboard-arm64-debug` artifact.

<p align="center"><a href="README.md">中文</a> | English</p>

<p align="center"><strong>Clipboard sync and history for Android and iOS</strong></p>

<p align="center"><a href="https://syncclipboard.top/en/mobile/">Documentation</a> · <a href="https://github.com/yagay/YClipboard/actions/workflows/yclipboard-debug.yml?query=branch%3Arewrite">Download the latest release</a></p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/en-dark-home.webp">
    <img src="docs/screenshots/en-light-home.webp" width="38%" alt="Remote and local clipboards">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/en-dark-history.webp">
    <img src="docs/screenshots/en-light-history.webp" width="38%" alt="Clipboard history">
  </picture>
</p>

## Features

- Copy and paste text, images, and files across devices.
- Sync automatically in the foreground or manually using the share menu, home screen widgets, or app shortcuts.
- Search clipboard history, mark favorites, and create custom categories. Sync history across devices with the official server.
- On Android, sync in the background, use Quick Settings tiles, and automatically upload verification codes from SMS messages.

Use the official SyncClipboard server, the desktop app’s built-in server, WebDAV, or S3-compatible storage.

### Reading the Clipboard in the Background on Android

Android 10 and later restrict background clipboard access. Choose one method under Settings → Background Tasks → Background Clipboard Access:

- **Overlay window**: Works without extra tools by reading through an invisible overlay.
- **Shizuku**: Requires Shizuku to be installed and authorized.
- **App mode**: At the top of Settings you can switch between Non-root and Root. Non-root only shows options available to regular apps and installs no LSPosed hooks (clipboard bridge, engine, notification capture, local-network grant, Gboard enhancement) and skips root log collection; Root additionally shows the LSPosed group and enables those features. Root settings are preserved when switching modes, so switching back to Root restores them directly.
- **Xposed (LSPosed)**: The APK includes an LSPosed module (libxposed API 102, requires LSPosed 2.0+). Enable the SyncClipboard module in LSPosed Manager with the System UI scope (also enable the System scope for notification verification code upload, Android 17 local network compatibility or background clipboard access), restart System UI or the device, then turn on “Read clipboard via Xposed” under Settings → LSPosed. The module listens for clipboard changes in the System UI process and serves text and images to the app on demand; in root mode a `system_server` hook allows System UI and the app to read the clipboard in the background (Android 17 restriction), and clipboard monitoring stays active when the app goes to the background.

### Remote Text Notification and Diagnostic Logs

- **Remote text notification**: On Android, enable “Remote text notification” under Settings → Sync and History to show a preview of new remote plain text in the notification shade (hidden on the lock screen). The text is written to the clipboard only after you tap Copy on the notification with the device unlocked. A separate explicit switch, “Apply remote items to system clipboard” (off by default), controls automatic clipboard writes; when off, remote items are only saved to history. See [docs/remote-notification.md](docs/remote-notification.md).
- **Structured diagnostics**: Under Logs & Debug you can view a combined diagnostic snapshot and export a combined diagnostics ZIP (snapshot + structured JS/native events + module logs). Log export also attempts to collect module/LSPosed/Xposed logcat tags, LSPosed log directories and Magisk/KernelSU logs via root into `module_root_*.txt`. See [docs/diagnostics.md](docs/diagnostics.md).

### SystemUI Background Sync Engine (Xposed, Optional)

The LSPosed module in the same APK also contains a pure SystemUI background sync engine ported from syncclipboard-xposed. Enable “Enable background tasks” under Settings → Background Tasks, then turn on “SystemUI background sync engine (Xposed)”. The app pushes the current servers and sync settings to System UI with encryption; even if the app process is reclaimed, System UI keeps listening to clipboard changes, uploading, polling/SignalR downloading, and syncing history on its own. When enabled, the engine takes over background upload/download; switching modes only gates JS background sync at runtime and keeps the app's JS background switch settings, which are restored when switching back to In-app mode.

At the top of Settings → LSPosed you can choose the background sync mode (In-app / SystemUI engine / Root network module); each mode only shows its own switches. With the engine enabled, “Engine advanced settings” lets you configure battery saver/screen-off/mobile-data policies, SignalR push, engine log buffer, auto-saving downloaded media, notification verification code upload and cleanup, Android 17 local network permission compatibility, and the KernelSU/Magisk Root network module (source in `root-module/`). Attachments downloaded by the engine are published as pasteable `content://` items via `XposedClipboardProvider` (`clipboard-transfer` authority); Implementations are switched by options and only one runs at a time: clipboard reads (overlay/Shizuku/Xposed) are mutually exclusive, SMS forwarding and notification verification code upload are mutually exclusive, verification code upload can use either the in-app implementation or the SystemUI engine, and history sync can use either the in-app implementation or the SystemUI engine (engine history is merged into app history). See [docs/systemui-engine.md](docs/systemui-engine.md) for details.

### Gboard Enhancement (Optional)

The same APK is also an LSPosed module. Under Settings → LSPosed → Gboard clipboard enhancement you can independently enable the following features (off by default; requires LSPosed 2.0+ / API 102 with the SyncClipboard module and the Google Gboard scope enabled in LSPosed):

- **Native history retention**: extend Gboard's native clipboard history query limit and retention days for recognized unpinned history queries and age cleanup only.
- **Sensitive clipboard protection**: keep system-marked sensitive clipboard contents away from the Gboard enhancements.
- **History exchange**: temporarily show SyncClipboard plain-text history in Gboard's clipboard panel, or automatically import native Gboard text history deduplicated by hash.
- **Manual import**: explicitly read Gboard's clipboard history and import selected items; no keystroke collection and no direct writes to Gboard's private database.
- **Keyboard gestures**: quick spacebar swipe to switch Chinese/English, swipe up on keys to enter symbols, and hide the comma long-press emoji shortcut.

See [docs/gboard-enhancement.md](docs/gboard-enhancement.md) for details and device validation steps.

## Development

### Install Dependencies

```bash
npm install
```

### Generate Native Projects

```bash
npm run prebuild:android  # Android only
npm run prebuild:ios      # iOS only
npm run prebuild          # All available platforms
```

### Debug Run

```bash
# Android
npm run android

# iOS
npm run ios
```

### Build APK

```bash
npm run build:apk
```

### Other Commands

```bash
# Type check
npm run type-check

# Lint
npm run lint

# Auto-fix linting issues
npm run lint:fix

# Format documents (JSON/Markdown)
npm run format-docs

# Build Expo native plugins
npm run plugin:build
```

## Open Source Dependencies

### Cross-platform

| Purpose                                 | Projects                                                                                                                                                                                                                                                                        |
| --------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| App frameworks                          | [React](https://github.com/react/react), [React Native](https://github.com/react/react-native), [Expo](https://github.com/expo/expo)                                                                                                                                            |
| JavaScript engine                       | [Hermes](https://github.com/meta/hermes)                                                                                                                                                                                                                                        |
| Navigation and paging                   | [React Navigation](https://github.com/react-navigation/react-navigation), [Screens](https://github.com/software-mansion/react-native-screens), [Pager View](https://github.com/callstack/react-native-pager-view)                                                               |
| Lists and layout                        | [FlashList](https://github.com/Shopify/flash-list), [Safe Area Context](https://github.com/appandflow/react-native-safe-area-context)                                                                                                                                           |
| Animations and gestures                 | [Reanimated](https://github.com/software-mansion/react-native-reanimated), [Gesture Handler](https://github.com/software-mansion/react-native-gesture-handler)                                                                                                                  |
| Native menus and shortcuts              | [React Native Menu](https://github.com/react-native-menu/menu), [Expo Quick Actions](https://github.com/EvanBacon/expo-quick-actions)                                                                                                                                           |
| Vector graphics                         | [React Native SVG](https://github.com/software-mansion/react-native-svg)                                                                                                                                                                                                        |
| Icons                                   | [Expo Vector Icons](https://github.com/expo/vector-icons), [React Native Feather](https://github.com/yigithanyucedag/react-native-feather), [Hugeicons](https://github.com/hugeicons/hugeicons) (Free Stroke Rounded, [MIT](https://hugeicons.com/docs/faqs/license-questions)) |
| State and storage                       | [Zustand](https://github.com/pmndrs/zustand), [Async Storage](https://github.com/react-native-async-storage/async-storage)                                                                                                                                                      |
| Network status and HTTP                 | [NetInfo](https://github.com/react-native-netinfo/react-native-netinfo), [Axios](https://github.com/axios/axios)                                                                                                                                                                |
| Real-time sync (JavaScript and Android) | [SignalR](https://github.com/dotnet/aspnetcore)                                                                                                                                                                                                                                 |
| WebDAV and S3 response parsing          | [xmldom](https://github.com/xmldom/xmldom)                                                                                                                                                                                                                                      |
| Content hashing and S3 signing          | [js-sha256](https://github.com/emn178/js-sha256)                                                                                                                                                                                                                                |
| Localization                            | [i18next](https://github.com/i18next/i18next), [react-i18next](https://github.com/i18next/react-i18next)                                                                                                                                                                        |
| Chinese word segmentation               | [segmentit](https://github.com/linonetwo/segmentit)                                                                                                                                                                                                                             |
| Grapheme boundaries in text previews    | [unicode-segmenter](https://github.com/cometkim/unicode-segmenter)                                                                                                                                                                                                              |
| Logging                                 | [React Native Logs](https://github.com/mowispace/react-native-logs)                                                                                                                                                                                                             |

### Native modules

| Purpose                                         | Projects                                                                                                 |
| ----------------------------------------------- | -------------------------------------------------------------------------------------------------------- |
| Android background clipboard access             | [Shizuku](https://github.com/RikkaApps/Shizuku), [Shizuku API](https://github.com/RikkaApps/Shizuku-API) |
| Android notifications and file access           | [AndroidX](https://github.com/androidx/androidx)                                                         |
| Android file transfers                          | [OkHttp](https://github.com/lysine-dev/okhttp), [Okio](https://github.com/lysine-dev/okio)               |
| Android connection handling and message parsing | [RxJava](https://github.com/ReactiveX/RxJava), [Gson](https://github.com/google/gson)                    |
| Alternative JavaScript engine for Android       | [JavaScriptCore](https://github.com/react-native-community/jsc-android-buildscripts)                     |
| Real-time sync on iOS                           | [SignalR Client for Swift](https://github.com/dotnet/signalr-client-swift)                               |
| ZIP archives on iOS                             | [ZIPFoundation](https://github.com/weichsel/ZIPFoundation)                                               |

### Development and testing

| Purpose                           | Projects                                                                                                                                                                                                     |
| --------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Type checking and definitions     | [TypeScript](https://github.com/microsoft/TypeScript), [DefinitelyTyped](https://github.com/DefinitelyTyped/DefinitelyTyped)                                                                                 |
| Module resolution and patches     | [Babel Module Resolver](https://github.com/tleunen/babel-plugin-module-resolver), [patch-package](https://github.com/ds300/patch-package)                                                                    |
| Linting                           | [ESLint](https://github.com/eslint/eslint), [typescript-eslint](https://github.com/typescript-eslint/typescript-eslint)                                                                                      |
| React and React Native lint rules | [eslint-plugin-react](https://github.com/jsx-eslint/eslint-plugin-react), [eslint-plugin-react-native](https://github.com/intellicode/eslint-plugin-react-native)                                            |
| Formatting                        | [Prettier](https://github.com/prettier/prettier), [eslint-config-prettier](https://github.com/prettier/eslint-config-prettier), [eslint-plugin-prettier](https://github.com/prettier/eslint-plugin-prettier) |
| Unit tests                        | [Jest](https://github.com/jestjs/jest), [JUnit](https://github.com/junit-team/junit4)                                                                                                                        |
| Component tests                   | [React Native Testing Library](https://github.com/callstack/react-native-testing-library), [Test Renderer](https://github.com/mdjastrzebski/test-renderer)                                                   |
| Database tests                    | [sql.js](https://github.com/sql-js/sql.js)                                                                                                                                                                   |
