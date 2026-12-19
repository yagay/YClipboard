import { requireOptionalNativeModule } from 'expo-modules-core';
import { Platform } from 'react-native';

export type PrivilegedMode = 'root' | 'lsposed';
export type PrivilegedSnapshot = {
  status: 'ok' | 'blocked' | 'unavailable';
  text?: string;
  hasImage?: boolean;
};
type NativeBridge = {
  readText(mode: PrivilegedMode): Promise<PrivilegedSnapshot>;
  closeRoot(): void;
  startEvents(mode: PrivilegedMode): void;
  stopEvents(): void;
  addListener(event: string, listener: () => void): { remove(): void };
};

const retryAfter = new Map<PrivilegedMode, number>();
export async function readPrivilegedText(mode: PrivilegedMode): Promise<PrivilegedSnapshot> {
  if (Platform.OS !== 'android') return { status: 'unavailable' };
  if ((retryAfter.get(mode) ?? 0) > Date.now()) return { status: 'unavailable' };
  const bridge = requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged');
  if (!bridge) return { status: 'unavailable' };
  try {
    const result = await bridge.readText(mode);
    if (result.status === 'ok' || result.status === 'blocked') return result;
  } catch {
    // Missing native provider or authorization is a normal unavailable state.
  }
  retryAfter.set(mode, Date.now() + 15_000);
  return { status: 'unavailable' };
}

export function closePrivilegedRoot(): void {
  if (Platform.OS !== 'android') return;
  retryAfter.delete('root');
  requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged')?.closeRoot();
}

/** Native transport keeps a short lease and reports loss/recovery; no clipboard in event payloads. */
export async function subscribePrivilegedEvents(
  mode: PrivilegedMode,
  onChange: () => void,
  onUnavailable: () => void,
  onAvailable: () => void
): Promise<(() => Promise<void>) | null> {
  if (Platform.OS !== 'android') return null;
  const bridge = requireOptionalNativeModule<NativeBridge>('YClipboardPrivileged');
  if (!bridge?.startEvents) return null;
  const subscriptions = [
    bridge.addListener('onClipChanged', onChange),
    bridge.addListener('onListenerUnavailable', onUnavailable),
    bridge.addListener('onListenerAvailable', onAvailable),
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
