import { recordDiagnostic, traceDiagnostic, type DiagnosticAction } from '@/utils/DiagnosticEvents';
/**
 * Clipboard Proxy
 * 剪贴板代理 - 在 Android 后台时通过 Shizuku 或悬浮窗获取剪贴板，其他情况直接调用 expo-clipboard
 *
 * 优先级：Shizuku > 悬浮窗 > 直接调用
 *
 * 当启用后台同步+悬浮窗模式时，悬浮窗按需显示（不可见的 1px 窗口），
 * 每次读取剪贴板时只是 focus 到悬浮窗读取后 unfocus，而非反复创建/销毁。
 * 若持续 10 秒无后台剪贴板调用，释放剪贴板占用；保活仍需要时保留共享窗口。
 */

import * as Clipboard from 'expo-clipboard';
import * as overlayModule from 'clipboard-overlay';
import * as shizukuModule from 'shizuku-clipboard';
import { Platform } from 'react-native';
import { configService } from '@/services/ConfigService';
import {
  acquireClipboardOverlay,
  dismissClipboardOverlay,
} from '../services/overlay/OverlayManager';
import { nativeSaveClipboardImageToFile } from 'native-util';
import {
  providerOrder,
  isClipboardFileSyncEnabled,
  runProviders,
  type ClipboardProvider,
} from '@/services/clipboard/ProviderPolicy';
import {
  capturePrivilegedSnapshot,
  closePrivilegedRoot,
  readPrivilegedText,
  savePrivilegedImage,
  savePrivilegedFile,
} from '@/services/clipboard/PrivilegedClipboard';

async function currentProviderOrder(): Promise<ClipboardProvider[] | null> {
  const config = await configService.getConfig();
  if (!providerOrder(config).includes('root')) closePrivilegedRoot();
  return config?.clipboardAccessMode && config.clipboardAccessMode !== 'legacy'
    ? providerOrder(config)
    : null;
}

let lastStatus = '';
function reportProvider(
  provider: ClipboardProvider,
  status: 'ok' | 'blocked' | 'unavailable',
  action: DiagnosticAction = 'read'
): void {
  recordDiagnostic('provider', action, status, { provider });
  const current = provider + ':' + status;
  if (lastStatus !== current) console.info('[YClipboardProvider]', current);
  lastStatus = current;
}

async function readExplicitText<T>(
  order: ClipboardProvider[],
  fromText: (text: string) => T,
  shizukuRead: () => Promise<T>,
  overlayRead: () => Promise<T>,
  nativeRead: () => Promise<T>,
  empty: T
): Promise<T> {
  return runProviders<T>(
    order,
    async (provider) => {
      if (provider === 'root' || provider === 'lsposed') {
        const result = await readPrivilegedText(provider);
        if (result.status !== 'ok') return { status: result.status };
        return { status: 'ok', value: fromText(result.text ?? '') };
      }
      if (provider === 'shizuku') {
        if (!(await shouldUseShizuku())) return { status: 'unavailable' };
        return { status: 'ok', value: await shizukuRead() };
      }
      if (provider === 'overlay') {
        const release = await acquireClipboardOverlay();
        if (!release) return { status: 'unavailable' };
        try {
          return { status: 'ok', value: await overlayRead() };
        } finally {
          await release();
        }
      }
      return { status: 'ok', value: await nativeRead() };
    },
    reportProvider,
    empty
  );
}

/** 释放剪贴板对共享悬浮窗的占用。 */
export async function dismissOverlay(): Promise<void> {
  await dismissClipboardOverlay();
}

/**
 * 判断是否应该使用 Shizuku 获取剪贴板
 * 条件：Android + 设置启用 + Shizuku 可用且有权限
 * Shizuku 优先级高于悬浮窗
 */
async function shouldUseShizuku(): Promise<boolean> {
  if (Platform.OS !== 'android' || !shizukuModule) return false;
  const config = await configService.getConfig();
  if (!providerOrder(config).includes('shizuku')) return false;
  if (!shizukuModule.isShizukuAvailable()) return false;
  if (!shizukuModule.hasShizukuPermission()) return false;
  return true;
}

export async function requestedEventProvider(): Promise<'root' | 'lsposed' | 'shizuku' | null> {
  if (Platform.OS !== 'android') return null;
  const config = await configService.getConfig();
  const first = providerOrder(config)[0];
  if (first === 'root' || first === 'lsposed' || first === 'shizuku') return first;
  return null;
}

/** 监听需求只由获取开关决定；Shizuku 暂时不可用时保留订阅等待重连。 */
export async function isShizukuClipboardRequested(): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  const config = await configService.getConfig();
  return providerOrder(config).includes('shizuku');
}

export type AtomicClipboardCapture =
  | { kind: 'legacy' | 'unavailable' | 'blocked' | 'empty' }
  | { kind: 'text'; text: string }
  | { kind: 'payload'; filePath: string; mimeType: string; fileName: string; fileSize: number };

/** Capture text or an opened URI descriptor in one privileged operation, rather than
 * performing hasText, getText, hasImage and saveImage against different clipboard versions. */
export async function captureSnapshotAsync(): Promise<AtomicClipboardCapture> {
  if (Platform.OS !== 'android') return { kind: 'legacy' };
  const config = await configService.getConfig();
  if (!config?.clipboardAccessMode || config.clipboardAccessMode === 'legacy') {
    return { kind: 'legacy' };
  }
  const order = providerOrder(config);
  if (!order.includes('root')) closePrivilegedRoot();
  let sawEmpty = false;
  for (const provider of order) {
    // A secondary provider must get a chance when the privileged transport
    // reports an empty snapshot despite a clipboard-change notification.
    if (provider !== 'root' && provider !== 'lsposed') {
      recordDiagnostic('provider', 'read', 'fallback', { provider });
      return { kind: 'legacy' };
    }
    const snapshot = await capturePrivilegedSnapshot(provider, isClipboardFileSyncEnabled(config));
    if (snapshot.status === 'blocked') return { kind: 'blocked' };
    if (snapshot.status === 'unavailable') {
      recordDiagnostic('provider', 'read', 'fallback', { provider });
      continue;
    }
    if (snapshot.text) return { kind: 'text', text: snapshot.text };
    if (snapshot.filePath && snapshot.mimeType && snapshot.fileName) {
      return {
        kind: 'payload',
        filePath: snapshot.filePath,
        mimeType: snapshot.mimeType,
        fileName: snapshot.fileName,
        fileSize: Number(snapshot.fileSize) || 0,
      };
    }
    sawEmpty = true;
    recordDiagnostic('provider', 'detect', 'empty', { provider });
    // Do not treat an empty result from one provider as proof that all
    // other configured providers will also see an empty clipboard.
  }
  return { kind: sawEmpty ? 'empty' : 'unavailable' };
}

/**
 * 获取剪贴板文本
 */
export async function getStringAsync(options?: Clipboard.GetStringOptions): Promise<string> {
  const order = await currentProviderOrder();
  if (order)
    return readExplicitText(
      order,
      (text) => text,
      shizukuModule.getStringViaShizuku,
      overlayModule.getStringViaOverlay,
      () => Clipboard.getStringAsync(options),
      ''
    );

  if (await shouldUseShizuku()) {
    try {
      const result = await shizukuModule!.getStringViaShizuku();
      if (result && result.length > 0) {
        reportProvider('shizuku', 'ok');
        return result;
      }
      reportProvider('shizuku', 'unavailable');
      recordDiagnostic('provider', 'read', 'fallback', { provider: 'shizuku' });
      console.warn('[ClipboardProxy] Shizuku getStringAsync returned empty, falling back');
    } catch (e) {
      reportProvider('shizuku', 'unavailable');
      recordDiagnostic('provider', 'read', 'fallback', { provider: 'shizuku' });
      console.warn('[ClipboardProxy] Shizuku getStringAsync failed, falling back:', e);
    }
  }
  const releaseOverlay = await acquireClipboardOverlay();
  if (releaseOverlay) {
    try {
      const result = await overlayModule!.getStringViaOverlay();
      if (result && result.length > 0) {
        reportProvider('overlay', 'ok');
        return result;
      }
      recordDiagnostic('provider', 'read', 'fallback', { provider: 'overlay' });
      console.warn('[ClipboardProxy] Overlay getStringAsync returned empty, falling back');
    } catch (e) {
      recordDiagnostic('provider', 'read', 'fallback', { provider: 'overlay' });
      console.warn('[ClipboardProxy] Overlay getStringAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  return traceDiagnostic('provider', 'read', () => Clipboard.getStringAsync(options), {
    provider: 'native',
  });
}

/**
 * 设置剪贴板文本
 */
export async function setStringAsync(
  text: string,
  options?: Clipboard.SetStringOptions
): Promise<boolean> {
  return traceDiagnostic('clipboard', 'write', () => Clipboard.setStringAsync(text, options), {
    type: 'Text',
    provider: 'native',
  });
}

/**
 * 检查剪贴板是否有文本
 */
export async function hasStringAsync(): Promise<boolean> {
  const order = await currentProviderOrder();
  if (order)
    return readExplicitText(
      order,
      (text) => text.length > 0,
      shizukuModule.hasStringViaShizuku,
      overlayModule.hasStringViaOverlay,
      Clipboard.hasStringAsync,
      false
    );

  if (await shouldUseShizuku()) {
    try {
      return await traceDiagnostic('provider', 'detect', shizukuModule!.hasStringViaShizuku, {
        provider: 'shizuku',
      });
    } catch (e) {
      console.warn('[ClipboardProxy] Shizuku hasStringAsync failed, falling back:', e);
    }
  }
  const releaseOverlay = await acquireClipboardOverlay();
  if (releaseOverlay) {
    try {
      return await traceDiagnostic('provider', 'detect', overlayModule!.hasStringViaOverlay, {
        provider: 'overlay',
      });
    } catch (e) {
      console.warn('[ClipboardProxy] Overlay hasStringAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  return traceDiagnostic('provider', 'detect', Clipboard.hasStringAsync, { provider: 'native' });
}

/**
 * 检查剪贴板是否有图片
 */
export async function hasImageAsync(): Promise<boolean> {
  const order = await currentProviderOrder();
  if (order)
    return runProviders<boolean>(
      order,
      async (provider) => {
        if (provider === 'root' || provider === 'lsposed') {
          const result = await readPrivilegedText(provider);
          if (result.status !== 'ok') return { status: result.status };
          return { status: 'ok', value: result.hasImage === true };
        }
        if (provider === 'shizuku') {
          if (!(await shouldUseShizuku())) return { status: 'unavailable' };
          return { status: 'ok', value: await shizukuModule.hasImageViaShizuku() };
        }
        if (provider === 'overlay') {
          const release = await acquireClipboardOverlay();
          if (!release) return { status: 'unavailable' };
          try {
            return { status: 'ok', value: await overlayModule.hasImageViaOverlay() };
          } finally {
            await release();
          }
        }
        return { status: 'ok', value: await Clipboard.hasImageAsync() };
      },
      reportProvider,
      false
    );

  if (await shouldUseShizuku()) {
    try {
      return await traceDiagnostic('provider', 'image', shizukuModule!.hasImageViaShizuku, {
        provider: 'shizuku',
      });
    } catch (e) {
      console.warn('[ClipboardProxy] Shizuku hasImageAsync failed, falling back:', e);
    }
  }
  const releaseOverlay = await acquireClipboardOverlay();
  if (releaseOverlay) {
    try {
      return await traceDiagnostic('provider', 'image', overlayModule!.hasImageViaOverlay, {
        provider: 'overlay',
      });
    } catch (e) {
      console.warn('[ClipboardProxy] Overlay hasImageAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  return traceDiagnostic('provider', 'image', Clipboard.hasImageAsync, { provider: 'native' });
}

/**
 * 获取剪贴板图片（旧接口，返回 base64）
 */
export async function getImageAsync(
  options: Clipboard.GetImageOptions
): Promise<Clipboard.ClipboardImage | null> {
  const order = await currentProviderOrder();
  if (
    order &&
    !order.some(
      (provider) => provider === 'overlay' || provider === 'native' || provider === 'shizuku'
    )
  )
    return null;
  const releaseOverlay =
    !order || order.includes('overlay') ? await acquireClipboardOverlay() : null;
  if (releaseOverlay) {
    try {
      const result = await overlayModule!.getImageViaOverlay();
      if (result) {
        return {
          data: result.data,
          size: result.size,
        };
      }
      return null;
    } catch (e) {
      console.warn('[ClipboardProxy] Overlay getImageAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  if (order && !order.includes('native')) return null;
  return Clipboard.getImageAsync(options);
}

/**
 * 获取剪贴板图片并直接保存到文件（不经过 JS 内存）
 * @param destFileUri 目标文件 URI（file:// 格式）
 * @returns 成功返回 true，剪贴板无图片或失败返回 false
 */
export async function saveImageToFileAsync(
  destDirPath: string
): Promise<{ filePath: string; mimeType: string } | null> {
  const order = await currentProviderOrder();
  if (order) {
    return runProviders<{ filePath: string; mimeType: string } | null>(
      order,
      async (provider) => {
        if (provider === 'root' || provider === 'lsposed') {
          const result = await savePrivilegedImage(provider);
          if (result.status !== 'ok') return { status: result.status };
          if ('filePath' in result && result.filePath && result.mimeType) {
            return {
              status: 'ok',
              value: { filePath: result.filePath, mimeType: result.mimeType },
            };
          }
          return { status: 'ok', value: null };
        }
        if (provider === 'overlay') {
          const release = await acquireClipboardOverlay();
          if (!release) return { status: 'unavailable' };
          try {
            const result = await overlayModule.saveImageToFileViaOverlay(destDirPath);
            return result ? { status: 'ok', value: result } : { status: 'unavailable' };
          } finally {
            await release();
          }
        }
        if (provider !== 'native' || Platform.OS !== 'android') return { status: 'unavailable' };
        const result = await nativeSaveClipboardImageToFile(destDirPath);
        return result ? { status: 'ok', value: result } : { status: 'unavailable' };
      },
      (provider, status) => reportProvider(provider, status, 'image'),
      null
    );
  }
  const releaseOverlay = await acquireClipboardOverlay();
  if (releaseOverlay) {
    try {
      const result = await overlayModule!.saveImageToFileViaOverlay(destDirPath);
      if (result) {
        reportProvider('overlay', 'ok', 'image');
        return { filePath: result.filePath, mimeType: result.mimeType };
      }
      // fallback if overlay failed
    } catch (e) {
      console.warn('[ClipboardProxy] Overlay saveImageToFileAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  // 前台模式：使用 native-util 直接读取系统剪贴板并写入文件
  if (Platform.OS === 'android') {
    const result = await nativeSaveClipboardImageToFile(destDirPath);
    reportProvider('native', result ? 'ok' : 'unavailable', 'image');
    return result ? { filePath: result.filePath, mimeType: result.mimeType } : null;
  }
  return null;
}

/** File clipboard discovery is opt-in with a privileged provider. Legacy upload/share is unchanged. */
export async function saveFileToCacheAsync(): Promise<{
  filePath: string;
  fileName: string;
  mimeType: string;
  fileSize: number;
} | null> {
  const config = await configService.getConfig();
  if (!isClipboardFileSyncEnabled(config)) return null;
  const order = await currentProviderOrder();
  if (!order?.some((provider) => provider === 'root' || provider === 'lsposed')) return null;
  return runProviders<{
    filePath: string;
    fileName: string;
    mimeType: string;
    fileSize: number;
  } | null>(
    order,
    async (provider) => {
      // Do not bypass a higher-priority regular provider or solicit new grants.
      if (provider !== 'root' && provider !== 'lsposed') return { status: 'ok', value: null };
      const snapshot = await readPrivilegedText(provider);
      if (snapshot.status !== 'ok') return { status: snapshot.status };
      if (!snapshot.hasFile) return { status: 'ok', value: null };
      const result = await savePrivilegedFile(provider);
      if (result.status !== 'ok') return { status: result.status };
      if (!result.filePath || !result.fileName || !result.mimeType)
        return { status: 'ok', value: null };
      return {
        status: 'ok',
        value: {
          filePath: result.filePath,
          fileName: result.fileName,
          mimeType: result.mimeType,
          fileSize: Number(result.fileSize) || 0,
        },
      };
    },
    (provider, status) => reportProvider(provider, status, 'file'),
    null
  );
}

/**
 * 设置剪贴板图片
 */
export async function setImageAsync(base64Image: string): Promise<void> {
  return traceDiagnostic('clipboard', 'write', () => Clipboard.setImageAsync(base64Image), {
    type: 'Image',
    provider: 'native',
  });
}
