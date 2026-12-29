/**
 * SystemUI 后台同步引擎（移植自 syncclipboard-xposed）的 JS 控制层。
 *
 * 引擎运行在 SystemUI 进程中，通过 LSPosed 注入；应用只负责把当前配置映射为
 * 引擎的 AppConfig JSON 并下发，以及查询状态、读写引擎历史/附件或触发手动操作。
 */
import { requireOptionalNativeModule } from 'expo-modules-core';
import { Platform } from 'react-native';
import type { ServerConfig } from '@/types/api';
import type { AppConfig } from '@/types/storage';

export type AppMode = 'nonroot' | 'root';
export type SyncMode = 'app' | 'engine' | 'root';

/** 是否 root 模式；旧配置缺少 appMode 时按 root 兼容（保持原有引擎行为）。 */
export function isRootMode(config: Pick<AppConfig, 'appMode'> | null | undefined): boolean {
  return config?.appMode !== 'nonroot';
}

/** 解析当前后台同步模式；非 root 模式一律应用内实现，root 模式按 syncMode 或旧字段推断。 */
export function resolveSyncMode(
  config:
    | Pick<AppConfig, 'appMode' | 'syncMode' | 'enableSystemUiEngine' | 'useRootNetworkModule'>
    | null
    | undefined
): SyncMode {
  if (!isRootMode(config)) {
    return 'app';
  }
  if (config?.syncMode === 'engine' || config?.syncMode === 'root') {
    return config.syncMode;
  }
  if (config?.enableSystemUiEngine === true) {
    return config.useRootNetworkModule === true ? 'root' : 'engine';
  }
  return 'app';
}

export interface XposedEngineStatus {
  available: boolean;
  connected: boolean;
  running: boolean;
  pollingActive: boolean;
  signalRConnected: boolean;
  lastSyncTime: number;
  overview: string;
}

export interface XposedEngineApplyResult {
  applied: boolean;
  revision: number;
  error?: string;
}

export interface XposedEngineApplyState {
  state: 'idle' | 'applied' | 'pending' | 'error';
  revision: number;
  error?: string;
  at: number;
}

export interface XposedEngineEvent {
  type: string;
  action?: string;
  success?: boolean;
  message?: string;
  fetched?: number;
  count?: number;
  error?: string;
}

export interface SystemUiLocalNetworkStatus {
  supported: boolean;
  running?: boolean;
  enabled?: boolean;
  storageFailed?: boolean;
  backend?: boolean;
  writer?: boolean;
  handler?: boolean;
  granted?: boolean;
  verified?: boolean;
  readbackFailed?: boolean;
}

export interface XposedEngineDownloadedFile {
  path: string;
  size: number;
}

interface NativeEngineBridge {
  isEngineAvailable(): Promise<boolean>;
  applyConfig(configJson: string, revision: number): Promise<XposedEngineApplyResult>;
  getStatus(): Promise<XposedEngineStatus>;
  triggerSync(): Promise<boolean>;
  uploadNow(): Promise<boolean>;
  clearEngineData(): Promise<boolean>;
  getLogs(): Promise<string>;
  getConfig(): Promise<string>;
  getCurrentClipboard(forceFetch: boolean): Promise<{ profile?: string; filePath?: string }>;
  testConnection(
    serverJson: string
  ): Promise<{ success: boolean; rootNetwork?: boolean; error?: string }>;
  uploadText(text: string, verificationCode: boolean): Promise<boolean>;
  registerUploaded(
    fileUri: string,
    fileName: string,
    isImage: boolean,
    fileSize: number,
    serverKey: string
  ): Promise<boolean>;
  getHistory(): Promise<string>;
  getHistoryPaged(
    offset: number,
    limit: number,
    searchText: string,
    typeFilter: string
  ): Promise<{ items?: string; totalCount?: number }>;
  forceSyncHistory(): Promise<{ started: boolean; error?: string }>;
  updateHistoryItem(id: string, action: string): Promise<boolean>;
  deleteHistoryItem(id: string): Promise<boolean>;
  clearHistory(): Promise<boolean>;
  clearLogs(): Promise<boolean>;
  getEngineStorageSize(): Promise<number>;
  getDownloadedFile(fileName: string, hash: string): Promise<XposedEngineDownloadedFile | null>;
  getHistoryAttachment(serverKey: string, id: string): Promise<XposedEngineDownloadedFile | null>;
  setSystemUiLocalNetworkAccess(enabled: boolean): Promise<boolean>;
  getSystemUiLocalNetworkAccessStatus(): Promise<SystemUiLocalNetworkStatus>;
  addListener(
    eventName: 'onEngineEvent',
    listener: (event: XposedEngineEvent) => void
  ): { remove(): void };
}

export const unavailableEngineStatus: XposedEngineStatus = {
  available: false,
  connected: false,
  running: false,
  pollingActive: false,
  signalRConnected: false,
  lastSyncTime: 0,
  overview: '',
};

let lastApplyState: XposedEngineApplyState = {
  state: 'idle',
  revision: 0,
  at: 0,
};
const applyStateListeners = new Set<(state: XposedEngineApplyState) => void>();

function setApplyState(next: Omit<XposedEngineApplyState, 'at'>): void {
  lastApplyState = { ...next, at: Date.now() };
  applyStateListeners.forEach((listener) => {
    try {
      listener(lastApplyState);
    } catch {
      // 监听器异常不影响引擎控制流程
    }
  });
}

export function getLastEngineApplyState(): XposedEngineApplyState {
  return lastApplyState;
}

export function subscribeEngineApplyState(
  listener: (state: XposedEngineApplyState) => void
): () => void {
  applyStateListeners.add(listener);
  return () => {
    applyStateListeners.delete(listener);
  };
}

function bridge(): NativeEngineBridge | null {
  return Platform.OS === 'android'
    ? requireOptionalNativeModule<NativeEngineBridge>('XposedEngineModule')
    : null;
}

function mapConflictResolution(value: AppConfig['conflictResolution']): string {
  if (value === 'local') return 'Local';
  if (value === 'remote') return 'Remote';
  return 'Newest';
}

function mapLogLevel(value: AppConfig['logLevel']): string {
  switch (value) {
    case 'debug':
      return 'Debug';
    case 'warn':
      return 'Warn';
    case 'error':
      return 'Error';
    default:
      return 'Info';
  }
}

function clampNumber(
  value: number | undefined,
  fallback: number,
  min: number,
  max: number
): number {
  const resolved = typeof value === 'number' && Number.isFinite(value) ? value : fallback;
  return Math.min(max, Math.max(min, Math.round(resolved)));
}

/** 引擎是否在后台接管同步（应用前台时由 JS 同步，引擎暂停）。 */
export function isEngineBackgroundActive(config: AppConfig, foregroundActive = false): boolean {
  return (
    isRootMode(config) &&
    config.enableSystemUiEngine === true &&
    config.enableBackgroundTasks === true &&
    !foregroundActive
  );
}

/**
 * 把 mobile 的 AppConfig 映射为 xposed SyncEngine 的 AppConfig JSON 结构。
 * 仅在启用开关且后台任务总开关打开时开启引擎同步；关闭开关会下发禁用配置让引擎停止。
 */
export function buildEngineConfig(
  config: AppConfig,
  foregroundActive = false
): Record<string, unknown> {
  // 非 root 模式不启用 SystemUI 引擎 / Root 联网模块。
  const switchOn = config.enableSystemUiEngine === true && isRootMode(config);
  // 应用在前台时由 JS 引擎负责同步，SystemUI 引擎暂停，避免重复上传/下载与轮询。
  const backgroundOn = isEngineBackgroundActive(config, foregroundActive);
  const pollingMs = Math.max(1000, config.remotePollingInterval ?? 3000);
  return {
    // 单 APK 双模式：下发给 SystemUI 的配置携带当前运行模式，钩子按模式安装/拆除。
    appMode: config.appMode === 'nonroot' ? 'nonroot' : 'root',
    servers: (config.servers ?? []).map((server) => ({
      type: server.type,
      name: server.name ?? null,
      url: server.url,
      username: server.username ?? null,
      password: server.password ?? null,
      region: server.region ?? null,
      bucketName: server.bucketName ?? null,
      objectPrefix: server.objectPrefix ?? null,
      forcePathStyle: server.forcePathStyle ?? null,
    })),
    activeServerIndex: config.activeServerIndex ?? -1,
    syncInterval: config.syncInterval ?? 5000,
    enableAutoSync: backgroundOn && config.autoSync !== false,
    conflictResolution: mapConflictResolution(config.conflictResolution),
    syncLargeFiles: config.syncLargeFiles !== false,
    largeFileThreshold: config.largeFileThreshold ?? 10 * 1024 * 1024,
    // 引擎模式接管后台同步：开启后由引擎同时负责后台上传与后台下载，
    // 应用内的 JS 后台上传/下载开关会被关闭以避免重复同步。
    enableBackgroundDownload: backgroundOn,
    enableBackgroundUpload: backgroundOn,
    // 历史同步实现二选一：仅当选择 SystemUI 引擎时才由引擎同步历史。
    enableHistorySync:
      backgroundOn &&
      config.enableHistorySync === true &&
      config.historySyncImplementation === 'engine',
    autoDownloadMaxSize: config.autoDownloadMaxSize ?? 5 * 1024 * 1024,
    remotePollingInterval: pollingMs,
    pollingIntervalSec: Math.max(1, Math.round(pollingMs / 1000)),
    stopPollingOnBatterySaver: config.stopPollingOnBatterySaver === true,
    stopPollingOnScreenOff: config.stopPollingOnScreenOff === true,
    screenOffDisconnectDelaySec: clampNumber(config.screenOffDisconnectDelaySec, 0, 0, 3600),
    disconnectOnMobileData: config.disconnectOnMobileData === true,
    enableLogging: config.debugMode === true || config.logLevel === 'debug',
    logLevel: mapLogLevel(config.logLevel),
    logBufferSize: clampNumber(config.logBufferSize, 2000, 200, 20000),
    maxHistoryItems: config.maxHistoryItems ?? 1000,
    // 自动保存复用 mobile 现有开关（autoSaveSyncFile），避免两套语义重复。
    enableAutoSave: config.autoSaveSyncFile === true,
    enableSmsUpload: config.enableSmsForwarding === true,
    // 验证码来源二选一：短信转发开启时不再下发通知验证码上传。
    enableNotificationUpload:
      backgroundOn &&
      config.enableNotificationUpload === true &&
      config.enableSmsForwarding !== true,
    enableVerificationCodeAutoCleanup: config.enableVerificationCodeAutoCleanup === true,
    enableSignalRPush: config.enableSignalRPush !== false,
    enableSystemUiLocalNetworkAccess: config.enableSystemUiLocalNetworkAccess !== false,
    // Root 联网模块依赖 SystemUI 引擎运行，仅在 Root 模式且引擎开启时生效。
    useRootNetworkModule: switchOn && resolveSyncMode(config) === 'root',
  };
}

export async function isXposedEngineAvailable(): Promise<boolean> {
  try {
    return (await bridge()?.isEngineAvailable()) ?? false;
  } catch (error) {
    console.warn('[XposedEngine] Availability check failed:', error);
    return false;
  }
}

export async function applyXposedEngineConfig(
  config: AppConfig,
  revision: number,
  foregroundActive = false
): Promise<XposedEngineApplyResult> {
  const native = bridge();
  if (!native) {
    setApplyState({ state: 'error', revision, error: 'unavailable' });
    return { applied: false, revision: 0, error: 'unavailable' };
  }
  try {
    const result = await native.applyConfig(
      JSON.stringify(buildEngineConfig(config, foregroundActive)),
      revision
    );
    setApplyState({
      state: result.applied ? 'applied' : result.error ? 'error' : 'pending',
      revision: result.revision || revision,
      error: result.error || undefined,
    });
    return result;
  } catch (error) {
    console.warn('[XposedEngine] applyConfig failed:', error);
    setApplyState({ state: 'error', revision, error: 'unavailable' });
    return { applied: false, revision: 0, error: 'unavailable' };
  }
}

export async function getXposedEngineStatus(): Promise<XposedEngineStatus> {
  try {
    return (await bridge()?.getStatus()) ?? unavailableEngineStatus;
  } catch (error) {
    console.warn('[XposedEngine] getStatus failed:', error);
    return unavailableEngineStatus;
  }
}

export async function triggerXposedEngineSync(): Promise<boolean> {
  try {
    return (await bridge()?.triggerSync()) ?? false;
  } catch {
    return false;
  }
}

export async function uploadClipboardViaXposedEngine(): Promise<boolean> {
  try {
    return (await bridge()?.uploadNow()) ?? false;
  } catch {
    return false;
  }
}

export async function clearXposedEngineData(): Promise<boolean> {
  try {
    return (await bridge()?.clearEngineData()) ?? false;
  } catch {
    return false;
  }
}

export async function getXposedEngineLogs(): Promise<string> {
  try {
    return (await bridge()?.getLogs()) ?? '';
  } catch {
    return '';
  }
}

/** 读取引擎当前生效的 AppConfig JSON。 */
export async function getXposedEngineConfig(): Promise<string> {
  try {
    return (await bridge()?.getConfig()) ?? '';
  } catch {
    return '';
  }
}

export async function getCurrentClipboardViaXposedEngine(
  forceFetch = false
): Promise<{ profile: string; filePath: string } | null> {
  try {
    const result = await bridge()?.getCurrentClipboard(forceFetch);
    if (!result) return null;
    return { profile: result.profile ?? '', filePath: result.filePath ?? '' };
  } catch {
    return null;
  }
}

export async function testXposedEngineConnection(
  server: ServerConfig
): Promise<{ success: boolean; rootNetwork: boolean; error: string }> {
  try {
    const result = await bridge()?.testConnection(JSON.stringify(server));
    return {
      success: result?.success ?? false,
      rootNetwork: result?.rootNetwork ?? false,
      error: result?.error ?? '',
    };
  } catch {
    return { success: false, rootNetwork: false, error: 'unavailable' };
  }
}

export async function uploadTextViaXposedEngine(
  text: string,
  verificationCode = false
): Promise<boolean> {
  try {
    return (await bridge()?.uploadText(text, verificationCode)) ?? false;
  } catch {
    return false;
  }
}

export async function registerUploadedViaXposedEngine(payload: {
  fileUri: string;
  fileName: string;
  isImage: boolean;
  fileSize: number;
  serverKey?: string;
}): Promise<boolean> {
  try {
    return (
      (await bridge()?.registerUploaded(
        payload.fileUri,
        payload.fileName,
        payload.isImage,
        payload.fileSize,
        payload.serverKey ?? ''
      )) ?? false
    );
  } catch {
    return false;
  }
}

/** 读取引擎本地历史库全部条目（JSON 字符串，结构对应引擎 HistoryItem）。 */
export async function getXposedEngineHistory(): Promise<string> {
  try {
    return (await bridge()?.getHistory()) ?? '[]';
  } catch {
    return '[]';
  }
}

export async function getXposedEngineHistoryPaged(
  offset: number,
  limit: number,
  searchText = '',
  typeFilter = ''
): Promise<{ items: string; totalCount: number }> {
  try {
    const result = await bridge()?.getHistoryPaged(offset, limit, searchText, typeFilter);
    return { items: result?.items ?? '[]', totalCount: result?.totalCount ?? 0 };
  } catch {
    return { items: '[]', totalCount: 0 };
  }
}

export async function forceXposedEngineHistorySync(): Promise<{
  started: boolean;
  error: string;
}> {
  try {
    const result = await bridge()?.forceSyncHistory();
    return { started: result?.started ?? false, error: result?.error ?? '' };
  } catch {
    return { started: false, error: 'unavailable' };
  }
}

export async function updateXposedEngineHistoryItem(
  id: string,
  action: 'toggleStar' | 'togglePin'
): Promise<boolean> {
  try {
    return (await bridge()?.updateHistoryItem(id, action)) ?? false;
  } catch {
    return false;
  }
}

export async function deleteXposedEngineHistoryItem(id: string): Promise<boolean> {
  try {
    return (await bridge()?.deleteHistoryItem(id)) ?? false;
  } catch {
    return false;
  }
}

export async function clearXposedEngineHistory(): Promise<boolean> {
  try {
    return (await bridge()?.clearHistory()) ?? false;
  } catch {
    return false;
  }
}

export async function clearXposedEngineLogs(): Promise<boolean> {
  try {
    return (await bridge()?.clearLogs()) ?? false;
  } catch {
    return false;
  }
}

export async function getXposedEngineStorageSize(): Promise<number> {
  try {
    return (await bridge()?.getEngineStorageSize()) ?? 0;
  } catch {
    return 0;
  }
}

export async function getXposedEngineDownloadedFile(
  fileName: string,
  hash = ''
): Promise<XposedEngineDownloadedFile | null> {
  try {
    return (await bridge()?.getDownloadedFile(fileName, hash)) ?? null;
  } catch {
    return null;
  }
}

export async function getXposedEngineHistoryAttachment(
  id: string,
  serverKey = ''
): Promise<XposedEngineDownloadedFile | null> {
  try {
    return (await bridge()?.getHistoryAttachment(serverKey, id)) ?? null;
  } catch {
    return null;
  }
}

export async function setSystemUiLocalNetworkAccess(enabled: boolean): Promise<boolean> {
  try {
    return (await bridge()?.setSystemUiLocalNetworkAccess(enabled)) ?? false;
  } catch {
    return false;
  }
}

export async function getSystemUiLocalNetworkAccessStatus(): Promise<SystemUiLocalNetworkStatus> {
  try {
    return (await bridge()?.getSystemUiLocalNetworkAccessStatus()) ?? { supported: false };
  } catch {
    return { supported: false };
  }
}

/** 订阅 SystemUI 引擎广播的事件（剪贴板变化/同步状态/操作结果/历史同步完成）。 */
export function subscribeXposedEngineEvents(
  listener: (event: XposedEngineEvent) => void
): () => void {
  const native = bridge();
  if (!native || typeof native.addListener !== 'function') {
    return () => undefined;
  }
  try {
    const subscription = native.addListener('onEngineEvent', listener);
    return () => {
      try {
        subscription.remove();
      } catch {
        // 原生模块已销毁
      }
    };
  } catch {
    return () => undefined;
  }
}
