import { Platform } from 'react-native';
import { longRunningTaskManager } from './LongRunningTaskManager';
import { smsForwardingTask } from './SmsForwardingTask';
import { shizukuRecoveryTask } from './ShizukuRecoveryTask';
import { foregroundServiceTask } from './ForegroundServiceTask';
import { historySyncTask } from './HistorySyncTask';
import { clipboardMonitorTask } from './ClipboardMonitorTask';
import { historyTrackerTask } from './HistoryTrackerTask';
import { clipboardSyncTask } from './ClipboardSyncTask';
import { remoteClipboardMonitorTask } from './RemoteClipboardMonitorTask';
import { networkAutoSwitchTask } from './NetworkAutoSwitchTask';
import { gboardHistoryTask } from './GboardHistoryTask';
import { xposedEngineTask } from './XposedEngineTask';

if (Platform.OS === 'android' || Platform.OS === 'ios') {
  longRunningTaskManager.register(networkAutoSwitchTask, true);
}

if (Platform.OS === 'android') {
  // 网络选择与同步回调先于监听器启动，保证 Headless 冷启动也能收到首次变化。
  longRunningTaskManager.register(clipboardSyncTask);
  longRunningTaskManager.register(smsForwardingTask, true);
  // 历史订阅必须先就绪，才能接住监听器启动时发出的首条内容。
  longRunningTaskManager.register(historyTrackerTask, true);
  longRunningTaskManager.register(gboardHistoryTask);
  longRunningTaskManager.register(historySyncTask, true);
  longRunningTaskManager.register(clipboardMonitorTask, true);
  longRunningTaskManager.register(remoteClipboardMonitorTask, true);
  longRunningTaskManager.register(foregroundServiceTask);
  longRunningTaskManager.register(shizukuRecoveryTask);
  // SystemUI 后台引擎配置下发：始终运行，关闭开关时也要把禁用配置推给引擎。
  longRunningTaskManager.register(xposedEngineTask, true);
} else if (Platform.OS === 'ios') {
  // 退后台时同步服务退订；两个 monitor 根据注册的后台运行条件暂停或恢复监听。
  longRunningTaskManager.register(clipboardSyncTask);
  longRunningTaskManager.register(historySyncTask, true);
  longRunningTaskManager.register(clipboardMonitorTask, true);
  longRunningTaskManager.register(remoteClipboardMonitorTask, true);
}
