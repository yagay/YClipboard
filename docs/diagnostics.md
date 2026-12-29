# 结构化诊断日志与 Root 模块日志采集

## 结构化诊断

- **JS 事件**：`src/utils/DiagnosticEvents.ts` 写入 `logs/diagnostic_js_YYYY-MM-DD.txt`。
- **原生事件**：`NativeLogger.diagnostic()` 写入 `logs/diagnostic_native_YYYY-MM-DD.txt`。
- 每条事件包含 UTC 时间、来源（`js`/`native`）、组件、动作、结果，以及白名单内的枚举/布尔/数值指标。
- 不会记录剪贴板内容、文件名/路径/哈希、短信验证码、服务器 URL 或凭据。
- 相同结果在 10 秒内采样去重；状态迁移始终保留。
- 每个文件约 1 MiB/天，超出后重建；诊断文件保留 7 天，写入时自动清理过期文件。
- 结构化诊断独立于普通日志等级；关闭 Debug 日志时仍会记录关键状态迁移。

覆盖范围包括：Provider 读取/回退（Xposed、Shizuku、悬浮窗、原生）、剪贴板监听订阅/断开/恢复、Gboard 状态/探测/导入/预览、SystemUI 后台引擎配置下发与状态、远端通知预览/复制、上传/下载结果、日志导出与 Root 日志采集。

## 查看与导出

设置 → 日志与调试：

- **查看综合诊断**：显示当前只读状态快照（应用信息、剪贴板访问开关与可用性、后台任务状态、同步状态、SystemUI 引擎状态、Gboard 状态与 Hook 诊断等）。
- **导出综合诊断 ZIP**：包含
  - `snapshot.json`：状态快照；
  - `diagnostic_js_*.txt` / `diagnostic_native_*.txt`：结构化事件；
  - `module_root_*.txt`：通过 Root 采集的模块相关日志（可用时）。
- **导出日志**：原有原始日志导出，现在也会先尝试 Root 采集，因此日志目录中的 `module_root_*.txt` 会一并打包。

## Root 模块日志采集

`modules/native-util/.../RootModuleLogs.kt` 通过 `su -c` 执行只读采集（超时 15 秒，最大约 2 MiB）：

- `logcat -d` 过滤本模块与框架标签：`XposedClipboard`、`XposedEngineBootstrap`、`SyncClipboardGboard`、`SyncClipboard`、`LSPosed`、`LSPosed-Bridge`、`LSPosedManager`、`Xposed`、`XposedBridge`；
- 关键字过滤的 `logcat`（`XposedClipboard`、`SyncClipboard`、`LSPosed`、`XposedBridge`、`SystemUiClipboardBridge`、`GboardHooks`、`XposedClipboardEntry` 等）；
- Root 环境信息（`id`、系统版本、Magisk/KernelSU/APatch 版本，可用时）；
- LSPosed 日志目录：`/data/adb/lspd/log`、`/data/adb/lspd/logs`、`/data/misc/lsposed`、`/data/adb/modules/*lsposed*/log`（存在时读取最近文件）；
- Root 管理器日志：`/cache/magisk.log`、`/data/adb/ksu/log/*.log`、`/data/adb/ap/log/daemon.log`（存在时）。

没有 Root 或用户拒绝授权时返回 `root_unavailable`，不影响普通日志与结构化诊断导出。SystemUI 引擎的 `Logger` 日志会同时转发到 LSPosed 框架日志（`Logger.frameworkSink`），便于在 LSPosed 日志中查看。

> 原始 logcat / LSPosed / Root 日志可能包含设备信息或其他应用日志，分享前请自行检查。
