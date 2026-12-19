# YClipboard

基于 Jeric-X/syncclipboard-mobile 官方 main（9f67c4d2700e21918d93962cef5d72712a8de0bc），MIT 许可证。保留原版 UI、历史和同步功能；应用包名 `com.yagay.yclipboard`。

## YClipboard 实验版本

- 设置 → 后台剪贴板读取 → 剪贴板访问方式：原有模式、自动、Root（实验）、LSPosed（实验）、Shizuku、悬浮窗口、原生。
- 手动模式默认严格使用所选 Provider；仅主动开启回退才使用已经授权的原有方式。自动模式不自动申请 Root / LSPosed 权限。
- Root 使用 libsu 独立服务，复用上游剪贴板访问代码；LSPosed API 102 在 SystemUI 注入，签名权限保护本地 IPC。两者当前是**实验性文本快照读取**，使用现有轮询；无独立 Root 联网守护、无特权图片/文件传输，也尚无新增原生事件监听。系统标记敏感的剪贴板不对这两个 Provider 返回内容。不要将未测试模式用于生产。
- 后台运行设置与访问方式独立，支持原有设置、前台服务、Shizuku 恢复；Root 独立后台同步引擎未实现。
- GitHub Actions 的 YClipboard arm64 Debug 工作流用于构建，旧上游自动发布已禁用。不向上游 Gitee 发布。
- Android 8.0（API 26）及以上：LSPosed API 102 的运行时 service 依赖要求最低 API 26，编译 SDK 为 37，目标 SDK 保持上游默认。
- 原有历史记录与网络协议保持不变。上游功能及许可见下文。真机需在用户明确授权后测试；首次激活 LSPosed 作用域可能需要重启 SystemUI。

## 上游 SyncClipboard Mobile

中文 | [English](README_EN.md)

SyncClipboard 的移动客户端，暂时仅支持 Android

## 功能特性

### 剪贴板同步和历史记录

- 文本、图片、单文件类型的剪贴板同步
  - 通过通知栏快捷方式、桌面快捷方式、分享菜单手动触发同步
  - 后台自动同步剪贴板
- 历史记录同步
- 自动上传短信验证码

### 服务器支持

- **SyncClipboard 服务器**
- **WebDAV 服务器**
- **S3 对象存储**

## 截图

<p align="center">
  <img src="docs/screenshorts/Screenshot01.jpg" width="250" alt="首页" />
  <img src="docs/screenshorts/Screenshot02.jpg" width="250" alt="历史记录" />
  <img src="docs/screenshorts/Screenshot03.jpg" width="250" alt="设置" />
</p>

## 开发

### 安装依赖

```bash
npm install
```

### 生成原生项目

```bash
npm run prebuild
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

### JavaScript / TypeScript 依赖

| 仓库                                                                                                              | 说明                                                                                                     |
| ----------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------- |
| [facebook/react-native](https://github.com/facebook/react-native)                                                 | 跨平台移动框架                                                                                           |
| [expo/expo](https://github.com/expo/expo)                                                                         | React Native 工具链与原生模块                                                                            |
| [react-navigation/react-navigation](https://github.com/react-navigation/react-navigation)                         | 导航库                                                                                                   |
| [pmndrs/zustand](https://github.com/pmndrs/zustand)                                                               | 轻量状态管理                                                                                             |
| [Shopify/flash-list](https://github.com/Shopify/flash-list)                                                       | 高性能列表渲染                                                                                           |
| [software-mansion/react-native-reanimated](https://github.com/software-mansion/react-native-reanimated)           | 动画库                                                                                                   |
| [software-mansion/react-native-gesture-handler](https://github.com/software-mansion/react-native-gesture-handler) | 手势处理                                                                                                 |
| [software-mansion/react-native-screens](https://github.com/software-mansion/react-native-screens)                 | 原生导航屏幕容器                                                                                         |
| [th3rdwave/react-native-safe-area-context](https://github.com/th3rdwave/react-native-safe-area-context)           | 安全区域适配                                                                                             |
| [callstack/react-native-pager-view](https://github.com/callstack/react-native-pager-view)                         | 原生分页视图                                                                                             |
| [satya164/react-native-tab-view](https://github.com/satya164/react-native-tab-view)                               | Tab 切换视图                                                                                             |
| [react-native-async-storage/async-storage](https://github.com/react-native-async-storage/async-storage)           | 本地键值存储                                                                                             |
| [react-native-netinfo/react-native-netinfo](https://github.com/react-native-netinfo/react-native-netinfo)         | 网络状态监听                                                                                             |
| [axios/axios](https://github.com/axios/axios)                                                                     | HTTP 客户端                                                                                              |
| [dotnet/aspnetcore (SignalR)](https://github.com/dotnet/aspnetcore)                                               | 实时推送客户端                                                                                           |
| [expo/vector-icons](https://github.com/expo/vector-icons)                                                         | 矢量图标库                                                                                               |
| [jiang0508/react-native-feather](https://github.com/jiang0508/react-native-feather)                               | Feather 图标组件                                                                                         |
| [hugeicons/hugeicons](https://github.com/hugeicons/hugeicons)                                                     | 内容类型图标（Hugeicons Free Stroke Rounded） · [MIT](https://hugeicons.com/docs/faqs/license-questions) |
| [onubo/react-native-logs](https://github.com/onubo/react-native-logs)                                             | 日志工具                                                                                                 |
| [margelo/react-native-worklets](https://github.com/margelo/react-native-worklets)                                 | JS Worklets 运行时                                                                                       |
| [emn178/js-sha256](https://github.com/emn178/js-sha256)                                                           | SHA-256 哈希计算                                                                                         |
| [linonetwo/segmentit](https://github.com/linonetwo/segmentit)                                                     | 中文分词（词语选取功能）                                                                                 |

### Android 依赖

| 仓库                                                                                                                  | 说明                                    |
| --------------------------------------------------------------------------------------------------------------------- | --------------------------------------- |
| [facebook/react-native](https://github.com/facebook/react-native)                                                     | React Native Android 运行时             |
| [facebook/hermes](https://github.com/facebook/hermes)                                                                 | Hermes JavaScript 引擎                  |
| [react-native-community/jsc-android-buildscripts](https://github.com/react-native-community/jsc-android-buildscripts) | JavaScriptCore Android 引擎（备选）     |
| [RikkaApps/Shizuku](https://github.com/RikkaApps/Shizuku)                                                             | Shizuku API：无需 Root 的系统 API 访问  |
| [dotnet/aspnetcore (SignalR Java 客户端)](https://github.com/dotnet/aspnetcore)                                       | SignalR 实时推送（Java/Android 客户端） |
| [google/gson](https://github.com/google/gson)                                                                         | JSON 序列化（SignalR 协议层）           |

## 打赏

如果 SyncClipboard 对你有所帮助，并希望打赏支持，请[参阅此处](https://github.com/Jeric-X/SyncClipboard/blob/master/docs/donate.md)
