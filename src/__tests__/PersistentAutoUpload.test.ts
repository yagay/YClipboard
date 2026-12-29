import AsyncStorage from '@react-native-async-storage/async-storage';
import * as native from 'native-util';
import { AppState } from 'react-native';
import { configService } from '../services/ConfigService';
import { historyService } from '../services/history/HistoryService';
import { createClientFromConfig } from '../services/ClientFactory';
import { calculateFileProfileHash } from '../utils/hash';
import {
  beginClipboardUpload,
  cancelPendingUpload,
  finishClipboardUpload,
  offerInitialNativeUpload,
  rememberClipboardUpload,
  retryPendingUpload,
} from '../services/sync/PersistentAutoUpload';
import { createHistoryItem, type ClipboardContent } from '../types/clipboard';
import type { ServerConfig } from '../types/api';

jest.mock('@react-native-async-storage/async-storage', () => {
  const data = new Map<string, string>();
  return {
    clear: async () => data.clear(),
    getItem: async (key: string) => data.get(key) ?? null,
    setItem: async (key: string, value: string) => {
      data.set(key, value);
    },
    removeItem: async (key: string) => {
      data.delete(key);
    },
  };
});
jest.mock('native-util', () => ({
  offerNativeTextUpload: jest.fn(),
  cancelNativeTextUpload: jest.fn(),
  ownsNativeTextUpload: jest.fn(),
}));
jest.mock('react-native', () => ({ AppState: { currentState: 'active' } }));
jest.mock('../services/ConfigService', () => ({
  configService: { getConfig: jest.fn(), getActiveServer: jest.fn() },
}));
jest.mock('../services/history/HistoryService', () => ({
  historyService: { getItem: jest.fn() },
}));
jest.mock('../services/ClientFactory', () => ({ createClientFromConfig: jest.fn() }));
jest.mock('../utils/hash', () => ({
  calculateFileProfileHash: jest.fn(),
}));
jest.mock('../services/sync/NativeRemoteReception', () => ({
  noteNativeRemoteDelivery: jest.fn(async () => {}),
}));

const server: ServerConfig = { id: 's1', type: 'syncclipboard', url: 'https://example.com' };
const content: ClipboardContent = {
  type: 'Text',
  text: 'local text',
  profileHash: 'ABC',
  hasData: false,
};
const api = {
  getClipboard: jest.fn(),
  putClipboard: jest.fn(),
  putFile: jest.fn(),
  stageHistoryContent: jest.fn(),
};

beforeEach(async () => {
  jest.clearAllMocks();
  await AsyncStorage.clear();
  jest.mocked(native.offerNativeTextUpload!).mockResolvedValue(false);
  jest.mocked(native.ownsNativeTextUpload!).mockResolvedValue(false);
  jest.mocked(configService.getConfig).mockResolvedValue({ autoSync: true } as never);
  jest.mocked(configService.getActiveServer).mockResolvedValue(server);
  jest.mocked(createClientFromConfig).mockReturnValue(api as never);
  jest
    .mocked(historyService.getItem)
    .mockResolvedValue(createHistoryItem({ ...content, profileHash: 'ABC', timestamp: 1 }));
  jest.mocked(calculateFileProfileHash).mockResolvedValue('DEF');
  api.getClipboard.mockReset().mockResolvedValue({ hash: 'old' });
  api.putClipboard.mockResolvedValue(undefined);
});

afterEach(() => cancelPendingUpload());

async function failedTransfer(queued: ClipboardContent = content) {
  const attempt = beginClipboardUpload();
  await rememberClipboardUpload(attempt, server, queued, 'OLD', true);
  await finishClipboardUpload(attempt, false);
}

it('replays retained text after reconnect only once and clears its receipt', async () => {
  await failedTransfer();
  expect(await AsyncStorage.getItem('@yclipboard:auto-upload-outbox:v1')).not.toContain(
    content.text
  );
  await retryPendingUpload(true);
  await retryPendingUpload(true);
  expect(api.putClipboard).toHaveBeenCalledTimes(1);
  expect(api.putClipboard).toHaveBeenCalledWith(
    { type: 'Text', text: content.text, hash: 'ABC', hasData: false },
    expect.any(AbortSignal)
  );
});

it('drops an old queued send if another device changed the remote clipboard', async () => {
  await failedTransfer();
  api.getClipboard.mockResolvedValue({ hash: 'NEW' });
  await retryPendingUpload(true);
  expect(api.putClipboard).not.toHaveBeenCalled();
  expect(await AsyncStorage.getItem('@yclipboard:auto-upload-outbox:v1')).toBeNull();
});

it('does not read or upload history to a different account', async () => {
  await failedTransfer();
  jest.mocked(configService.getActiveServer).mockResolvedValue({ ...server, username: 'other' });
  await retryPendingUpload(true);
  expect(historyService.getItem).not.toHaveBeenCalled();
  expect(api.getClipboard).not.toHaveBeenCalled();
});

it('does not send after automatic sync is turned off', async () => {
  await failedTransfer();
  jest.mocked(configService.getConfig).mockResolvedValue({ autoSync: false } as never);
  await retryPendingUpload(true);
  expect(api.getClipboard).not.toHaveBeenCalled();
});

const image = {
  type: 'Image',
  text: 'image',
  hasData: true,
  profileHash: 'DEF',
  fileUri: 'file:///app/history/image.png',
  fileName: 'image.png',
  fileSize: 321,
} satisfies ClipboardContent;

async function queueImage() {
  jest.mocked(historyService.getItem).mockResolvedValue(
    createHistoryItem({
      ...image,
      timestamp: 1,
      dataName: image.fileName,
      size: image.fileSize,
    })
  );
  await failedTransfer(image);
}

it('uploads the saved image before publishing the profile and checks the remote again', async () => {
  await queueImage();
  await retryPendingUpload(true);
  expect(api.getClipboard).toHaveBeenCalledTimes(2);
  expect(api.putFile).toHaveBeenCalledWith('image.png', image.fileUri, expect.any(AbortSignal));
  expect(api.putClipboard).toHaveBeenCalledWith(
    {
      type: 'Image',
      text: 'image',
      hasData: true,
      hash: 'DEF',
      dataName: 'image.png',
      size: 321,
    },
    expect.any(AbortSignal)
  );
});

it('does not republish if the remote changes while the file is uploading', async () => {
  await queueImage();
  api.getClipboard.mockResolvedValueOnce({ hash: 'OLD' }).mockResolvedValueOnce({ hash: 'NEW' });
  await retryPendingUpload(true);
  expect(api.putFile).toHaveBeenCalledTimes(1);
  expect(api.putClipboard).not.toHaveBeenCalled();
});

it('does not upload a modified cached image', async () => {
  await queueImage();
  jest.mocked(calculateFileProfileHash).mockResolvedValue('OTHER');
  await retryPendingUpload(true);
  expect(api.putFile).not.toHaveBeenCalled();
  expect(api.putClipboard).not.toHaveBeenCalled();
});

it('uses the history transport when history synchronization is enabled', async () => {
  await queueImage();
  jest
    .mocked(configService.getConfig)
    .mockResolvedValue({ autoSync: true, enableHistorySync: true } as never);
  await retryPendingUpload(true);
  expect(api.stageHistoryContent).toHaveBeenCalledTimes(1);
  expect(api.putFile).not.toHaveBeenCalled();
  expect(api.putClipboard).toHaveBeenCalledTimes(1);
});

it('does not retry a file after clipboard file sync is disabled', async () => {
  const file = { ...image, type: 'File' as const };
  jest.mocked(historyService.getItem).mockResolvedValue(
    createHistoryItem({
      ...file,
      timestamp: 1,
      dataName: file.fileName,
      size: file.fileSize,
    })
  );
  await failedTransfer(file);
  await retryPendingUpload(true);
  expect(api.putFile).not.toHaveBeenCalled();
  expect(api.getClipboard).not.toHaveBeenCalled();
});

it('retries a single authorized file from history without re-reading the original clipboard', async () => {
  const file = { ...image, type: 'File' as const, fileName: 'notes.txt' };
  jest.mocked(configService.getConfig).mockResolvedValue({
    autoSync: true,
    clipboardAccessMode: 'root',
    enableClipboardFileSync: true,
  } as never);
  jest.mocked(historyService.getItem).mockResolvedValue(
    createHistoryItem({
      ...file,
      timestamp: 1,
      dataName: file.fileName,
      size: file.fileSize,
    })
  );
  await failedTransfer(file);
  await retryPendingUpload(true);
  expect(api.putFile).toHaveBeenCalledWith('notes.txt', file.fileUri, expect.any(AbortSignal));
  expect(api.putClipboard).toHaveBeenCalledWith(
    expect.objectContaining({ type: 'File', dataName: 'notes.txt' }),
    expect.any(AbortSignal)
  );
});

it('does not overwrite an active attachment stored by the same file name', async () => {
  await queueImage();
  api.getClipboard.mockResolvedValue({ hash: 'OLD', hasData: true, dataName: 'IMAGE.PNG' });
  await retryPendingUpload(true);
  expect(api.putFile).not.toHaveBeenCalled();
  expect(api.putClipboard).not.toHaveBeenCalled();
});

it('hands off failed text to the authorized native worker without re-sending from JS', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    autoSync: true,
    enableBackgroundTasks: true,
    enableBackgroundUpload: true,
    activeServerIndex: 0,
    servers: [server],
  } as never);
  jest.mocked(native.offerNativeTextUpload!).mockResolvedValue(true);
  await failedTransfer();
  const [payload] = jest.mocked(native.offerNativeTextUpload!).mock.calls[0];
  expect(JSON.parse(payload)).toMatchObject({ text: 'local text', hash: 'ABC', baseline: 'OLD' });
  expect(await AsyncStorage.getItem('@yclipboard:auto-upload-outbox:v1')).toBeNull();
  await retryPendingUpload(true);
  expect(api.putClipboard).not.toHaveBeenCalled();
});

it('keeps JS recovery if the native worker does not accept the handoff', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    autoSync: true,
    enableBackgroundTasks: true,
    enableBackgroundUpload: true,
    activeServerIndex: 0,
    servers: [server],
  } as never);
  await failedTransfer();
  expect(native.offerNativeTextUpload).toHaveBeenCalledTimes(1);
  expect(await AsyncStorage.getItem('@yclipboard:auto-upload-outbox:v1')).not.toBeNull();
  await retryPendingUpload(true);
  expect(api.putClipboard).toHaveBeenCalledTimes(1);
});

it('never hands an upload to scheduled receive-only mode', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    autoSync: true,
    backgroundRuntimeMode: 'scheduled',
    enableBackgroundTasks: true,
    enableBackgroundUpload: true,
    activeServerIndex: 0,
    servers: [server],
  } as never);
  await failedTransfer();
  expect(native.offerNativeTextUpload).not.toHaveBeenCalled();
});

it('finishing a canceled automatic attempt never hands off or replays the item', async () => {
  jest.mocked(configService.getConfig).mockResolvedValue({
    autoSync: true,
    enableBackgroundTasks: true,
    enableBackgroundUpload: true,
    activeServerIndex: 0,
    servers: [server],
  } as never);
  const attempt = beginClipboardUpload();
  await rememberClipboardUpload(attempt, server, content, 'OLD', true);
  await finishClipboardUpload(attempt, false, true);
  await retryPendingUpload(true);
  expect(native.offerNativeTextUpload).not.toHaveBeenCalled();
  expect(api.putClipboard).not.toHaveBeenCalled();
});

describe('native first attempt for authorized background text', () => {
  beforeEach(() => {
    AppState.currentState = 'background';
    jest.mocked(configService.getConfig).mockResolvedValue({
      autoSync: true,
      enableBackgroundTasks: true,
      enableBackgroundUpload: true,
      activeServerIndex: 0,
      servers: [server],
    } as never);
    jest.mocked(native.offerNativeTextUpload!).mockResolvedValue(true);
  });
  afterEach(() => {
    AppState.currentState = 'active';
  });

  async function prepare(automatic = true) {
    const version = beginClipboardUpload();
    await rememberClipboardUpload(version, server, content, 'OLD', automatic);
    return version;
  }

  it('offers the first attempt without a JS network failure and does not replay it', async () => {
    const version = await prepare();
    const signal = new AbortController().signal;
    expect(await offerInitialNativeUpload(version, server, signal)).toBe(true);
    const [payload] = jest.mocked(native.offerNativeTextUpload!).mock.calls[0];
    expect(JSON.parse(payload)).toMatchObject({
      text: content.text,
      baseline: 'OLD',
      initial: true,
    });
    await finishClipboardUpload(version, true);
    await retryPendingUpload(true);
    expect(api.putClipboard).not.toHaveBeenCalled();
    expect(native.offerNativeTextUpload).toHaveBeenCalledTimes(1);
  });

  it('keeps the existing send path when foreground or not automatic', async () => {
    const signal = new AbortController().signal;
    const manual = await prepare(false);
    expect(await offerInitialNativeUpload(manual, server, signal)).toBe(false);
    const foreground = await prepare();
    AppState.currentState = 'active';
    expect(await offerInitialNativeUpload(foreground, server, signal)).toBe(false);
    expect(native.offerNativeTextUpload).not.toHaveBeenCalled();
  });

  it('does not queue against a changed account even when only the password changed', async () => {
    const version = await prepare();
    jest
      .mocked(configService.getActiveServer)
      .mockResolvedValue({ ...server, password: 'changed' });
    expect(await offerInitialNativeUpload(version, server, new AbortController().signal)).toBe(
      false
    );
    expect(native.offerNativeTextUpload).not.toHaveBeenCalled();
  });

  it('revokes an initial offer cancelled while the bridge was writing', async () => {
    const version = await prepare();
    const controller = new AbortController();
    jest.mocked(native.offerNativeTextUpload!).mockImplementationOnce(async () => {
      controller.abort();
      return true;
    });
    expect(await offerInitialNativeUpload(version, server, controller.signal)).toBe(false);
    expect(native.cancelNativeTextUpload).toHaveBeenCalledTimes(2);
    await finishClipboardUpload(version, false, true);
    expect(native.offerNativeTextUpload).toHaveBeenCalledTimes(1);
  });
});
