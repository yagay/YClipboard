jest.mock('@/services/clipboard/PrivilegedClipboard', () => ({
  capturePrivilegedSnapshot: jest.fn(),
  readPrivilegedText: jest.fn(),
  closePrivilegedRoot: jest.fn(),
  savePrivilegedImage: jest.fn(),
  savePrivilegedFile: jest.fn(),
}));
import * as Clipboard from 'expo-clipboard';
import * as overlay from 'clipboard-overlay';
import * as shizuku from 'shizuku-clipboard';
import { acquireClipboardOverlay } from '@/services/overlay/OverlayManager';
import {
  capturePrivilegedSnapshot,
  savePrivilegedImage,
  readPrivilegedText,
  savePrivilegedFile,
} from '@/services/clipboard/PrivilegedClipboard';
import { configService } from '@/services/ConfigService';
import {
  captureSnapshotAsync,
  getStringAsync,
  hasStringAsync,
  hasImageAsync,
  saveImageToFileAsync,
  saveFileToCacheAsync,
} from '@/utils/clipboardProxy';

jest.mock('react-native', () => ({ Platform: { OS: 'android' } }));
jest.mock('@/services/ConfigService', () => ({
  configService: { getConfig: jest.fn(async () => ({ enableShizukuClipboard: true })) },
}));
jest.mock('expo-clipboard', () => ({
  hasStringAsync: jest.fn(),
  getStringAsync: jest.fn(),
  hasImageAsync: jest.fn(),
}));
jest.mock('shizuku-clipboard', () => ({
  isShizukuAvailable: () => true,
  hasShizukuPermission: () => true,
  hasStringViaShizuku: jest.fn(),
  getStringViaShizuku: jest.fn(),
}));
jest.mock('clipboard-overlay', () => ({
  hasStringViaOverlay: jest.fn(),
  getStringViaOverlay: jest.fn(),
  saveImageToFileViaOverlay: jest.fn(),
}));
jest.mock('@/services/overlay/OverlayManager', () => ({ acquireClipboardOverlay: jest.fn() }));

const releaseOverlay = jest.fn();

beforeEach(() => {
  jest.clearAllMocks();
  jest
    .mocked(configService.getConfig)
    .mockResolvedValue({ enableShizukuClipboard: true } as Awaited<
      ReturnType<typeof configService.getConfig>
    >);
  (shizuku.hasStringViaShizuku as jest.Mock).mockResolvedValue(false);
  (shizuku.getStringViaShizuku as jest.Mock).mockResolvedValue('');
  (acquireClipboardOverlay as jest.Mock).mockResolvedValue(releaseOverlay);
  (overlay.hasStringViaOverlay as jest.Mock).mockResolvedValue(false);
  (overlay.getStringViaOverlay as jest.Mock).mockResolvedValue('');
  (Clipboard.hasStringAsync as jest.Mock).mockResolvedValue(false);
  (Clipboard.getStringAsync as jest.Mock).mockResolvedValue('');
});

it('Shizuku 确认没有文字时直接返回，不唤起悬浮窗或系统回退', async () => {
  expect(await hasStringAsync()).toBe(false);
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
  expect(Clipboard.hasStringAsync).not.toHaveBeenCalled();
});

it('Shizuku 文本类型检查抛出读取错误时才通过悬浮窗回退', async () => {
  (shizuku.hasStringViaShizuku as jest.Mock).mockRejectedValue(new Error('service unavailable'));
  (overlay.hasStringViaOverlay as jest.Mock).mockResolvedValue(true);
  (overlay.getStringViaOverlay as jest.Mock).mockResolvedValue('overlay text');

  expect(await hasStringAsync()).toBe(true);
  expect(await getStringAsync()).toBe('overlay text');
  expect(releaseOverlay).toHaveBeenCalledTimes(2);
  expect(Clipboard.hasStringAsync).not.toHaveBeenCalled();
});

it('Shizuku 和悬浮窗均抛出错误时才尝试系统文本接口', async () => {
  (shizuku.hasStringViaShizuku as jest.Mock).mockRejectedValue(new Error('service unavailable'));
  (overlay.hasStringViaOverlay as jest.Mock).mockRejectedValue(new Error('overlay failed'));
  (Clipboard.hasStringAsync as jest.Mock).mockResolvedValue(true);
  (Clipboard.getStringAsync as jest.Mock).mockResolvedValue('system text');

  expect(await hasStringAsync()).toBe(true);
  expect(await getStringAsync()).toBe('system text');
  expect(releaseOverlay).toHaveBeenCalledTimes(2);
});

it('悬浮窗确认没有文字时直接返回并释放窗口，不调用系统回退', async () => {
  (shizuku.hasStringViaShizuku as jest.Mock).mockRejectedValue(new Error('service unavailable'));
  expect(await hasStringAsync()).toBe(false);
  expect(overlay.hasStringViaOverlay).toHaveBeenCalled();
  expect(releaseOverlay).toHaveBeenCalledTimes(1);
  expect(Clipboard.hasStringAsync).not.toHaveBeenCalled();
  expect(overlay.getStringViaOverlay).not.toHaveBeenCalled();
});

it('Shizuku 能识别文本时无需唤起悬浮窗', async () => {
  (shizuku.hasStringViaShizuku as jest.Mock).mockResolvedValue(true);

  expect(await hasStringAsync()).toBe(true);
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});

it('uses the privileged image snapshot and app-owned file path in strict mode', async () => {
  jest
    .mocked(configService.getConfig)
    .mockResolvedValue({ clipboardAccessMode: 'lsposed' } as Awaited<
      ReturnType<typeof configService.getConfig>
    >);
  jest.mocked(readPrivilegedText).mockResolvedValue({ status: 'ok', hasImage: true });
  jest.mocked(savePrivilegedImage).mockResolvedValue({
    status: 'ok',
    filePath: 'file:///cache/image.png',
    mimeType: 'image/png',
  });
  expect(await hasImageAsync()).toBe(true);
  expect(await saveImageToFileAsync('file:///cache')).toEqual({
    filePath: 'file:///cache/image.png',
    mimeType: 'image/png',
  });
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});

it('does not fall through a blocked privileged image even with fallback enabled', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    clipboardAccessMode: 'root',
    clipboardFallback: true,
    enableClipboardOverlay: true,
  } as Awaited<ReturnType<typeof configService.getConfig>>);
  jest.mocked(readPrivilegedText).mockResolvedValue({ status: 'blocked' });
  jest.mocked(savePrivilegedImage).mockResolvedValue({ status: 'blocked' });
  expect(await hasImageAsync()).toBe(false);
  expect(await saveImageToFileAsync('file:///cache')).toBeNull();
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});

it('file sync is opt-in even for an authorized Root provider', async () => {
  jest
    .mocked(configService.getConfig)
    .mockResolvedValue({ clipboardAccessMode: 'root' } as Awaited<
      ReturnType<typeof configService.getConfig>
    >);
  expect(await saveFileToCacheAsync()).toBeNull();
  expect(savePrivilegedFile).not.toHaveBeenCalled();
});

it('single file enters the selected privileged provider without image conversion', async () => {
  jest
    .mocked(configService.getConfig)
    .mockResolvedValue({ clipboardAccessMode: 'root', enableClipboardFileSync: true } as Awaited<
      ReturnType<typeof configService.getConfig>
    >);
  jest.mocked(readPrivilegedText).mockResolvedValue({ status: 'ok', hasFile: true });
  jest.mocked(savePrivilegedFile).mockResolvedValue({
    status: 'ok',
    fileName: 'document.pdf',
    filePath: 'file:///cache/data.pdf',
    mimeType: 'application/pdf',
    fileSize: '42',
  });
  expect(await saveFileToCacheAsync()).toEqual({
    fileName: 'document.pdf',
    filePath: 'file:///cache/data.pdf',
    mimeType: 'application/pdf',
    fileSize: 42,
  });
});

it('sensitive file snapshots never read or fall back to another provider', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    clipboardAccessMode: 'auto',
    clipboardAutoPriority: 'root-first',
    enableClipboardFileSync: true,
  } as Awaited<ReturnType<typeof configService.getConfig>>);
  jest.mocked(readPrivilegedText).mockResolvedValue({ status: 'blocked' });
  expect(await saveFileToCacheAsync()).toBeNull();
  expect(readPrivilegedText).toHaveBeenCalledTimes(1);
  expect(savePrivilegedFile).not.toHaveBeenCalled();
});

it('atomically captures from the selected privileged provider and respects disabled file sync', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    clipboardAccessMode: 'root',
  } as Awaited<ReturnType<typeof configService.getConfig>>);
  jest.mocked(capturePrivilegedSnapshot).mockResolvedValue({ status: 'ok', text: 'snapshot' });
  expect(await captureSnapshotAsync()).toEqual({ kind: 'text', text: 'snapshot' });
  expect(capturePrivilegedSnapshot).toHaveBeenCalledWith('root', false);
  expect(readPrivilegedText).not.toHaveBeenCalled();
});

it('only unavailable atomic providers can fall through to another privileged transport', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    clipboardAccessMode: 'auto',
    clipboardAutoPriority: 'root-first',
    enableClipboardFileSync: true,
  } as Awaited<ReturnType<typeof configService.getConfig>>);
  jest
    .mocked(capturePrivilegedSnapshot)
    .mockResolvedValueOnce({ status: 'unavailable' })
    .mockResolvedValueOnce({
      status: 'ok',
      filePath: 'file:///cache/clip.pdf',
      fileName: 'clip.pdf',
      mimeType: 'application/pdf',
      fileSize: '10',
    });
  expect(await captureSnapshotAsync()).toEqual({
    kind: 'payload',
    filePath: 'file:///cache/clip.pdf',
    fileName: 'clip.pdf',
    mimeType: 'application/pdf',
    fileSize: 10,
  });
  expect(jest.mocked(capturePrivilegedSnapshot).mock.calls).toEqual([
    ['root', true],
    ['lsposed', true],
  ]);
});

it('sensitive atomic captures stop before every fallback', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    clipboardAccessMode: 'auto',
    clipboardAutoPriority: 'lsposed-first',
  } as Awaited<ReturnType<typeof configService.getConfig>>);
  jest.mocked(capturePrivilegedSnapshot).mockResolvedValue({ status: 'blocked' });
  expect(await captureSnapshotAsync()).toEqual({ kind: 'blocked' });
  expect(capturePrivilegedSnapshot).toHaveBeenCalledTimes(1);
  expect(acquireClipboardOverlay).not.toHaveBeenCalled();
});
