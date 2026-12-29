<h1 align="center">YClipboard</h1>

YClipboard 是基于 Jeric-X/SyncClipboard Mobile 的分支，保留原项目功能和 MIT 许可。Android 包名为 `com.yagay.yclipboard`。

[GitHub Actions](https://github.com/yagay/YClipboard/actions/workflows/yclipboard-debug.yml?query=branch%3Arewrite) 为 `rewrite` 构建内置 JavaScript 的 arm64-v8a Debug APK，构建产物为 `YClipboard-arm64-debug`。

<p align="center">中文 | <a href="README_EN.md">English</a></p>

<p align="center"><strong>适用于 Android 和 iOS 的剪贴板同步与历史记录管理工具</strong></p>

<p align="center"><a href="https://syncclipboard.top/mobile/">使用文档</a> · <a href="https://github.com/yagay/YClipboard/actions/workflows/yclipboard-debug.yml?query=branch%3Arewrite">下载最新版本</a></p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/zh-dark-home.webp">
    <img src="docs/screenshots/zh-light-home.webp" width="38%" alt="首页的远程和本地剪贴板">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/screenshots/zh-dark-history.webp">
    <img src="docs/screenshots/zh-light-history.webp" width="38%" alt="剪贴板历史记录">
  </picture>
</p>

## 功能

- 跨设备复制粘贴文本、图片和文件
- 前台自动同步，也可通过分享菜单、桌面小组件或应用快捷方式手动同步
- 历史记录支持搜索、收藏和自定义分类，使用官方服务器时还可跨设备同步
- Android 还支持后台自动同步、快捷设置磁贴和自动上传短信验证码

支持 SyncClipboard 官方服务器、桌面客户端内置服务器、WebDAV 和 S3 兼容存储。

### Android 后台读取剪贴板

Android 10 及以上限制应用在后台读取剪贴板。可在「设置 → 后台任务 → 后台剪贴板读取」中选择悬浮窗或 Shizuku，或在「设置 → LSPosed」中开启 Xposed 读取：

- **悬浮窗**：无需额外工具，通过不可见悬浮窗读取。
- **Shizuku**：安装并授权 Shizuku 后读取。
- **运行模式**：设置页顶部可在「非 root / root」之间切换。非 root 只显示普通应用可用选项，且不安装任何 LSPosed 钩子（剪贴板桥、引擎、通知截获、局域网补权、Gboard 增强），也不执行 root 日志采集；root 模式额外显示「LSPosed」分组并启用这些能力。切换模式保留 root 配置，切回 root 可直接恢复。
- **Xposed（LSPosed）**：安装包内置 LSPosed 模块（libxposed API 102，需 LSPosed 2.0+）。在 LSPosed 管理器中启用 SyncClipboard 模块，作用域选择「系统界面」（使用通知验证码上传、Android 17 局域网权限兼容或后台剪贴板访问放行时还需勾选「系统」），重启系统界面或设备后，在应用内开启「通过 Xposed 读取剪贴板」。模块在系统界面进程中监听剪贴板变化，并按需向应用提供文本和图片内容；root 模式下 `system_server` 钩子会放行 SystemUI 与应用在后台读取剪贴板（Android 17 限制），应用进入后台仍保留剪贴板监听。

### 远端文字通知与诊断日志

- **远端文字通知**：Android 端可在「设置 → 同步和历史记录」开启「远端文字通知」，收到新的远端纯文本时在通知栏显示预览（锁屏隐藏），点击通知中的「复制」且设备已解锁后才写入系统剪贴板。另有显式开关「自动写入系统剪贴板」（默认关闭），关闭时远端内容只保存到历史，不会替换当前剪贴板内容。详见 [docs/remote-notification.md](docs/remote-notification.md)。
- **结构化诊断日志**：日志与调试设置中可查看综合诊断快照、导出综合诊断 ZIP（状态快照 + 结构化 JS/原生事件 + 模块日志）。导出日志时会尝试通过 Root 采集 logcat 中本模块/LSPosed/Xposed 相关标签、LSPosed 日志目录以及 Magisk/KernelSU 日志，写入 `module_root_*.txt` 一并打包。详见 [docs/diagnostics.md](docs/diagnostics.md)。

### SystemUI 后台同步引擎（Xposed，可选）

同一 APK 的 LSPosed 模块还包含移植自 syncclipboard-xposed 的纯 SystemUI 后台同步引擎。在「设置 → 后台任务」中开启「启用后台任务」后，打开「SystemUI 后台同步引擎（Xposed）」，应用会把当前服务器与同步配置加密下发到系统界面进程；之后即使应用进程被回收，系统界面仍会独立完成剪贴板监听、自动上传、远端轮询/SignalR 下载与历史同步。开启后由引擎接管后台上传/下载；切换模式只做运行时门控并保留应用内 JS 后台开关配置，切回应用内模式后原开关直接恢复。

「设置 → LSPosed」顶部可选择后台同步模式（应用内 / SystemUI 引擎 / Root 联网模块），不同模式只显示对应开关；引擎模式下还可在「引擎高级设置」中配置省电/息屏/移动网络策略、SignalR 推送、引擎日志缓冲、自动保存下载媒体、通知验证码自动上传与清理、Android 17 局域网权限兼容以及 KernelSU/Magisk Root 联网模块（源码位于 `root-module/`）。引擎下载的附件会通过 `XposedClipboardProvider`（`clipboard-transfer` authority）发布为可粘贴的 `content://` 内容；不同实现通过选项切换、同一时间只启用一种：剪贴板读取（悬浮窗/Shizuku/Xposed）互斥，短信转发与通知验证码上传互斥，短信验证码上传可选应用内或 SystemUI 引擎实现，历史同步可选应用内或 SystemUI 引擎（引擎历史会合并进应用历史）。详细说明见 [docs/systemui-engine.md](docs/systemui-engine.md)。

### Gboard 增强（可选）

同一 APK 同时是 LSPosed 模块，可在「设置 → LSPosed → Gboard 剪贴板增强」中独立开启以下功能（默认关闭，需 LSPosed 2.0+ / API 102，并在 LSPosed 中启用 SyncClipboard 模块及「Google Gboard」作用域）：

- **原生历史保留**：扩展 Gboard 原生剪贴板历史的查询条数与保留天数，仅调整已识别的未置顶历史查询与过期清理。
- **敏感剪贴板保护**：不让 Gboard 增强读取系统标记为敏感的剪贴板内容。
- **历史交换**：在 Gboard 剪贴板面板中临时显示 SyncClipboard 的纯文本历史，或把 Gboard 原生文本历史按哈希去重后自动导入。
- **手动导入**：显式读取 Gboard 剪贴板历史并选择条目导入，不采集按键、不直接写入 Gboard 私有数据库。
- **键盘手势增强**：空格键快滑切换中英文、按键上滑输入符号、隐藏逗号键长按表情入口。

详细说明与验证步骤见 [docs/gboard-enhancement.md](docs/gboard-enhancement.md)。

## 开发

### 安装依赖

```bash
npm install
```

### 生成原生项目

```bash
npm run prebuild:android  # 仅 Android
npm run prebuild:ios      # 仅 iOS
npm run prebuild          # 所有可用平台
```

### 调试运行

```bash
# Android
npm run android

# iOS
npm run ios
```

### 构建 APK

```bash
npm run build:apk
```

### 其他命令

```bash
# 类型检查
npm run type-check

# 代码检查
npm run lint

# 自动修复代码问题
npm run lint:fix

# 格式化文档（JSON/Markdown）
npm run format-docs

# 构建 Expo 原生插件
npm run plugin:build
```

## 开源依赖

### 跨平台

| 用途                            | 项目                                                                                                                                                                                                                                                                            |
| ------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 应用框架                        | [React](https://github.com/react/react)、[React Native](https://github.com/react/react-native)、[Expo](https://github.com/expo/expo)                                                                                                                                            |
| JavaScript 引擎                 | [Hermes](https://github.com/meta/hermes)                                                                                                                                                                                                                                        |
| 导航与分页                      | [React Navigation](https://github.com/react-navigation/react-navigation)、[Screens](https://github.com/software-mansion/react-native-screens)、[Pager View](https://github.com/callstack/react-native-pager-view)                                                               |
| 列表与布局                      | [FlashList](https://github.com/Shopify/flash-list)、[Safe Area Context](https://github.com/appandflow/react-native-safe-area-context)                                                                                                                                           |
| 动画与手势                      | [Reanimated](https://github.com/software-mansion/react-native-reanimated)、[Gesture Handler](https://github.com/software-mansion/react-native-gesture-handler)                                                                                                                  |
| 原生菜单与快捷操作              | [React Native Menu](https://github.com/react-native-menu/menu)、[Expo Quick Actions](https://github.com/EvanBacon/expo-quick-actions)                                                                                                                                           |
| 矢量绘图                        | [React Native SVG](https://github.com/software-mansion/react-native-svg)                                                                                                                                                                                                        |
| 图标                            | [Expo Vector Icons](https://github.com/expo/vector-icons)、[React Native Feather](https://github.com/yigithanyucedag/react-native-feather)、[Hugeicons](https://github.com/hugeicons/hugeicons) (Free Stroke Rounded, [MIT](https://hugeicons.com/docs/faqs/license-questions)) |
| 状态与本地存储                  | [Zustand](https://github.com/pmndrs/zustand)、[Async Storage](https://github.com/react-native-async-storage/async-storage)                                                                                                                                                      |
| 网络状态与 HTTP 请求            | [NetInfo](https://github.com/react-native-netinfo/react-native-netinfo)、[Axios](https://github.com/axios/axios)                                                                                                                                                                |
| 实时同步（JavaScript、Android） | [SignalR](https://github.com/dotnet/aspnetcore)                                                                                                                                                                                                                                 |
| WebDAV 和 S3 响应解析           | [xmldom](https://github.com/xmldom/xmldom)                                                                                                                                                                                                                                      |
| 内容哈希与 S3 签名              | [js-sha256](https://github.com/emn178/js-sha256)                                                                                                                                                                                                                                |
| 多语言支持                      | [i18next](https://github.com/i18next/i18next)、[react-i18next](https://github.com/i18next/react-i18next)                                                                                                                                                                        |
| 中文分词                        | [segmentit](https://github.com/linonetwo/segmentit)                                                                                                                                                                                                                             |
| 长文本预览的字素切分            | [unicode-segmenter](https://github.com/cometkim/unicode-segmenter)                                                                                                                                                                                                              |
| 日志                            | [React Native Logs](https://github.com/mowispace/react-native-logs)                                                                                                                                                                                                             |

### 原生模块

| 用途                         | 项目                                                                                                     |
| ---------------------------- | -------------------------------------------------------------------------------------------------------- |
| Android 后台读取剪贴板       | [Shizuku](https://github.com/RikkaApps/Shizuku)、[Shizuku API](https://github.com/RikkaApps/Shizuku-API) |
| Android 通知与文件访问       | [AndroidX](https://github.com/androidx/androidx)                                                         |
| Android 文件传输             | [OkHttp](https://github.com/lysine-dev/okhttp)、[Okio](https://github.com/lysine-dev/okio)               |
| Android 连接管理与消息解析   | [RxJava](https://github.com/ReactiveX/RxJava)、[Gson](https://github.com/google/gson)                    |
| Android 备用 JavaScript 引擎 | [JavaScriptCore](https://github.com/react-native-community/jsc-android-buildscripts)                     |
| iOS 实时同步                 | [SignalR Client for Swift](https://github.com/dotnet/signalr-client-swift)                               |
| iOS 文件压缩与解压           | [ZIPFoundation](https://github.com/weichsel/ZIPFoundation)                                               |

### 开发与测试

| 用途                           | 项目                                                                                                                                                                                                         |
| ------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 类型检查与类型定义             | [TypeScript](https://github.com/microsoft/TypeScript)、[DefinitelyTyped](https://github.com/DefinitelyTyped/DefinitelyTyped)                                                                                 |
| 模块解析与补丁                 | [Babel Module Resolver](https://github.com/tleunen/babel-plugin-module-resolver)、[patch-package](https://github.com/ds300/patch-package)                                                                    |
| 代码检查                       | [ESLint](https://github.com/eslint/eslint)、[typescript-eslint](https://github.com/typescript-eslint/typescript-eslint)                                                                                      |
| React 与 React Native 检查规则 | [eslint-plugin-react](https://github.com/jsx-eslint/eslint-plugin-react)、[eslint-plugin-react-native](https://github.com/intellicode/eslint-plugin-react-native)                                            |
| 代码格式化                     | [Prettier](https://github.com/prettier/prettier)、[eslint-config-prettier](https://github.com/prettier/eslint-config-prettier)、[eslint-plugin-prettier](https://github.com/prettier/eslint-plugin-prettier) |
| 单元测试                       | [Jest](https://github.com/jestjs/jest)、[JUnit](https://github.com/junit-team/junit4)                                                                                                                        |
| 组件测试                       | [React Native Testing Library](https://github.com/callstack/react-native-testing-library)、[Test Renderer](https://github.com/mdjastrzebski/test-renderer)                                                   |
| 数据库测试                     | [sql.js](https://github.com/sql-js/sql.js)                                                                                                                                                                   |
