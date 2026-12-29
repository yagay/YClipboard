import { recordDiagnostic } from '@/utils/DiagnosticEvents';
import { requireOptionalNativeModule } from 'expo-modules-core';
import { Platform } from 'react-native';
import type { ClipboardWriteResult } from './ClipboardWritePolicy';

export type PrivilegedMode = 'root' | 'lsposed';
export type PrivilegedClipboardEvent =
  | { kind: 'text'; text: string }
  | { kind: 'blocked' | 'empty' | 'payload' };
export type PrivilegedSnapshot = {
  status: 'ok' | 'blocked' | 'unavailable';
  text?: string;
  hasImage?: boolean;
  hasFile?: boolean;
};
export type PrivilegedPayload = {
  status: 'ok' | 'blocked' | 'unavailable';
  filePath?: string;
  mimeType?: string;
  fileName?: string;
  fileSize?: string;
};
type NativeBridge = {
  readText(mode: PrivilegedMode): Promise<PrivilegedSnapshot>;
  writeText?(mode: PrivilegedMode, text: string): Promise<ClipboardWriteResult>;
  captureSnapshot?(
    mode: PrivilegedMode,
    allowFiles: boolean
  ): Promise<PrivilegedPayload & { text?: string }>;
  closeRoot(): void;
  setRootRecoveryEnabled(enabled: boolean, preserveStartupFailure: boolean): void;
  setLsposedRecoveryEnabled?(enabled: boolean, preserveStartupFailure: boolean): void;
  saveImage(mode: PrivilegedMode): Promise<PrivilegedPayload>;
  saveFile(mode: PrivilegedMode): Promise<PrivilegedPayload>;
  startEvents(mode: PrivilegedMode): void;
  stopEvents(): void;
  addListener(event: string, listener: (payload?: unknown) => void): { remove(): void };
};

const retryAfter = new Map<PrivilegedMode, number>();
export async function readPrivilegedText(mode: PrivilegedMode): Promise<PrivilegedSnapshot> {
  if (Platform.OS !== 'android') return { status: 'unavailable' };
  if ((retryAfter.get(mode) ?? 0) > Date.now()) return { status: 'unavailable' };
  const bridge = requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged');
  if (!bridge) return { status: 'unavailable' };
  try {
    const result = await bridge.readText(mode);
    recordDiagnostic('provider', 'read', result.status, { provider: mode });
    if (result.status === 'ok') {
      recordDiagnostic(
        'provider',
        'detect',
        result.text || result.hasImage || result.hasFile ? 'ok' : 'empty',
        { provider: mode }
      );
      return result;
    }
    if (result.status === 'blocked') return result;
  } catch {
    // Missing native provider or authorization is a normal unavailable state.
  }
  recordDiagnostic('provider', 'read', 'unavailable', { provider: mode });
  retryAfter.set(mode, Date.now() + 15_000);
  return { status: 'unavailable' };
}

export function closePrivilegedRoot(): void {
  if (Platform.OS !== 'android') return;
  retryAfter.delete('root');
  requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged')?.closeRoot();
}

/** Bounded text arrives only over the existing authenticated callback. */
export async function subscribePrivilegedEvents(
  mode: PrivilegedMode,
  onChange: (capture?: PrivilegedClipboardEvent) => void,
  onUnavailable: () => void,
  onAvailable: () => void
): Promise<(() => Promise<void>) | null> {
  if (Platform.OS !== 'android') return null;
  const bridge = requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged');
  if (!bridge?.startEvents) return null;
  const subscriptions = [
    bridge.addListener('onClipChanged', (payload) => {
      if (payload && typeof payload === 'object') {
        const { kind, text } = payload as { kind?: unknown; text?: unknown };
        if (kind === 'blocked' || kind === 'empty' || kind === 'payload')
          return onChange({ kind });
        if (kind === 'text' && typeof text === 'string' && text.length > 0 && text.length <= 100000)
          return onChange({ kind, text });
      }
      onChange();
    }),
    bridge.addListener('onListenerUnavailable', onUnavailable),
    bridge.addListener('onListenerAvailable', () => {
      retryAfter.delete(mode);
      onAvailable();
    }),
  ];
  try {
    onUnavailable();
    bridge.startEvents(mode);
  } catch {
    subscriptions.forEach((subscription) => subscription.remove());
    return null;
  }
  return async () => {
    subscriptions.forEach((subscription) => subscription.remove());
    bridge.stopEvents();
    if (mode === 'root') closePrivilegedRoot();
  };
}

export async function savePrivilegedImage(mode: PrivilegedMode) {
  if (Platform.OS !== 'android') return { status: 'unavailable' as const };
  const bridge = requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged');
  if (!bridge?.saveImage) return { status: 'unavailable' as const };
  try {
    return await bridge.saveImage(mode);
  } catch {
    return { status: 'unavailable' as const };
  }
}

export function setRootRecoveryEnabled(enabled: boolean, preserveStartupFailure = false): void {
  if (Platform.OS !== 'android') return;
  recordDiagnostic('recovery', 'reconfigure', 'started', { provider: 'root', enabled });
  requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged')?.setRootRecoveryEnabled?.(
    enabled,
    preserveStartupFailure
  );
}

export function setLsposedRecoveryEnabled(enabled: boolean, preserveStartupFailure = false): void {
  if (Platform.OS !== 'android') return;
  recordDiagnostic('recovery', 'reconfigure', 'started', { provider: 'lsposed', enabled });
  requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged')?.setLsposedRecoveryEnabled?.(
    enabled,
    preserveStartupFailure
  );
}

export async function savePrivilegedFile(mode: PrivilegedMode): Promise<PrivilegedPayload> {
  if (Platform.OS !== 'android') return { status: 'unavailable' };
  const bridge = requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged');
  if (!bridge?.saveFile) return { status: 'unavailable' };
  try {
    return await bridge.saveFile(mode);
  } catch {
    return { status: 'unavailable' };
  }
}

/** Return unavailable only when the transport positively reports that it did not dispatch. */
export async function writePrivilegedText(
  mode: PrivilegedMode,
  text: string
): Promise<ClipboardWriteResult> {
  if (Platform.OS !== 'android') return 'unavailable';
  const bridge = requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged');
  if (!bridge?.writeText) return 'unavailable';
  try {
    const status = await bridge.writeText(mode, text);
    const result = status === 'ok' || status === 'unavailable' ? status : 'failed';
    recordDiagnostic('provider', 'write', result, { provider: mode });
    return result;
  } catch {
    recordDiagnostic('provider', 'write', 'failed', { provider: mode });
    return 'failed';
  }
}

/** The descriptor and text are taken from the same Android ClipData object. */
export async function capturePrivilegedSnapshot(mode: PrivilegedMode, allowFiles: boolean) {
  if (Platform.OS !== 'android') return { status: 'unavailable' as const };
  const bridge = requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged');
  if (!bridge?.captureSnapshot) return { status: 'unavailable' as const };
  try {
    const result = await bridge.captureSnapshot(mode, allowFiles);
    recordDiagnostic('provider', 'read', result.status, { provider: mode });
    return result;
  } catch {
    return { status: 'unavailable' as const };
  }
}
