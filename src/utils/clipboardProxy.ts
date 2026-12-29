/**
 * Clipboard Proxy
 * 剪贴板代理 - 在 Android 后台时通过 Xposed、Shizuku 或悬浮窗获取剪贴板，其他情况直接调用 expo-clipboard
 *
 * 优先级：Xposed > Shizuku > 悬浮窗 > 直接调用
 *
 * 当启用后台同步+悬浮窗模式时，悬浮窗按需显示（不可见的 1px 窗口），
 * 每次读取剪贴板时只是 focus 到悬浮窗读取后 unfocus，而非反复创建/销毁。
 * 若持续 10 秒无后台剪贴板调用，释放剪贴板占用；保活仍需要时保留共享窗口。
 */

import * as Clipboard from 'expo-clipboard';
import * as overlayModule from 'clipboard-overlay';
import * as shizukuModule from 'shizuku-clipboard';
import * as xposedModule from 'xposed-clipboard';
import { AppState, Platform } from 'react-native';
import { configService } from '@/services/ConfigService';
import {
  acquireClipboardOverlay,
  dismissClipboardOverlay,
} from '../services/overlay/OverlayManager';
import { nativeHasClipboardImage, nativeSaveClipboardImageToFile } from 'native-util';
import { recordDiagnostic } from '@/utils/DiagnosticEvents';
import { isRootMode } from '@/utils/syncMode';

function reportProvider(
  provider: 'lsposed' | 'shizuku' | 'overlay' | 'native',
  action: 'read' | 'image',
  outcome: 'ok' | 'fallback' | 'unavailable' | 'empty'
): void {
  recordDiagnostic('provider', action, outcome, { provider });
}

/** 释放剪贴板对共享悬浮窗的占用。 */
export async function dismissOverlay(): Promise<void> {
  await dismissClipboardOverlay();
}

/**
 * 判断是否应该使用 Xposed 模块获取剪贴板
 * 条件：Android + 设置启用 + 系统界面中的模块在线
 * Xposed 优先级高于 Shizuku 与悬浮窗
 */
async function shouldUseXposed(): Promise<boolean> {
  if (Platform.OS !== 'android' || !xposedModule) return false;
  const config = await configService.getConfig();
  if (!isRootMode(config)) return false;
  if (!(config?.enableXposedClipboard ?? false)) return false;
  if (!xposedModule.isXposedModuleSupported()) return false;
  return xposedModule.isXposedModuleActive();
}

/** 监听需求只由获取开关决定；Xposed 模块暂时未激活时保留订阅等待恢复。 */
export async function isXposedClipboardRequested(): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  const config = await configService.getConfig();
  // 非 root 模式不安装 LSPosed 钩子，保留的旧配置不生效。
  return isRootMode(config) && config?.enableXposedClipboard === true;
}

/**
 * 判断是否应该使用 Shizuku 获取剪贴板
 * 条件：Android + 设置启用 + Shizuku 可用且有权限
 * Shizuku 优先级高于悬浮窗
 */
async function shouldUseShizuku(): Promise<boolean> {
  if (Platform.OS !== 'android' || !shizukuModule) return false;
  const config = await configService.getConfig();
  if (!(config?.enableShizukuClipboard ?? false)) return false;
  if (!shizukuModule.isShizukuAvailable()) return false;
  if (!shizukuModule.hasShizukuPermission()) return false;
  return true;
}

/** 监听需求只由获取开关决定；Shizuku 暂时不可用时保留订阅等待重连。 */
export async function isShizukuClipboardRequested(): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  const config = await configService.getConfig();
  return config?.enableShizukuClipboard === true;
}

/**
 * 获取剪贴板文本
 */
export async function getStringAsync(options?: Clipboard.GetStringOptions): Promise<string> {
  if (await shouldUseXposed()) {
    try {
      const result = await xposedModule.getStringViaXposed();
      if (result && result.length > 0) {
        reportProvider('lsposed', 'read', 'ok');
        return result;
      }
      reportProvider('lsposed', 'read', 'empty');
      console.warn('[ClipboardProxy] Xposed getStringAsync returned empty, falling back');
    } catch (e) {
      reportProvider('lsposed', 'read', 'fallback');
      console.warn('[ClipboardProxy] Xposed getStringAsync failed, falling back:', e);
    }
  }
  if (await shouldUseShizuku()) {
    try {
      const result = await shizukuModule!.getStringViaShizuku();
      if (result && result.length > 0) {
        reportProvider('shizuku', 'read', 'ok');
        return result;
      }
      reportProvider('shizuku', 'read', 'empty');
      console.warn('[ClipboardProxy] Shizuku getStringAsync returned empty, falling back');
    } catch (e) {
      reportProvider('shizuku', 'read', 'fallback');
      console.warn('[ClipboardProxy] Shizuku getStringAsync failed, falling back:', e);
    }
  }
  const releaseOverlay = await acquireClipboardOverlay();
  if (releaseOverlay) {
    try {
      const result = await overlayModule!.getStringViaOverlay();
      if (result && result.length > 0) {
        reportProvider('overlay', 'read', 'ok');
        return result;
      }
      reportProvider('overlay', 'read', 'empty');
      console.warn('[ClipboardProxy] Overlay getStringAsync returned empty, falling back');
    } catch (e) {
      reportProvider('overlay', 'read', 'fallback');
      console.warn('[ClipboardProxy] Overlay getStringAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  return Clipboard.getStringAsync(options);
}

/**
 * 设置剪贴板文本
 */
export async function setStringAsync(
  text: string,
  options?: Clipboard.SetStringOptions
): Promise<boolean> {
  return Clipboard.setStringAsync(text, options);
}

/**
 * 检查剪贴板是否有文本
 */
export async function hasStringAsync(): Promise<boolean> {
  if (await shouldUseXposed()) {
    try {
      const result = await xposedModule.hasStringViaXposed();
      reportProvider('lsposed', 'read', result ? 'ok' : 'empty');
      if (!result && AppState.currentState === 'active') {
        // 前台系统剪贴板可直接读取：Xposed 桥接返回空时用原生 API 复核，避免误判无内容。
        return Clipboard.hasStringAsync();
      }
      return result;
    } catch (e) {
      reportProvider('lsposed', 'read', 'fallback');
      console.warn('[ClipboardProxy] Xposed hasStringAsync failed, falling back:', e);
    }
  }
  if (await shouldUseShizuku()) {
    try {
      return await shizukuModule!.hasStringViaShizuku();
    } catch (e) {
      console.warn('[ClipboardProxy] Shizuku hasStringAsync failed, falling back:', e);
    }
  }
  const releaseOverlay = await acquireClipboardOverlay();
  if (releaseOverlay) {
    try {
      return await overlayModule!.hasStringViaOverlay();
    } catch (e) {
      console.warn('[ClipboardProxy] Overlay hasStringAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  return Clipboard.hasStringAsync();
}

/**
 * 检查剪贴板是否有图片
 */
export async function hasImageAsync(): Promise<boolean> {
  if (await shouldUseXposed()) {
    try {
      const result = await xposedModule.hasImageViaXposed();
      reportProvider('lsposed', 'image', result ? 'ok' : 'empty');
      if (!result && AppState.currentState === 'active') {
        return nativeHasClipboardImage() ?? Clipboard.hasImageAsync();
      }
      return result;
    } catch (e) {
      reportProvider('lsposed', 'image', 'fallback');
      console.warn('[ClipboardProxy] Xposed hasImageAsync failed, falling back:', e);
    }
  }
  if (await shouldUseShizuku()) {
    try {
      return await shizukuModule!.hasImageViaShizuku();
    } catch (e) {
      console.warn('[ClipboardProxy] Shizuku hasImageAsync failed, falling back:', e);
    }
  }
  const releaseOverlay = await acquireClipboardOverlay();
  if (releaseOverlay) {
    try {
      return await overlayModule!.hasImageViaOverlay();
    } catch (e) {
      console.warn('[ClipboardProxy] Overlay hasImageAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  return nativeHasClipboardImage() ?? Clipboard.hasImageAsync();
}

/**
 * 获取剪贴板图片（旧接口，返回 base64）
 */
export async function getImageAsync(
  options: Clipboard.GetImageOptions
): Promise<Clipboard.ClipboardImage | null> {
  const releaseOverlay = await acquireClipboardOverlay();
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
  return Clipboard.getImageAsync(options);
}

/**
 * 获取剪贴板图片并直接保存到文件（不经过 JS 内存）
 * @param destDirPath 目标目录 URI（file:// 格式）
 * @returns 图片文件的位置和 MIME 类型，剪贴板无图片时返回 null
 */
export async function saveImageToFileAsync(
  destDirPath: string
): Promise<{ filePath: string; mimeType: string; fileExtension?: string } | null> {
  if (await shouldUseXposed()) {
    try {
      const result = await xposedModule.saveImageToFileViaXposed(destDirPath);
      if (result) {
        reportProvider('lsposed', 'image', 'ok');
        return { filePath: result.filePath, mimeType: result.mimeType };
      }
      reportProvider('lsposed', 'image', 'empty');
      // 剪贴板没有图片或模块未返回文件时继续尝试后续来源
    } catch (e) {
      reportProvider('lsposed', 'image', 'fallback');
      console.warn('[ClipboardProxy] Xposed saveImageToFileAsync failed, falling back:', e);
    }
  }
  const releaseOverlay = await acquireClipboardOverlay();
  if (releaseOverlay) {
    try {
      const result = await overlayModule!.saveImageToFileViaOverlay(destDirPath);
      if (result) return { filePath: result.filePath, mimeType: result.mimeType };
      // fallback if overlay failed
    } catch (e) {
      console.warn('[ClipboardProxy] Overlay saveImageToFileAsync failed, falling back:', e);
    } finally {
      await releaseOverlay();
    }
  }
  // 前台模式：使用 native-util 直接读取系统剪贴板并写入文件
  return nativeSaveClipboardImageToFile(destDirPath);
}

/**
 * 设置剪贴板图片
 */
export async function setImageAsync(base64Image: string): Promise<void> {
  return Clipboard.setImageAsync(base64Image);
}
