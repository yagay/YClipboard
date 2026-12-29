import { requireOptionalNativeModule } from 'expo-modules-core';
import {
  applyXposedEngineConfig,
  getLastEngineApplyState,
  getSystemUiLocalNetworkAccessStatus,
  getXposedEngineHistoryAttachment,
  getXposedEngineHistoryPaged,
  subscribeEngineApplyState,
  subscribeXposedEngineEvents,
  testXposedEngineConnection,
  unavailableEngineStatus,
} from '@/services/xposedEngine/XposedEngine';
import type { AppConfig } from '@/types/storage';

jest.mock('react-native', () => ({ Platform: { OS: 'android' } }));
jest.mock('expo-modules-core', () => ({ requireOptionalNativeModule: jest.fn() }));

const native = {
  isEngineAvailable: jest.fn(),
  applyConfig: jest.fn(),
  getStatus: jest.fn(),
  triggerSync: jest.fn(),
  uploadNow: jest.fn(),
  clearEngineData: jest.fn(),
  getLogs: jest.fn(),
  getConfig: jest.fn(),
  getCurrentClipboard: jest.fn(),
  testConnection: jest.fn(),
  uploadText: jest.fn(),
  registerUploaded: jest.fn(),
  getHistory: jest.fn(),
  getHistoryPaged: jest.fn(),
  forceSyncHistory: jest.fn(),
  updateHistoryItem: jest.fn(),
  deleteHistoryItem: jest.fn(),
  clearHistory: jest.fn(),
  clearLogs: jest.fn(),
  getEngineStorageSize: jest.fn(),
  getDownloadedFile: jest.fn(),
  getHistoryAttachment: jest.fn(),
  setSystemUiLocalNetworkAccess: jest.fn(),
  getSystemUiLocalNetworkAccessStatus: jest.fn(),
  addListener: jest.fn(),
};

function config(overrides: Partial<AppConfig> = {}): AppConfig {
  return {
    servers: [],
    activeServerIndex: -1,
    enableSystemUiEngine: true,
    enableBackgroundTasks: true,
    ...overrides,
  } as AppConfig;
}

beforeEach(() => {
  jest.clearAllMocks();
  jest.mocked(requireOptionalNativeModule).mockReturnValue(native as never);
});

it('applyConfig 成功后记录已生效状态并通知监听器', async () => {
  native.applyConfig.mockResolvedValue({ applied: true, revision: 42 });
  const listener = jest.fn();
  const unsubscribe = subscribeEngineApplyState(listener);

  const result = await applyXposedEngineConfig(config(), 42);

  expect(result).toEqual({ applied: true, revision: 42 });
  expect(getLastEngineApplyState()).toMatchObject({ state: 'applied', revision: 42 });
  expect(listener).toHaveBeenCalledWith(expect.objectContaining({ state: 'applied' }));
  unsubscribe();
});

it('applyConfig 返回 storage_unavailable 时记录错误状态', async () => {
  native.applyConfig.mockResolvedValue({
    applied: false,
    revision: 7,
    error: 'storage_unavailable',
  });

  await applyXposedEngineConfig(config(), 8);

  expect(getLastEngineApplyState()).toMatchObject({
    state: 'error',
    revision: 7,
    error: 'storage_unavailable',
  });
});

it('引擎不可用时返回默认状态且不抛错', async () => {
  jest.mocked(requireOptionalNativeModule).mockReturnValue(null);
  await expect(getSystemUiLocalNetworkAccessStatus()).resolves.toEqual({ supported: false });
  await expect(getXposedEngineHistoryAttachment('item-1')).resolves.toBeNull();
  await expect(getXposedEngineHistoryPaged(0, 20)).resolves.toEqual({
    items: '[]',
    totalCount: 0,
  });
  await expect(applyXposedEngineConfig(config(), 1)).resolves.toMatchObject({
    applied: false,
    error: 'unavailable',
  });
});

it('历史分页与附件查询透传参数并解析结果', async () => {
  native.getHistoryPaged.mockResolvedValue({ items: '[{"id":"a"}]', totalCount: 9 });
  native.getHistoryAttachment.mockResolvedValue({ path: '/cache/a.bin', size: 12 });

  await expect(getXposedEngineHistoryPaged(10, 5, 'abc', 'Text')).resolves.toEqual({
    items: '[{"id":"a"}]',
    totalCount: 9,
  });
  expect(native.getHistoryPaged).toHaveBeenCalledWith(10, 5, 'abc', 'Text');

  await expect(getXposedEngineHistoryAttachment('item-9')).resolves.toEqual({
    path: '/cache/a.bin',
    size: 12,
  });
  expect(native.getHistoryAttachment).toHaveBeenCalledWith('', 'item-9');
});

it('测试连接序列化服务器配置并解析 Root 联网标记', async () => {
  native.testConnection.mockResolvedValue({ success: true, rootNetwork: true });
  const server = {
    type: 'syncclipboard' as const,
    url: 'https://clip.example.com',
    username: 'u',
    password: 'p',
  };

  await expect(testXposedEngineConnection(server)).resolves.toEqual({
    success: true,
    rootNetwork: true,
    error: '',
  });
  expect(native.testConnection).toHaveBeenCalledWith(JSON.stringify(server));
});

it('引擎事件订阅注册原生监听并可取消', () => {
  const remove = jest.fn();
  native.addListener.mockReturnValue({ remove });
  const listener = jest.fn();

  const unsubscribe = subscribeXposedEngineEvents(listener);

  expect(native.addListener).toHaveBeenCalledWith('onEngineEvent', listener);
  unsubscribe();
  expect(remove).toHaveBeenCalled();
});

it('不可用时的状态常量保持稳定', () => {
  expect(unavailableEngineStatus).toEqual({
    available: false,
    connected: false,
    running: false,
    pollingActive: false,
    signalRConnected: false,
    lastSyncTime: 0,
    overview: '',
  });
});
