import AsyncStorage from '@react-native-async-storage/async-storage';
import * as native from 'native-util';
import { AppState } from 'react-native';
import type { ClipboardContent } from '../types/clipboard';

const mockDownloadData = jest.fn();
const mockSetRemoteClipboard = jest.fn();

jest.mock('../services/history/HistoryService', () => ({
  historyService: {
    addLocalContent: jest.fn(),
    getItem: jest.fn(async () => null),
  },
}));

jest.mock('../services/client/ClientService', () => ({
  getClientService: () => ({
    downloadData: mockDownloadData,
    setRemoteClipboard: mockSetRemoteClipboard,
  }),
}));

jest.mock('../services/ConfigService', () => ({
  configService: {
    getActiveServer: jest.fn(),
    getConfig: jest.fn(),
  },
}));

jest.mock('@react-native-async-storage/async-storage', () => ({
  getItem: jest.fn(),
  setItem: jest.fn(),
  removeItem: jest.fn(),
}));

jest.mock('native-util', () => ({
  offerNativeTextUpload: jest.fn(),
  cancelNativeTextUpload: jest.fn(),
}));

jest.mock('../services/NetworkAutoSwitchService', () => ({
  networkAutoSwitchService: {
    ensureCurrentServer: jest.fn(async () => undefined),
  },
}));

jest.mock('../services/ClientFactory', () => ({
  createClientFromConfig: jest.fn(),
}));

jest.mock('../services/sync/NativeRemoteReception', () => ({
  noteNativeRemoteDelivery: jest.fn(),
}));

jest.mock('../services/sync/RemoteClipboardMonitor', () => ({
  remoteClipboardMonitor: {
    fetchLatest: jest.fn(),
    refresh: jest.fn(),
  },
}));

jest.mock('../services/sync/SyncState', () => ({
  clipboardSyncState: {
    getState: jest.fn(() => ({ remoteContent: null })),
    setState: jest.fn(),
    setDownloadingRemote: jest.fn(),
    setDownloadProgress: jest.fn(),
    clearDownloadState: jest.fn(),
    setUploadingClipboard: jest.fn(),
    setUploadProgress: jest.fn(),
    setRemoteContent: jest.fn(),
  },
}));

jest.mock('../services/clipboard/ClipboardMonitor', () => ({
  clipboardMonitor: {
    getLastContent: jest.fn(),
    triggerCheck: jest.fn(),
  },
}));

jest.mock('../services/clipboard/LocalClipboard', () => ({
  localClipboard: {
    setClipboardContent: jest.fn(),
  },
}));

import { downloadRemoteClipboard, setRemoteClipboard } from '../services/sync/ClipboardSyncActions';
import { configService } from '../services/ConfigService';
import { networkAutoSwitchService } from '../services/NetworkAutoSwitchService';
import { remoteClipboardMonitor } from '../services/sync/RemoteClipboardMonitor';
import { clipboardSyncState } from '../services/sync/SyncState';
import { historyService } from '../services/history/HistoryService';
import { createHistoryItem } from '../types/clipboard';

describe('setRemoteClipboard', () => {
  const localContent: ClipboardContent = {
    type: 'Text',
    text: 'local text',
    hasData: false,
    profileHash: 'local',
  };

  beforeEach(() => {
    jest.clearAllMocks();
    (configService.getActiveServer as jest.Mock).mockResolvedValue({
      id: 'home',
      type: 'syncclipboard',
      url: 'https://home.example',
    });
  });

  it('上传底层不执行网络自动切换预检', async () => {
    await setRemoteClipboard(localContent, new AbortController().signal);

    expect(networkAutoSwitchService.ensureCurrentServer).not.toHaveBeenCalled();
    expect(mockSetRemoteClipboard).toHaveBeenCalledWith(
      localContent,
      expect.any(Function),
      expect.any(AbortSignal)
    );
  });

  it('uses the native first attempt without reporting delivery until the server accepts it', async () => {
    const server = (await configService.getActiveServer())!;
    let pending: string | null = null;
    jest.mocked(AsyncStorage.getItem).mockImplementation(async () => pending);
    jest.mocked(AsyncStorage.setItem).mockImplementation(async (_, value) => {
      pending = value;
    });
    jest.mocked(AsyncStorage.removeItem).mockImplementation(async () => {
      pending = null;
    });
    const previousAppState = AppState.currentState;
    const previous = clipboardSyncState.getState();
    jest.mocked(configService.getConfig).mockResolvedValue({
      enableBackgroundTasks: true,
      enableBackgroundUpload: true,
      activeServerIndex: 0,
      servers: [server],
    } as never);
    jest
      .mocked(historyService.getItem)
      .mockResolvedValue(
        createHistoryItem({ ...localContent, profileHash: localContent.profileHash!, timestamp: 1 })
      );
    jest.mocked(clipboardSyncState.getState).mockReturnValueOnce({
      ...previous,
      remoteContent: { ...localContent, profileHash: 'remote' },
    });
    jest.mocked(native.offerNativeTextUpload!).mockResolvedValue(true);
    AppState.currentState = 'background';
    try {
      expect(
        await setRemoteClipboard(localContent, new AbortController().signal, undefined, true)
      ).toBe(false);
      expect(native.offerNativeTextUpload).toHaveBeenCalledTimes(1);
      expect(mockSetRemoteClipboard).not.toHaveBeenCalled();
      expect(clipboardSyncState.setRemoteContent).not.toHaveBeenCalled();
    } finally {
      AppState.currentState = previousAppState;
    }
  });
});

describe('downloadRemoteClipboard', () => {
  const remoteContent: ClipboardContent = {
    type: 'Image',
    text: 'remote.png',
    hasData: true,
    fileName: 'remote.png',
    fileSize: 10,
    profileHash: 'remote',
  };

  beforeEach(() => {
    jest.clearAllMocks();
    mockDownloadData.mockResolvedValue({ ...remoteContent, fileUri: 'file:///remote.png' });
  });

  it('信任已获取的远程内容，下载前不重新拉取', async () => {
    await downloadRemoteClipboard(remoteContent);

    expect(remoteClipboardMonitor.fetchLatest).not.toHaveBeenCalled();
    expect(mockDownloadData).toHaveBeenCalledWith(
      remoteContent,
      expect.any(Function),
      expect.any(AbortSignal)
    );
  });
});
