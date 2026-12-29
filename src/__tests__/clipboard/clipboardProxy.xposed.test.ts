import * as Clipboard from 'expo-clipboard';
import { AppState } from 'react-native';
import * as overlay from 'clipboard-overlay';
import * as shizuku from 'shizuku-clipboard';
import * as xposed from 'xposed-clipboard';
import { acquireClipboardOverlay } from '@/services/overlay/OverlayManager';
import { configService } from '@/services/ConfigService';
import {
  getStringAsync,
  hasImageAsync,
  hasStringAsync,
  saveImageToFileAsync,
} from '@/utils/clipboardProxy';

jest.mock('react-native', () => ({
  Platform: { OS: 'android' },
  AppState: { currentState: 'background' },
}));
jest.mock('@/services/ConfigService', () => ({ configService: { getConfig: jest.fn() } }));
jest.mock('expo-clipboard', () => ({
  hasStringAsync: jest.fn(),
  getStringAsync: jest.fn(),
  hasImageAsync: jest.fn(),
}));
jest.mock('shizuku-clipboard', () => ({
  isShizukuAvailable: jest.fn(() => true),
  hasShizukuPermission: jest.fn(() => true),
  hasStringViaShizuku: jest.fn(),
  getStringViaShizuku: jest.fn(),
  hasImageViaShizuku: jest.fn(),
}));
jest.mock('xposed-clipboard', () => ({
  isXposedModuleSupported: jest.fn(() => true),
  isXposedModuleActive: jest.fn(async () => true),
  hasStringViaXposed: jest.fn(),
  getStringViaXposed: jest.fn(),
  hasImageViaXposed: jest.fn(),
  saveImageToFileViaXposed: jest.fn(),
}));
jest.mock('clipboard-overlay', () => ({
  hasStringViaOverlay: jest.fn(),
  getStringViaOverlay: jest.fn(),
  hasImageViaOverlay: jest.fn(),
  saveImageToFileViaOverlay: jest.fn(),
}));
jest.mock('native-util', () => ({
  nativeHasClipboardImage: jest.fn(),
  nativeSaveClipboardImageToFile: jest.fn(),
}));
jest.mock('@/services/overlay/OverlayManager', () => ({
  acquireClipboardOverlay: jest.fn(),
  dismissClipboardOverlay: jest.fn(),
}));

const releaseOverlay = jest.fn();

function setConfig(
  overrides: { xposed?: boolean; shizuku?: boolean; appMode?: 'root' | 'nonroot' } = {}
) {
  jest.mocked(configService.getConfig).mockResolvedValue({
    appMode: overrides.appMode ?? 'root',
    enableXposedClipboard: overrides.xposed ?? true,
    enableShizukuClipboard: overrides.shizuku ?? true,
  } as Awaited<ReturnType<typeof configService.getConfig>>);
}

beforeEach(() => {
  jest.clearAllMocks();
  AppState.currentState = 'background';
  setConfig();
  jest.mocked(xposed.isXposedModuleSupported).mockReturnValue(true);
  jest.mocked(xposed.isXposedModuleActive).mockResolvedValue(true);
  jest.mocked(xposed.hasStringViaXposed).mockResolvedValue(false);
  jest.mocked(xposed.getStringViaXposed).mockResolvedValue('');
  jest.mocked(xposed.hasImageViaXposed).mockResolvedValue(false);
  jest.mocked(xposed.saveImageToFileViaXposed).mockResolvedValue(null);
  jest.mocked(shizuku.hasStringViaShizuku).mockResolvedValue(false);
  jest.mocked(shizuku.getStringViaShizuku).mockResolvedValue('');
  jest.mocked(shizuku.hasImageViaShizuku).mockResolvedValue(false);
  jest.mocked(overlay.hasStringViaOverlay).mockResolvedValue(false);
  jest.mocked(overlay.getStringViaOverlay).mockResolvedValue('');
  jest.mocked(overlay.hasImageViaOverlay).mockResolvedValue(false);
  jest.mocked(overlay.saveImageToFileViaOverlay).mockResolvedValue(null);
  jest.mocked(Clipboard.hasStringAsync).mockResolvedValue(false);
  jest.mocked(Clipboard.getStringAsync).mockResolvedValue('');
  jest.mocked(Clipboard.hasImageAsync).mockResolvedValue(false);
  jest.mocked(acquireClipboardOverlay).mockResolvedValue(releaseOverlay);
});

it('Xposed 可用时优先读取剪贴板，不调用 Shizuku 或悬浮窗', async () => {
  jest.mocked(xposed.hasStringViaXposed).mockResolvedValue(true);
  jest.mocked(xposed.getStringViaXposed).mockResolvedValue('from xposed');

  await expect(hasStringAsync()).resolves.toBe(true);
  await expect(getStringAsync()).resolves.toBe('from xposed');
  expect(shizuku.hasStringViaShizuku).not.toHaveBeenCalled();
  expect(shizuku.getStringViaShizuku).not.toHaveBeenCalled();
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});

it('后台 Xposed 返回空时直接返回，不请求原生剪贴板', async () => {
  await expect(hasStringAsync()).resolves.toBe(false);
  expect(shizuku.hasStringViaShizuku).not.toHaveBeenCalled();
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
  expect(Clipboard.hasStringAsync).not.toHaveBeenCalled();
});

it('前台 Xposed 返回空时，用原生 API 确认是否有文本或图片', async () => {
  AppState.currentState = 'active';
  jest.mocked(Clipboard.hasStringAsync).mockResolvedValue(true);
  jest.mocked(Clipboard.hasImageAsync).mockResolvedValue(true);

  await expect(hasStringAsync()).resolves.toBe(true);
  await expect(hasImageAsync()).resolves.toBe(true);
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});

it('Xposed 读取失败时回退到 Shizuku', async () => {
  jest.mocked(xposed.hasStringViaXposed).mockRejectedValue(new Error('bridge timeout'));
  jest.mocked(xposed.getStringViaXposed).mockRejectedValue(new Error('bridge timeout'));
  jest.mocked(shizuku.hasStringViaShizuku).mockResolvedValue(true);
  jest.mocked(shizuku.getStringViaShizuku).mockResolvedValue('from shizuku');

  await expect(hasStringAsync()).resolves.toBe(true);
  await expect(getStringAsync()).resolves.toBe('from shizuku');
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});

it('Xposed 模块未激活时跳过 Xposed，直接使用 Shizuku', async () => {
  jest.mocked(xposed.isXposedModuleActive).mockResolvedValue(false);
  jest.mocked(shizuku.hasStringViaShizuku).mockResolvedValue(true);
  jest.mocked(shizuku.getStringViaShizuku).mockResolvedValue('from shizuku');

  await expect(hasStringAsync()).resolves.toBe(true);
  await expect(getStringAsync()).resolves.toBe('from shizuku');
  expect(xposed.hasStringViaXposed).not.toHaveBeenCalled();
  expect(xposed.getStringViaXposed).not.toHaveBeenCalled();
});

it('图片存在性检查同样优先使用 Xposed', async () => {
  jest.mocked(xposed.hasImageViaXposed).mockResolvedValue(true);

  await expect(hasImageAsync()).resolves.toBe(true);
  expect(shizuku.hasImageViaShizuku).not.toHaveBeenCalled();
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});

it('保存剪贴板图片优先经 Xposed 写入目标目录', async () => {
  const directory = 'file:///cache/temp_files/';
  const saved = {
    width: 45,
    height: 32,
    filePath: directory + 'xposed.png',
    mimeType: 'image/png',
  };
  jest.mocked(xposed.saveImageToFileViaXposed).mockResolvedValue(saved);

  await expect(saveImageToFileAsync(directory)).resolves.toEqual({
    filePath: saved.filePath,
    mimeType: saved.mimeType,
  });
  expect(xposed.saveImageToFileViaXposed).toHaveBeenCalledWith(directory);
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});

it('Xposed 保存图片失败时回退到悬浮窗', async () => {
  const directory = 'file:///cache/temp_files/';
  jest.mocked(xposed.saveImageToFileViaXposed).mockRejectedValue(new Error('bridge timeout'));
  jest.mocked(overlay.saveImageToFileViaOverlay).mockResolvedValue({
    width: 10,
    height: 10,
    filePath: directory + 'overlay.png',
    mimeType: 'image/png',
  });

  await expect(saveImageToFileAsync(directory)).resolves.toEqual({
    filePath: directory + 'overlay.png',
    mimeType: 'image/png',
  });
  expect(releaseOverlay).toHaveBeenCalledTimes(1);
});

it('非 root 模式保留的 Xposed 设置不会请求读取', async () => {
  setConfig({ appMode: 'nonroot', shizuku: false });
  AppState.currentState = 'active';
  jest.mocked(acquireClipboardOverlay).mockResolvedValue(null);
  jest.mocked(Clipboard.getStringAsync).mockResolvedValue('foreground');
  await expect(getStringAsync()).resolves.toBe('foreground');
  expect(xposed.getStringViaXposed).not.toHaveBeenCalled();
});
