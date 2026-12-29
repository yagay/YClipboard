import { Platform } from 'react-native';
import { requireNativeModule, type EventSubscription } from 'expo-modules-core';

const MODULE_NAME = 'XposedClipboardModule';

export interface XposedClipboardImageFile {
  width: number;
  height: number;
  filePath: string;
  mimeType: string;
}

interface XposedClipboardModuleInterface {
  isXposedModuleActive(): Promise<boolean>;
  getStringViaXposed(): Promise<string>;
  hasStringViaXposed(): Promise<boolean>;
  hasImageViaXposed(): Promise<boolean>;
  saveImageToFileViaXposed(destDirPath: string): Promise<XposedClipboardImageFile | null>;
  startPrimaryClipChangedListener(): Promise<boolean>;
  stopPrimaryClipChangedListener(): Promise<void>;
  addListener(
    eventName:
      | 'onPrimaryClipChanged'
      | 'onPrimaryClipListenerUnavailable'
      | 'onPrimaryClipListenerAvailable',
    listener: () => void
  ): EventSubscription;
}

function loadNativeModule(): XposedClipboardModuleInterface | null {
  if (Platform.OS !== 'android') return null;
  try {
    const candidate = requireNativeModule(
      MODULE_NAME
    ) as Partial<XposedClipboardModuleInterface> | null;
    if (candidate && typeof candidate.startPrimaryClipChangedListener === 'function') {
      return candidate as XposedClipboardModuleInterface;
    }
  } catch (error) {
    console.warn('[XposedClipboard] Native module unavailable:', error);
  }
  return null;
}

const NativeModule = loadNativeModule();

/** 当前安装包是否包含 Xposed 剪贴板模块（仅 Android 构建可用）。 */
export function isXposedModuleSupported(): boolean {
  return NativeModule !== null;
}

/**
 * 查询 LSPosed 模块是否已在系统界面进程中生效。
 * 通过一次短超时的跨进程 ping 判断，模块未启用或系统界面尚未重启时返回 false。
 */
export async function isXposedModuleActive(): Promise<boolean> {
  if (!NativeModule) return false;
  try {
    return await NativeModule.isXposedModuleActive();
  } catch (error) {
    console.warn('[XposedClipboard] Failed to ping Xposed module:', error);
    return false;
  }
}

/** 通过系统界面中的 Xposed 模块读取剪贴板文本。 */
export async function getStringViaXposed(): Promise<string> {
  if (NativeModule) {
    return NativeModule.getStringViaXposed();
  }
  return '';
}

/** 通过系统界面中的 Xposed 模块检查剪贴板是否有文本。 */
export async function hasStringViaXposed(): Promise<boolean> {
  if (NativeModule) {
    return NativeModule.hasStringViaXposed();
  }
  return false;
}

/** 通过系统界面中的 Xposed 模块检查剪贴板是否有图片。 */
export async function hasImageViaXposed(): Promise<boolean> {
  if (NativeModule) {
    return NativeModule.hasImageViaXposed();
  }
  return false;
}

/** 通过系统界面中的 Xposed 模块把剪贴板图片保存到指定目录。 */
export async function saveImageToFileViaXposed(
  destDirPath: string
): Promise<XposedClipboardImageFile | null> {
  if (NativeModule) {
    return NativeModule.saveImageToFileViaXposed(destDirPath);
  }
  return null;
}

/**
 * 订阅剪贴板变化及模块可用状态；模块暂时未激活时保留订阅等待恢复，返回 null 表示平台不支持。
 */
export async function subscribeToPrimaryClipChanges(
  callback: () => void,
  onUnavailable?: () => void,
  onAvailable?: () => void
): Promise<(() => Promise<void>) | null> {
  if (!NativeModule) return null;

  const subscription = NativeModule.addListener('onPrimaryClipChanged', callback);
  let receivedStateEvent = false;
  const unavailableSubscription = NativeModule.addListener(
    'onPrimaryClipListenerUnavailable',
    () => {
      receivedStateEvent = true;
      onUnavailable?.();
    }
  );
  const availableSubscription = NativeModule.addListener('onPrimaryClipListenerAvailable', () => {
    receivedStateEvent = true;
    onAvailable?.();
  });
  try {
    const ready = await NativeModule.startPrimaryClipChangedListener();
    if (!receivedStateEvent) {
      if (ready) onAvailable?.();
      else onUnavailable?.();
    }
  } catch (error) {
    console.warn('[XposedClipboard] Listener unavailable; waiting for reconnection:', error);
    if (!receivedStateEvent) onUnavailable?.();
  }

  return async () => {
    subscription.remove();
    unavailableSubscription.remove();
    availableSubscription.remove();
    await NativeModule.stopPrimaryClipChangedListener();
  };
}
