import { recordDiagnostic, traceDiagnostic } from '@/utils/DiagnosticEvents';
import { requireOptionalNativeModule } from 'expo-modules-core';
import { Platform } from 'react-native';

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
  mixedInput: boolean;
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
  mixedInput?: boolean;
  mixedInputRegistered?: number;
  mixedInputDynamic?: boolean;
  mixedInputHandled?: number;
  mixedInputRejected?: number;
  mixedInputSwipe?: number;
  mixedInputSeen?: number;
  mixedInputPassthrough?: number;
  mixedInputUnsupported?: number;
  mixedInputNoEditor?: number;
  mixedInputRuntimeUpdates?: number;
  mixedInputBoundary?: number;
  mixedInputAutoSpace?: number;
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
  mixedInput: false,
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
  saveMixedInput(enabled: boolean): Promise<GboardStatus>;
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
    ? requireOptionalNativeModule<NativeBridge>('YClipboardGboard')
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
  return await traceDiagnostic(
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

export async function saveMixedInput(enabled: boolean): Promise<GboardStatus> {
  const native = bridge();
  if (!native) throw new Error('Gboard module unavailable');
  return traceDiagnostic('gboard', 'settings', () => native.saveMixedInput(enabled), {
    mixedInput: enabled,
  });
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
    commaEmojiDiscovered: result.commaEmojiDiscovered,
    commaEmojiRegistered: result.commaEmojiRegistered,
    commaEmojiBoundCalls: result.commaEmojiBoundCalls,
    commaEmojiLongPressCalls: result.commaEmojiLongPressCalls,
    commaEmojiCandidates: result.commaEmojiCandidates,
    commaEmojiCommaSeen: result.commaEmojiCommaSeen,
    commaEmojiEmojiSeen: result.commaEmojiEmojiSeen,
    commaEmojiBoundFiltered: result.commaEmojiBoundFiltered,
    commaEmojiFiltered: result.commaEmojiFiltered,
    commaEmojiRejected: result.commaEmojiRejected,
    commaEmojiDynamic: result.commaEmojiDynamic,
    spaceSwipe: result.spaceSwipe,
    spaceSwipeRegistered: result.spaceSwipeRegistered,
    spaceSwipeDynamic: result.spaceSwipeDynamic,
    spaceSwipeCandidates: result.spaceSwipeCandidates,
    spaceSwipeSwitched: result.spaceSwipeSwitched,
    spaceSwipeConfirmed: result.spaceSwipeConfirmed,
    spaceSwipeNative: result.spaceSwipeNative,
    spaceSwipeRejected: result.spaceSwipeRejected,
    spaceSwipeSameLanguage: result.spaceSwipeSameLanguage,
    mixedInput: result.mixedInput,
    mixedInputRegistered: result.mixedInputRegistered,
    mixedInputDynamic: result.mixedInputDynamic,
    mixedInputHandled: result.mixedInputHandled,
    mixedInputRejected: result.mixedInputRejected,
    mixedInputSwipe: result.mixedInputSwipe,
    mixedInputSeen: result.mixedInputSeen,
    mixedInputPassthrough: result.mixedInputPassthrough,
    mixedInputUnsupported: result.mixedInputUnsupported,
    mixedInputNoEditor: result.mixedInputNoEditor,
    mixedInputRuntimeUpdates: result.mixedInputRuntimeUpdates,
    mixedInputBoundary: result.mixedInputBoundary,
    mixedInputAutoSpace: result.mixedInputAutoSpace,
    symbolSwipe: result.symbolSwipe,
    symbolSwipeRegistered: result.symbolSwipeRegistered,
    symbolSwipeDynamic: result.symbolSwipeDynamic,
    symbolSwipeCandidates: result.symbolSwipeCandidates,
    symbolSwipeBound: result.symbolSwipeBound,
    symbolSwipeDispatched: result.symbolSwipeDispatched,
    symbolSwipeRejected: result.symbolSwipeRejected,
    symbolSwipeGated: result.symbolSwipeGated,
    symbolSwipeTouchRegistered: result.symbolSwipeTouchRegistered,
    symbolSwipeTouchDown: result.symbolSwipeTouchDown,
    symbolSwipeTouchCandidates: result.symbolSwipeTouchCandidates,
    symbolSwipeTouchUp: result.symbolSwipeTouchUp,
    symbolSwipeDirect: result.symbolSwipeDirect,
    symbolSwipeTouchRejected: result.symbolSwipeTouchRejected,
    nativeRegistered: result.nativeRegistered,
    nativeLoads: result.nativeLoads,
    nativeConverted: result.nativeConverted,
    nativeInjected: result.nativeInjected,
    nativePanelCalls: result.nativePanelCalls,
    nativeTrimCalls: result.nativeTrimCalls,
    nativeRetentionCalls: result.nativeRetentionCalls,
    nativeGuardedWrites: result.nativeGuardedWrites,
    providerQueries: result.providerQueries,
    accepted: result.accepted,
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

/** Restart only Gboard's process so LSPosed can attach on its next launch. */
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

/** Prepare an app-owned image for a future native Gboard image model hook.
 * Does not publish or grant URI access by itself.
 */
export async function stageGboardImage(sourceUri: string, mimeType: string): Promise<string> {
  const native = bridge();
  if (!native) throw new Error('Gboard module unavailable');
  return traceDiagnostic('gboard', 'image', () => native.stageImage(sourceUri, mimeType));
}
