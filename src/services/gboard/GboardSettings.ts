import { requireOptionalNativeModule } from 'expo-modules-core';
import { Platform } from 'react-native';

export interface GboardOptions {
  enabled: boolean;
  extendHistory: boolean;
  limit: number;
  days: number;
  protectSensitive: boolean;
  allowImport: boolean;
}

export interface GboardStatus extends GboardOptions {
  installed: boolean;
  connected: boolean;
  scoped: boolean;
  running: number;
}

export type GboardPreview = {
  status: string;
  items?: string[];
};

export type GboardDiagnostics = {
  status: string;
  enabled?: boolean;
  registered?: number;
  queryMatched?: boolean;
  cleanupMatched?: boolean;
  sensitiveMatched?: boolean;
};

export const unavailableGboardStatus: GboardStatus = {
  enabled: false,
  extendHistory: true,
  limit: 50,
  days: 7,
  protectSensitive: true,
  allowImport: false,
  installed: false,
  connected: false,
  scoped: false,
  running: 0,
};

interface NativeBridge {
  getStatus(): Promise<GboardStatus>;
  saveSettings(
    enabled: boolean,
    extendHistory: boolean,
    limit: number,
    days: number,
    protectSensitive: boolean,
    allowImport: boolean
  ): Promise<GboardStatus>;
  previewHistory(): Promise<GboardPreview>;
  probeHooks(): Promise<GboardDiagnostics>;
}

function bridge() {
  return Platform.OS === 'android'
    ? requireOptionalNativeModule<NativeBridge>('YClipboardGboard')
    : null;
}

export async function getGboardStatus(): Promise<GboardStatus> {
  return (await bridge()?.getStatus()) ?? unavailableGboardStatus;
}

export async function saveGboardSettings(options: GboardOptions): Promise<GboardStatus> {
  const native = bridge();
  if (!native) throw new Error('Gboard module unavailable');
  return await native.saveSettings(
    options.enabled,
    options.extendHistory,
    options.limit,
    options.days,
    options.protectSensitive,
    options.allowImport
  );
}

export async function probeGboardHooks(): Promise<GboardDiagnostics> {
  return (await bridge()?.probeHooks()) ?? { status: 'unavailable' };
}

export async function previewGboardHistory(): Promise<GboardPreview> {
  return (await bridge()?.previewHistory()) ?? { status: 'unavailable' };
}
