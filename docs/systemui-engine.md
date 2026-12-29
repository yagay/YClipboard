# SystemUI 后台同步引擎（移植自 syncclipboard-xposed）

这是运行在 `com.android.systemui` 进程中的纯 SystemUI 后台同步引擎，代码移植自 [syncclipboard-xposed](https://github.com/shaklow/syncclipboard-xposed) 的 `SyncEngine`。启用后，即使 SyncClipboard 应用进程被系统回收，系统界面仍会继续监听剪贴板变化、自动上传、轮询/SignalR 接收远端内容并同步历史。

## 启用条件

- Android + LSPosed 2.0+（libxposed API 102），模块作用域包含「系统界面」。
- 在应用「设置 → 后台任务」中开启「启用后台任务」，再开启「SystemUI 后台同步引擎（Xposed）」。
- 开启时应用会把当前服务器（SyncClipboard / WebDAV / S3）、当前服务器索引、自动同步、冲突策略、轮询间隔、历史同步、最大历史条数等配置加密下发并保存在 SystemUI 的私有存储中；之后即使应用未运行，引擎也使用最后一次下发的配置。
- 修改服务器或同步设置后，应用会在配置变化时自动重新下发；关闭引擎开关会下发禁用配置使引擎停止。

## 与现有 JS 后台同步的关系

- 引擎模式接管后台上传/下载：切换模式只写入 `syncMode` / `enableSystemUiEngine` / `useRootNetworkModule`，保留「后台下载远程剪贴板」和「后台上传本地剪贴板」两个 JS 开关配置；引擎/Root 模式生效期间由运行时门控暂停 JS 后台同步（避免重复），切回应用内模式后原开关直接恢复。
- 前后台交接：应用在前台时下发禁用配置，由应用自身 JS 引擎负责前台同步；应用退到后台时自动下发启用配置，由 SystemUI 引擎接管；应用进程被回收后引擎继续使用最后一次配置运行。
- 配置推送做了合并与失败退避重试（2s 起、上限 30s）：推送期间的新配置不会丢失，SystemUI 暂时不可用时会在恢复后自动补推。
- 懒加载：SystemUI 启动时只安装轻量引导器（配置/状态桥接），只有收到启用配置后才初始化 `SyncEngine`，未使用引擎模式的用户不会增加 SystemUI 启动开销。
- 设置页在引擎开启后显示引擎状态，并提供「立即同步」与「清理引擎数据」操作。
- 前台界面的手动同步、历史浏览仍由应用自身 JS 引擎处理；引擎使用独立的 SystemUI 私有历史库（`filesDir/SyncClipboard/`），不会写入应用的历史数据库。
- 引擎通过 `com.yagay.yclipboard.permission.ENGINE_BRIDGE` 签名权限广播与应用通信；配置仅在 SystemUI 进程内加密保存。

## 已移植能力

- 剪贴板监听（`OnPrimaryClipChangedListener`）、文本/图片/文件提取与自动上传
- SyncClipboard 官方服务器（含 SignalR 推送）、WebDAV、S3 客户端
- 远端轮询、下载、冲突处理、省电/熄屏/移动网络策略（设置页「引擎高级设置」可逐项开关）
- SystemUI 内的 Room 历史库与历史同步、上传重试队列、历史删除队列
- 明文 HTTP 放行钩子（局域网 `http://` 服务器）
- 远端附件发布：`XposedClipboardProvider` 合并了 `xposed-clipboard` 与 `clipboard-transfer` 两个 authority（均受 `STATUS_BAR_SERVICE` 保护），配合 `FileProvider`，引擎下载的图片/文件/文件组可作为 `content://` ClipData 粘贴到其他应用
- `system_server` 通知验证码截获（`SystemNotificationHooker` 钩住 `NotificationManagerService.enqueueNotificationInternal`，仅转发含关键词与 ≥4 位数字的正文到 SystemUI 引擎）
- Android 17 局域网权限补充（`SystemLocalNetworkHooker` 在 BPF 权限下发时为 SystemUI 补局域网权限位）
- 后台剪贴板访问放行（`SystemClipboardAccessHooker` 钩住 `ClipboardService` 的访问判定，root 模式下允许 SystemUI 与本应用在后台读取剪贴板，解决 Android 17 上 Xposed 桥接 `primaryClipDescription`/`primaryClip` 被拒绝返回空的问题；同时兜底钩住 `getPrimaryClip`/`getPrimaryClipDescription` 反射读取内部 ClipData）
- KernelSU / Magisk Root 联网模块（`root-module/`，Go 守护进程负责轮询/SignalR/上传队列，SystemUI 仍负责剪贴板、设备状态与本地历史）
- 热重载恢复：`system_server` 钩子保存/恢复 BPF 后端与网络权限状态；SystemUI 热重载后按最后一次持久化配置自动恢复 `SyncEngine`
- 引擎事件：`EVENT_CLIPBOARD_CHANGED` / `EVENT_SYNC_STATE_CHANGED` / `EVENT_ACTION_RESULT` / `EVENT_HISTORY_SYNC_COMPLETED` 广播到应用并转发给 JS，用于诊断与状态刷新
- 快捷设置「自动同步」磁贴（`AutoSyncTileService`）：一键切换 `autoSync` 总开关

## 应用运行模式（非 root / root）

设置页顶部「运行模式」用于切换整个应用的运行模式：

- **非 root**（默认）：只显示普通应用可用的选项；隐藏「LSPosed」分组（Xposed 读取、SystemUI 引擎、Root 联网模块、Gboard 增强）与引擎高级设置，后台同步固定走应用内实现。
- **root**：额外显示「LSPosed」分组及 Root/LSPosed 特有选项（Xposed 读取、SystemUI 引擎、后台同步模式、Root 联网模块、Gboard 增强、通知验证码等）。

单 APK 双模式的具体隔离方式：

- **模式共享**：App 通过 LSPosed 远程偏好（组 `syncclipboard_mode`，键 `appMode`）写入当前模式，并在下发给 SystemUI 的配置中携带 `appMode`；SystemUI / system_server / Gboard 的钩子启动时读取该偏好，未写入时按 root 兼容旧行为。
- **钩子启停**：非 root 模式不安装剪贴板桥、SystemUI 引擎、system_server 通知/局域网钩子与 Gboard 钩子；SystemUI 仅保留轻量引导器（接收配置与模式切换）。App 切换模式时推送含 `appMode` 的配置：非 root 时拆除剪贴板桥、关闭引擎并重新注册轻量引导器；root 时按配置重新安装桥与引擎。
- **配置保留**：切回非 root 只切换模式，不物理清空 root 字段；所有 root 行为由 `isRootMode` 门控，切回 root 时原配置直接恢复。非 root 下 `resolveSyncMode` 恒为应用内实现，引擎历史/通知验证码/Xposed 读取均不生效。
- **非 root 不触发 root 专属行为**：导出日志/综合诊断不调用 `su` 采集模块/LSPosed 日志；`XposedEngineTask` 在非 root 且引导器不可用时跳过重试；引擎事件/历史合并不执行。
- **说明**：system_server 钩子按进程启动时的模式安装；从 root 切到非 root 后，通知截获/局域网补权/剪贴板放行需重启 system_server 或热重载模块后完全拆除；从非 root 切到 root 后同样需要重启 system_server 或热重载模块才会安装这些钩子。旧配置缺少 `appMode` 字段时按 root 兼容原有引擎行为；新安装默认非 root。

## 后台剪贴板读取

- 启用 Xposed（root 模式）或 Shizuku 剪贴板读取后，应用进入后台会保留系统级剪贴板监听订阅，不再因「后台上传/后台下载」开关关闭而注销监听；`autoSync` 开启时后台变化会直接上传。
- root 模式下 `system_server` 的 `SystemClipboardAccessHooker` 会放行 SystemUI 与应用 UID 的后台剪贴板读取：SystemUI 的 Xposed 桥接可正常读取并回传文本/图片，应用进程的后台直接读取也作为兜底。
- 该放行依赖 LSPosed 作用域包含「系统」且处于 root 模式；首次开启 root 模式或修改作用域后需重启系统界面/设备或热重载模块生效。

## 后台同步模式

「设置 → LSPosed」顶部提供后台同步模式选项，不同模式使用不同实现并只显示该模式对应的开关：

- **应用内**（默认）：应用内 JS 负责后台同步，显示后台上传/下载、保活与恢复选项；不显示引擎状态与高级设置。
- **SystemUI 引擎**：引擎接管后台上传/下载与历史同步，显示引擎状态、验证码上传实现与引擎高级设置；自动关闭 JS 后台开关避免双实现同时运行。
- **Root 联网模块**：在 SystemUI 引擎基础上由 KernelSU/Magisk Root 联网模块代理网络请求，额外显示 Root 模式说明；需要先安装 `root-module/` 构建的模块 ZIP。

切换模式只写入 `syncMode`、`enableSystemUiEngine`、`useRootNetworkModule`，保留 JS 后台开关配置；引擎/Root 模式生效期间由运行时门控暂停 JS 后台同步，切回应用内模式后原开关直接恢复。旧配置没有 `syncMode` 时按 `enableSystemUiEngine`/`useRootNetworkModule` 自动推断。

## 作用域

LSPosed 作用域需要包含：

- `com.android.systemui`（剪贴板监听、SystemUI 引擎、附件发布）
- `system`（通知验证码截获、Android 17 局域网权限补充、后台剪贴板访问放行）
- `com.google.android.inputmethod.latin`（可选，Gboard 增强）

## 引擎高级设置（设置页）

引擎开启后可在「设置 → LSPosed → 引擎高级设置」中调整并随配置下发给引擎（Xposed 读取、SystemUI 引擎、验证码上传实现、历史同步实现与 Root 联网均集中在「LSPosed」分组）：

- 省电策略：省电模式暂停轮询、熄屏暂停轮询、息屏断开推送延迟（0/15/30/60/120 秒）、移动网络下暂停推送/轮询
- 自动保存引擎下载的图片/文件（`enableAutoSave`）
- SignalR 推送开关（`enableSignalRPush`）
- 引擎日志缓冲行数（500/1000/2000/5000/10000）
- 通知验证码自动上传（`enableNotificationUpload`）与验证码上传后自动清理（`enableVerificationCodeAutoCleanup`）
- 自动保存复用应用现有「自动保存同步文件」开关（`autoSaveSyncFile`），不再有独立的引擎自动保存开关
- Android 17 局域网权限兼容（`enableSystemUiLocalNetworkAccess`，默认开启；设置页显示真实内核权限状态）
- 使用 Root 联网模块（`useRootNetworkModule`，需先安装 `root-module/` 构建的模块 ZIP 并在 KernelSU/Magisk 中启用）

设置页同时显示「配置生效状态」（已生效/等待确认/下发失败/存储不可用）与本地网络权限状态。

不同实现通过选项切换，同一时间只启用一种：

- **剪贴板读取**：悬浮窗 / Shizuku / Xposed 三种实现互斥，打开一个会原子关闭其余实现；全部关闭时前台直接读取。
- **验证码来源**：短信转发（App 静态接收器）与通知验证码上传（`system_server` 钩子）互斥，开启一个会关闭另一个。
- **验证码上传实现**：「设置 → LSPosed」中可选 **应用内上传**（默认，沿用 mobile 原有 Headless JS 流程）或 **SystemUI 引擎**（经 `UPLOAD_TEXT` 交由引擎受理，去重与自动清理由引擎处理）；选中引擎时不再执行应用内上传，引擎不可用则上传失败。
- **历史同步实现**：「引擎高级设置」中可选 **应用内同步**（默认，`HistorySyncService`）或 **SystemUI 引擎**（引擎负责历史同步，`HistorySyncService` 停用避免双写）。引擎模式下通过新增适配层 `src/services/history/EngineHistorySync.ts` 把引擎历史合并进应用历史（按 profileHash 去重，应用历史仍是唯一 UI 数据源），应用侧收藏/置顶/删除通过 bridge 回写引擎历史库；历史页手动同步会触发引擎同步并在完成后自动合并。

## 原生模块接口（`XposedEngineModule`）

除配置下发与状态查询外，JS 侧 `src/services/xposedEngine/XposedEngine.ts` 已封装：

- 配置：`getConfig` / `testConnection`（旧版单向 `PUSH_CONFIG` 已移除，统一走版本化 `APPLY_CONFIG`）
- 剪贴板与上传：`getCurrentClipboard` / `uploadText` / `registerUploaded`
- 引擎历史：`getHistory` / `getHistoryPaged` / `forceSyncHistory` / `updateHistoryItem` / `deleteHistoryItem` / `clearHistory`
- 附件与存储：`getDownloadedFile` / `getHistoryAttachment` / `getEngineStorageSize` / `clearLogs`
- 局域网权限：`setSystemUiLocalNetworkAccess` / `getSystemUiLocalNetworkAccessStatus`
- 事件：`onEngineEvent`（`subscribeXposedEngineEvents`）

## 说明

- 应用前台的历史浏览与分享上传仍由应用自身 JS 引擎处理；SystemUI 引擎使用独立的历史库（`filesDir/SyncClipboard/`），不会写入应用历史数据库。
- 引擎配置仅在 SystemUI 进程内加密保存；`system_server` 只做通知正文的廉价筛选与转发，验证码提取与上传在 SystemUI 引擎内完成。
- Root 联网模块源码位于仓库根目录 `root-module/`，构建方式见 `root-module/README.md`（需要 Linux + Go 1.22+ + Android NDK）；构建产物与当前 APK 需来自同一版本源码。
