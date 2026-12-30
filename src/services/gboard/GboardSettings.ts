import { requireOptionalNativeModule } from 'expo-modules-core';
import { Platform } from 'react-native';
import { recordDiagnostic, traceDiagnostic } from '@/utils/DiagnosticEvents';

export interface GboardOptions {
  enabled: boolean;
  extendHistory: boolean;
  limit: number;
  days: number;
  protectSensitive: boolean;
  allowImport: boolean;
  mergeHistory: boolean;
  autoImport: boolean;
  hideCommaEmoji: boolean;
  spaceSwipe: boolean;
  spaceSwipeMode: string;
  spaceSwipeDistance: number;
  spaceSwipeDuration: number;
  symbolSwipe: boolean;
  symbolSwipeDistance: number;
  symbolSwipeDuration: number;
}

export interface GboardStatus extends GboardOptions {
  installed: boolean;
  connected: boolean;
  scoped: boolean;
  running: number;
}

export type GboardHistoryEntry = { text: string; timestamp: number; pinned?: boolean };

export type GboardPreview = {
  status: string;
  items?: string[];
  pinnedItems?: string[];
};

export type GboardDiagnostics = {
  status: string;
  scopeRevision?: string;
  enabled?: boolean;
  registered?: number;
  queryMatched?: boolean;
  cleanupMatched?: boolean;
  sensitiveMatched?: boolean;
  mergeMatched?: boolean;
  observed?: number;
  schemaRejected?: number;
  merged?: number;
  nativeDiscovered?: boolean;
  hideCommaEmoji?: boolean;
  commaEmojiDiscovered?: boolean;
  commaEmojiRegistered?: number;
  commaEmojiBoundCalls?: number;
  commaEmojiLongPressCalls?: number;
  commaEmojiCandidates?: number;
  commaEmojiCommaSeen?: number;
  commaEmojiEmojiSeen?: number;
  commaEmojiBoundFiltered?: number;
  commaEmojiFiltered?: number;
  commaEmojiRejected?: number;
  commaEmojiDynamic?: boolean;
  spaceSwipe?: boolean;
  spaceSwipeRegistered?: number;
  spaceSwipeDynamic?: boolean;
  spaceSwipeCandidates?: number;
  spaceSwipeSwitched?: number;
  spaceSwipeConfirmed?: number;
  spaceSwipeNative?: number;
  spaceSwipeRejected?: number;
  spaceSwipeSameLanguage?: number;
  symbolSwipe?: boolean;
  symbolSwipeRegistered?: number;
  symbolSwipeDynamic?: boolean;
  symbolSwipeCandidates?: number;
  symbolSwipeBound?: number;
  symbolSwipeDispatched?: number;
  symbolSwipeRejected?: number;
  symbolSwipeGated?: number;
  symbolSwipeTouchRegistered?: number;
  symbolSwipeTouchDown?: number;
  symbolSwipeTouchCandidates?: number;
  symbolSwipeTouchUp?: number;
  symbolSwipeDirect?: number;
  symbolSwipeTouchRejected?: number;
  nativeRegistered?: boolean;
  nativeLoads?: number;
  nativeConverted?: number;
  nativeInjected?: number;
  nativePanelCalls?: number;
  nativeTrimCalls?: number;
  nativeRetentionCalls?: number;
  nativeGuardedWrites?: number;
  providerQueries?: number;
  accepted?: number;
};

export const unavailableGboardStatus: GboardStatus = {
  enabled: false,
  extendHistory: true,
  limit: 50,
  days: 7,
  protectSensitive: true,
  allowImport: false,
  mergeHistory: false,
  autoImport: false,
  hideCommaEmoji: false,
  spaceSwipe: false,
  spaceSwipeMode: 'direction',
  spaceSwipeDistance: 45,
  spaceSwipeDuration: 180,
  symbolSwipe: false,
  symbolSwipeDistance: 25,
  symbolSwipeDuration: 200,
  installed: false,
  connected: false,
  scoped: false,
  running: 0,
};

interface NativeBridge {
  getStatus(): Promise<GboardStatus>;
  saveHideCommaEmoji(hide: boolean): Promise<GboardStatus>;
  saveSymbolSwipe(enabled: boolean, distance: number, duration: number): Promise<GboardStatus>;
  saveSpaceSwipe(
    enabled: boolean,
    mode: string,
    distance: number,
    duration: number
  ): Promise<GboardStatus>;
  saveSettings(
    enabled: boolean,
    extendHistory: boolean,
    limit: number,
    days: number,
    protectSensitive: boolean,
    allowImport: boolean,
    mergeHistory: boolean,
    autoImport: boolean
  ): Promise<GboardStatus>;
  exchangeHistory(
    texts: string[],
    timestamps: number[],
    pinned: boolean[]
  ): Promise<GboardPreview & { published?: number }>;
  previewHistory(): Promise<GboardPreview>;
  probeHooks(): Promise<GboardDiagnostics>;
  restartGboard(): Promise<{ status: string }>;
  stageImage(sourceUri: string, mimeType: string): Promise<string>;
}

function bridge() {
  return Platform.OS === 'android'
    ? requireOptionalNativeModule<NativeBridge>('SyncClipboardGboard')
    : null;
}

export async function getGboardStatus(): Promise<GboardStatus> {
  const result = (await bridge()?.getStatus()) ?? unavailableGboardStatus;
  recordDiagnostic('gboard', 'connect', result.connected ? 'connected' : 'unavailable', {
    enabled: result.enabled,
    installed: result.installed,
    scoped: result.scoped,
    count: result.running,
  });
  return result;
}

export async function saveGboardSettings(options: GboardOptions): Promise<GboardStatus> {
  const native = bridge();
  if (!native) throw new Error('Gboard module unavailable');
  return traceDiagnostic(
    'gboard',
    'settings',
    () =>
      native.saveSettings(
        options.enabled,
        options.extendHistory,
        options.limit,
        options.days,
        options.protectSensitive,
        options.allowImport,
        options.mergeHistory,
        options.autoImport
      ),
    { enabled: options.enabled }
  );
}

export async function saveHideCommaEmoji(hide: boolean): Promise<GboardStatus> {
  const native = bridge();
  if (!native) throw new Error('Gboard module unavailable');
  return traceDiagnostic('gboard', 'settings', () => native.saveHideCommaEmoji(hide), {
    hideCommaEmoji: hide,
  });
}

export async function saveSpaceSwipe(options: GboardOptions): Promise<GboardStatus> {
  const native = bridge();
  if (!native) throw new Error('Gboard module unavailable');
  return traceDiagnostic(
    'gboard',
    'settings',
    () =>
      native.saveSpaceSwipe(
        options.spaceSwipe,
        options.spaceSwipeMode,
        options.spaceSwipeDistance,
        options.spaceSwipeDuration
      ),
    { spaceSwipe: options.spaceSwipe }
  );
}

export async function saveSymbolSwipe(options: GboardOptions): Promise<GboardStatus> {
  const native = bridge();
  if (!native) throw new Error('Gboard module unavailable');
  return traceDiagnostic(
    'gboard',
    'settings',
    () =>
      native.saveSymbolSwipe(
        options.symbolSwipe,
        options.symbolSwipeDistance,
        options.symbolSwipeDuration
      ),
    { symbolSwipe: options.symbolSwipe }
  );
}

export async function probeGboardHooks(): Promise<GboardDiagnostics> {
  const result = (await bridge()?.probeHooks()) ?? { status: 'unavailable' };
  recordDiagnostic('gboard', 'probe', result.status === 'ok' ? 'ok' : 'unavailable', {
    enabled: result.enabled,
    count: result.registered,
    queryMatched: result.queryMatched,
    cleanupMatched: result.cleanupMatched,
    sensitiveMatched: result.sensitiveMatched,
    mergeMatched: result.mergeMatched,
    observed: result.observed,
    schemaRejected: result.schemaRejected,
    merged: result.merged,
    nativeDiscovered: result.nativeDiscovered,
    hideCommaEmoji: result.hideCommaEmoji,
    spaceSwipe: result.spaceSwipe,
    symbolSwipe: result.symbolSwipe,
  });
  return result;
}

export async function previewGboardHistory(): Promise<GboardPreview> {
  const result = (await bridge()?.previewHistory()) ?? { status: 'unavailable' };
  recordDiagnostic('gboard', 'preview', result.status === 'ok' ? 'ok' : 'unavailable', {
    count: result.items?.length,
  });
  return result;
}

/** 仅重启 Gboard 进程，让 LSPosed 在下次打开键盘时重新注入；不清除键盘数据。 */
export async function restartGboard(): Promise<{ status: string }> {
  const native = bridge();
  if (!native) return { status: 'unavailable' };
  return traceDiagnostic('gboard', 'restart', () => native.restartGboard());
}

export async function exchangeGboardHistory(entries: GboardHistoryEntry[]) {
  const result = await bridge()?.exchangeHistory(
    entries.map((entry) => entry.text),
    entries.map((entry) => entry.timestamp),
    entries.map((entry) => !!entry.pinned)
  );
  recordDiagnostic('gboard', 'export', result?.status === 'ok' ? 'ok' : 'unavailable', {
    count: result?.published,
  });
  return result;
}

/**
 * 把应用内图片暂存到按哈希命名的只读 Provider 缓存，供后续按需授权给 Gboard。
 * 暂存本身不会发布内容或授予 Gboard 访问权限。
 */
export async function stageGboardImage(sourceUri: string, mimeType: string): Promise<string> {
  const native = bridge();
  if (!native) throw new Error('Gboard module unavailable');
  return traceDiagnostic('gboard', 'image', () => native.stageImage(sourceUri, mimeType));
}
