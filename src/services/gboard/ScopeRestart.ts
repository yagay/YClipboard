import { requireOptionalNativeModule } from 'expo-modules-core';
import { Platform } from 'react-native';
import { traceDiagnostic } from '@/utils/DiagnosticEvents';

export type ScopeRestartStatus = {
  connected: boolean;
  gboardScoped: boolean;
  systemUiScoped: boolean;
  frameworkScoped: boolean;
};
export const unavailableScopeStatus: ScopeRestartStatus = {
  connected: false,
  gboardScoped: false,
  systemUiScoped: false,
  frameworkScoped: false,
};

interface ScopeBridge {
  getScopeRestartStatus(): Promise<ScopeRestartStatus>;
  restartSystemUi(): Promise<{ status: string }>;
}
function bridge() {
  return Platform.OS === 'android'
    ? requireOptionalNativeModule<ScopeBridge>('SyncClipboardGboard')
    : null;
}
export async function getScopeRestartStatus(): Promise<ScopeRestartStatus> {
  const native = bridge();
  return (await native?.getScopeRestartStatus?.()) ?? unavailableScopeStatus;
}
export async function restartSystemUi(): Promise<{ status: string }> {
  const native = bridge();
  if (!native?.restartSystemUi) return { status: 'unavailable' };
  return traceDiagnostic('engine', 'restart', () => native.restartSystemUi());
}
