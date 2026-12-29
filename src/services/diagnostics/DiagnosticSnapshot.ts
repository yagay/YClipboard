import * as Application from 'expo-application';
import { AppState, Platform } from 'react-native';
import * as ForegroundService from 'foreground-service';
import * as Shizuku from 'shizuku-clipboard';
import * as Overlay from 'clipboard-overlay';
import { isXposedModuleActive, isXposedModuleSupported } from 'xposed-clipboard';
import { configService } from '@/services/ConfigService';
import { backgroundRuntimeState } from '@/services/BackgroundRuntimeState';
import { clipboardMonitor } from '@/services/clipboard/ClipboardMonitor';
import { remoteClipboardMonitor } from '@/services/sync/RemoteClipboardMonitor';
import { clipboardSyncState } from '@/services/sync/SyncState';
import { getGboardStatus, probeGboardHooks } from '@/services/gboard/GboardSettings';
import { getXposedEngineStatus } from '@/services/xposedEngine/XposedEngine';
import { longRunningTaskManager } from '@/longRunningTask/LongRunningTaskManager';
import { DEFAULT_APP_CONFIG } from '@/types/storage';

function safeBoolean(read: () => boolean): boolean | null {
  try {
    return !!read();
  } catch {
    return null;
  }
}

const tasks = [
  'clipboardSync',
  'clipboardMonitor',
  'remoteClipboardMonitor',
  'historySync',
  'historyTracker',
  'networkAutoSwitch',
  'foregroundService',
  'shizukuRecovery',
  'smsForwarding',
  'gboardHistory',
  'xposedEngine',
];

/**
 * 只读状态快照：不主动启动 Provider、不申请权限、不读取剪贴板内容，
 * 也不包含剪贴板载荷、文件名/路径/哈希、短信验证码、服务器 URL 或凭据。
 */
export async function getDiagnosticSnapshot() {
  const loadedConfig = await configService.getConfig().catch(() => null);
  const config = loadedConfig ?? DEFAULT_APP_CONFIG;
  const sync = clipboardSyncState.getState();
  const backend = config.servers[config.activeServerIndex]?.type;

  let gboard = null;
  try {
    const status = await getGboardStatus();
    const hooks =
      (status.enabled || status.hideCommaEmoji) &&
      status.connected &&
      status.scoped &&
      status.running > 0
        ? await probeGboardHooks().catch(() => ({ status: 'unavailable' as const }))
        : null;
    gboard = {
      enabled: status.enabled,
      installed: status.installed,
      connected: status.connected,
      scoped: status.scoped,
      running: status.running,
      extendHistory: status.extendHistory,
      limit: status.limit,
      days: status.days,
      protectSensitive: status.protectSensitive,
      allowImport: status.allowImport,
      mergeHistory: status.mergeHistory,
      autoImport: status.autoImport,
      hideCommaEmoji: status.hideCommaEmoji,
      spaceSwipe: status.spaceSwipe,
      symbolSwipe: status.symbolSwipe,
      hooks: hooks
        ? {
            status: hooks.status === 'ok' ? 'ok' : 'unavailable',
            ...('registered' in hooks
              ? {
                  registered: hooks.registered,
                  queryMatched: hooks.queryMatched,
                  cleanupMatched: hooks.cleanupMatched,
                  sensitiveMatched: hooks.sensitiveMatched,
                  mergeMatched: hooks.mergeMatched,
                  observed: hooks.observed,
                  schemaRejected: hooks.schemaRejected,
                  merged: hooks.merged,
                  nativeDiscovered: hooks.nativeDiscovered,
                  nativeRegistered: hooks.nativeRegistered,
                  nativeLoads: hooks.nativeLoads,
                  nativeConverted: hooks.nativeConverted,
                  nativeInjected: hooks.nativeInjected,
                  hideCommaEmoji: hooks.hideCommaEmoji,
                  commaEmojiRegistered: hooks.commaEmojiRegistered,
                  commaEmojiFiltered: hooks.commaEmojiFiltered,
                  spaceSwipeRegistered: hooks.spaceSwipeRegistered,
                  spaceSwipeSwitched: hooks.spaceSwipeSwitched,
                  spaceSwipeConfirmed: hooks.spaceSwipeConfirmed,
                  symbolSwipeRegistered: hooks.symbolSwipeRegistered,
                  symbolSwipeDispatched: hooks.symbolSwipeDispatched,
                }
              : {}),
          }
        : null,
    };
  } catch {
    // LSPosed 服务不可用不应阻止导出其他诊断信息。
  }

  const engineStatus = await getXposedEngineStatus().catch(() => null);
  let xposedActive = false;
  try {
    xposedActive = isXposedModuleSupported() && (await isXposedModuleActive());
  } catch {
    xposedActive = false;
  }

  return {
    schemaVersion: 1,
    configAvailable: loadedConfig !== null,
    capturedAt: new Date().toISOString(),
    app: {
      version: Application.nativeApplicationVersion,
      build: Application.nativeBuildVersion,
      platform: Platform.OS,
      apiLevel: Platform.Version,
    },
    clipboard: {
      monitoring: clipboardMonitor.isActive(),
      xposedClipboardEnabled: config.enableXposedClipboard === true,
      xposedModuleSupported: isXposedModuleSupported(),
      xposedModuleActive: xposedActive,
      shizukuClipboardEnabled: config.enableShizukuClipboard === true,
      shizukuAvailable: safeBoolean(Shizuku.isShizukuAvailable),
      shizukuPermission: safeBoolean(Shizuku.hasShizukuPermission),
      overlayEnabled: config.enableClipboardOverlay === true,
      overlayPermission: safeBoolean(Overlay.hasOverlayPermission),
      overlayShowing: safeBoolean(Overlay.isOverlayShowing),
    },
    runtime: {
      backgroundEnabled: config.enableBackgroundTasks,
      temporaryDisabled: backgroundRuntimeState.isTempDisabled(),
      foreground: AppState.currentState === 'active',
      foregroundService: safeBoolean(ForegroundService.isRunning),
      headlessSessionPresent: safeBoolean(() => !!ForegroundService.getSessionId()),
      foregroundNotification: config.enableForegroundNotification,
      sticky: config.enableForegroundServiceSticky,
      overlayKeepAlive: config.enableOverlayKeepAlive,
      shizukuRecovery: config.enableShizukuRecovery,
      tasks: Object.fromEntries(
        tasks.map((task) => [task, longRunningTaskManager.isRunning(task)])
      ),
    },
    sync: {
      backend:
        backend === 'syncclipboard' || backend === 'webdav' || backend === 's3' ? backend : null,
      configuredServerCount: config.servers.length,
      automatic: config.autoSync,
      remoteClipboardNotification: config.showRemoteClipboardNotification === true,
      autoApplyRemoteClipboard: config.autoApplyRemoteClipboard === true,
      autoCopyTextOnly: config.autoCopyTextOnly,
      backgroundUpload: config.enableBackgroundUpload,
      backgroundDownload: config.enableBackgroundDownload,
      historySync: config.enableHistorySync,
      localPollingMs: config.localPollingInterval,
      remotePollingMs: config.remotePollingInterval,
      signalRConnected: remoteClipboardMonitor.isSignalRConnected(),
      remotePolling: remoteClipboardMonitor.isPolling(),
      uploading: sync.uploadingClipboard,
      downloading: sync.downloadingRemote,
      errorPresent: !!sync.syncError,
      autoNetworkSwitch: config.networkAutoSwitch?.enabled === true,
      smsForwarding: config.enableSmsForwarding,
      autoSaveFile: config.autoSaveSyncFile,
    },
    systemUiEngine: {
      enabled: config.enableSystemUiEngine === true,
      available: engineStatus?.available === true,
      running: engineStatus?.running === true,
      connected: engineStatus?.connected === true,
      pollingActive: engineStatus?.pollingActive === true,
      signalRConnected: engineStatus?.signalRConnected === true,
      lastSyncTime: engineStatus?.lastSyncTime ?? 0,
      overview: engineStatus?.overview || null,
    },
    gboard,
    notes: [
      'If configAvailable is false, configuration fields contain defaults, not verified settings.',
      'Configured switches are not proof of successful access; consult the structured event logs.',
      'Gboard hooks are probed only when an enabled, scoped module process is running.',
      'Structured events are sampled and contain only allowlisted enum/boolean/numeric metadata.',
      'Root module logs (logcat/LSPosed/Magisk/KernelSU) are collected only when root is available and are stored as separate raw log files.',
      'No clipboard payload, SMS code, server URL, credential, file name or hash is included in this snapshot.',
    ],
  };
}
