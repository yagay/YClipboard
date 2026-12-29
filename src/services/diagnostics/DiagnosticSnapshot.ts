import * as Application from 'expo-application';
import { AppState, Platform } from 'react-native';
import * as ForegroundService from 'foreground-service';
import * as Shizuku from 'shizuku-clipboard';
import * as Overlay from 'clipboard-overlay';
import { configService } from '@/services/ConfigService';
import { providerOrder, isClipboardFileSyncEnabled } from '@/services/clipboard/ProviderPolicy';
import { runtimePolicy, independentBackgroundAllowed } from '@/services/BackgroundRuntimePolicy';
import { backgroundRuntimeState } from '@/services/BackgroundRuntimeState';
import { clipboardMonitor } from '@/services/clipboard/ClipboardMonitor';
import { remoteClipboardMonitor } from '@/services/sync/RemoteClipboardMonitor';
import { clipboardSyncState } from '@/services/sync/SyncState';
import { getGboardStatus, probeGboardHooks } from '@/services/gboard/GboardSettings';
import { longRunningTaskManager } from '@/longRunningTask/LongRunningTaskManager';
import { DEFAULT_APP_CONFIG } from '@/types/storage';

function safeEnum(value: unknown, values: readonly string[]): string | null {
  return typeof value === 'string' && values.includes(value) ? value : null;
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
];

function safeBoolean(read: () => boolean): boolean | null {
  try {
    return !!read();
  } catch {
    return null;
  }
}

/** Read-only status collection: never start a provider, request permissions, or read clipboard content. */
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
                  commaEmojiDiscovered: hooks.commaEmojiDiscovered,
                  commaEmojiRegistered: hooks.commaEmojiRegistered,
                  commaEmojiBoundCalls: hooks.commaEmojiBoundCalls,
                  commaEmojiLongPressCalls: hooks.commaEmojiLongPressCalls,
                  commaEmojiCandidates: hooks.commaEmojiCandidates,
                  commaEmojiCommaSeen: hooks.commaEmojiCommaSeen,
                  commaEmojiEmojiSeen: hooks.commaEmojiEmojiSeen,
                  commaEmojiBoundFiltered: hooks.commaEmojiBoundFiltered,
                  commaEmojiFiltered: hooks.commaEmojiFiltered,
                  commaEmojiRejected: hooks.commaEmojiRejected,
                  commaEmojiDynamic: hooks.commaEmojiDynamic,
                  spaceSwipe: hooks.spaceSwipe,
                  spaceSwipeRegistered: hooks.spaceSwipeRegistered,
                  spaceSwipeDynamic: hooks.spaceSwipeDynamic,
                  spaceSwipeCandidates: hooks.spaceSwipeCandidates,
                  spaceSwipeSwitched: hooks.spaceSwipeSwitched,
                  spaceSwipeConfirmed: hooks.spaceSwipeConfirmed,
                  spaceSwipeNative: hooks.spaceSwipeNative,
                  spaceSwipeRejected: hooks.spaceSwipeRejected,
                  spaceSwipeSameLanguage: hooks.spaceSwipeSameLanguage,
                  symbolSwipe: hooks.symbolSwipe,
                  symbolSwipeRegistered: hooks.symbolSwipeRegistered,
                  symbolSwipeDynamic: hooks.symbolSwipeDynamic,
                  symbolSwipeCandidates: hooks.symbolSwipeCandidates,
                  symbolSwipeBound: hooks.symbolSwipeBound,
                  symbolSwipeDispatched: hooks.symbolSwipeDispatched,
                  symbolSwipeRejected: hooks.symbolSwipeRejected,
                  symbolSwipeGated: hooks.symbolSwipeGated,
                  symbolSwipeTouchRegistered: hooks.symbolSwipeTouchRegistered,
                  symbolSwipeTouchDown: hooks.symbolSwipeTouchDown,
                  symbolSwipeTouchCandidates: hooks.symbolSwipeTouchCandidates,
                  symbolSwipeTouchUp: hooks.symbolSwipeTouchUp,
                  symbolSwipeDirect: hooks.symbolSwipeDirect,
                  symbolSwipeTouchRejected: hooks.symbolSwipeTouchRejected,
                }
              : {}),
          }
        : null,
    };
  } catch {
    /* An unavailable LSPosed service must not prevent exporting other diagnostics. */
  }
  const policy = runtimePolicy(config);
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
      selectedMode: safeEnum(config.clipboardAccessMode ?? 'legacy', [
        'legacy',
        'auto',
        'root',
        'lsposed',
        'shizuku',
        'overlay',
        'native',
      ]),
      autoPriority: safeEnum(config.clipboardAutoPriority ?? 'legacy', [
        'legacy',
        'root',
        'lsposed',
        'root-first',
        'lsposed-first',
      ]),
      providerOrder: providerOrder(config),
      fallbackEnabled: config.clipboardFallback === true,
      fileSyncConfigured: config.enableClipboardFileSync === true,
      fileSyncEffective: isClipboardFileSyncEnabled(config),
      monitoring: clipboardMonitor.isActive(),
      shizukuAvailable: safeBoolean(Shizuku.isShizukuAvailable),
      shizukuPermission: safeBoolean(Shizuku.hasShizukuPermission),
      overlayPermission: safeBoolean(Overlay.hasOverlayPermission),
      overlayShowing: safeBoolean(Overlay.isOverlayShowing),
    },
    runtime: {
      configuredMode: safeEnum(policy.mode, [
        'auto',
        'legacy',
        'root',
        'shizuku',
        'foreground',
        'scheduled',
      ]),
      effectiveMode: safeEnum(policy.effectiveMode, [
        'legacy',
        'root',
        'shizuku',
        'foreground',
        'scheduled',
      ]),
      recovery: policy.recovery,
      backgroundEnabled: config.enableBackgroundTasks,
      independentEnabled: independentBackgroundAllowed(config),
      temporaryDisabled: backgroundRuntimeState.isTempDisabled(),
      foreground: AppState.currentState === 'active',
      foregroundService: safeBoolean(ForegroundService.isRunning),
      headlessSessionPresent: safeBoolean(() => !!ForegroundService.getSessionId()),
      sticky: policy.sticky,
      overlayKeepAlive: policy.overlayKeepAlive,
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
    gboard,
    notes: [
      'If configAvailable is false, configuration fields contain defaults, not verified settings.',
      'Configured provider order is not proof of successful access; consult event logs.',
      'Gboard hooks are probed only when an enabled, scoped module process is running.',
      'App-observed native service events are included; LSPosed manager and external process logcat are not collected.',
      'Repeated events are sampled. No clipboard payload, SMS code, server URL, credentials, file name or hash is included.',
    ],
  };
}
