import { historyStorage } from '@/storage';
import { HistorySyncStatus } from '@/types/clipboard';
import { configService } from '@/services/ConfigService';
import {
  deleteXposedEngineHistoryItem,
  getXposedEngineHistory,
  updateXposedEngineHistoryItem,
} from '@/services/xposedEngine/XposedEngine';
import {
  isEngineHistoryActive,
  mapEngineHistoryRecord,
  syncEngineHistoryToApp,
  syncEngineRecordUpdate,
} from '@/services/history/EngineHistorySync';

const mockStore = new Map<string, string>();

jest.mock('@react-native-async-storage/async-storage', () => ({
  __esModule: true,
  default: {
    getItem: jest.fn(async (key: string) => mockStore.get(key) ?? null),
    setItem: jest.fn(async (key: string, value: string) => {
      mockStore.set(key, value);
    }),
    removeItem: jest.fn(async (key: string) => {
      mockStore.delete(key);
    }),
  },
}));
jest.mock('@/storage', () => ({
  historyStorage: {
    getItem: jest.fn(),
    addItem: jest.fn(),
    updateItem: jest.fn(),
  },
}));
jest.mock('@/services/ConfigService', () => ({ configService: { getConfig: jest.fn() } }));
jest.mock('@/services/xposedEngine/XposedEngine', () => ({
  getXposedEngineHistory: jest.fn(),
  forceXposedEngineHistorySync: jest.fn(),
  updateXposedEngineHistoryItem: jest.fn(),
  deleteXposedEngineHistoryItem: jest.fn(),
  isRootMode: (config: { appMode?: string } | null | undefined) => config?.appMode !== 'nonroot',
}));
jest.mock('@/utils/DiagnosticEvents', () => ({ recordDiagnostic: jest.fn() }));

beforeEach(() => {
  jest.clearAllMocks();
  mockStore.clear();
});

describe('mapEngineHistoryRecord', () => {
  it('把引擎条目映射为应用历史条目且标记为已同步', () => {
    const item = mapEngineHistoryRecord({
      id: 'engine-1',
      type: 'Text',
      text: 'hello',
      profileHash: 'hash-1',
      hasData: false,
      timestamp: 1000,
      starred: true,
      pinned: true,
      syncStatus: 'NeedSync',
    });

    expect(item).toMatchObject({
      type: 'Text',
      text: 'hello',
      profileHash: 'hash-1',
      hasData: false,
      timestamp: 1000,
      starred: true,
      pinned: true,
      isDeleted: false,
      syncStatus: HistorySyncStatus.Synced,
    });
  });

  it('忽略已删除或缺少 profileHash/type 的条目', () => {
    expect(mapEngineHistoryRecord({ type: 'Text', profileHash: 'h', isDeleted: true })).toBeNull();
    expect(mapEngineHistoryRecord({ type: 'Text' })).toBeNull();
    expect(mapEngineHistoryRecord({ profileHash: 'h' })).toBeNull();
    expect(mapEngineHistoryRecord(null)).toBeNull();
  });
});

describe('syncEngineHistoryToApp', () => {
  it('导入引擎历史新条目，并按 profileHash 更新已有条目的收藏/置顶标记', async () => {
    jest.mocked(getXposedEngineHistory).mockResolvedValue(
      JSON.stringify([
        {
          id: 'engine-new',
          type: 'Text',
          text: 'new',
          profileHash: 'hash-new',
          hasData: false,
          timestamp: 2000,
        },
        {
          id: 'engine-old',
          type: 'Text',
          text: 'old',
          profileHash: 'hash-old',
          starred: true,
          pinned: false,
        },
      ])
    );
    jest.mocked(historyStorage.getItem).mockImplementation(async (hash: string) => {
      if (hash !== 'hash-old') return null;
      return {
        type: 'Text',
        text: 'old',
        profileHash: 'hash-old',
        hasData: false,
        timestamp: 1000,
        starred: false,
        pinned: false,
      } as never;
    });

    const imported = await syncEngineHistoryToApp();

    expect(imported).toBe(1);
    expect(historyStorage.addItem).toHaveBeenCalledWith(
      expect.objectContaining({ profileHash: 'hash-new', syncStatus: HistorySyncStatus.Synced })
    );
    expect(historyStorage.updateItem).toHaveBeenCalledWith('hash-old', {
      starred: true,
      pinned: false,
    });
  });

  it('引擎历史为空或格式错误时返回 0 且不写入历史', async () => {
    jest.mocked(getXposedEngineHistory).mockResolvedValue('not-json');
    await expect(syncEngineHistoryToApp()).resolves.toBe(0);
    expect(historyStorage.addItem).not.toHaveBeenCalled();
  });
});

describe('syncEngineRecordUpdate', () => {
  it('按映射表把删除/收藏/置顶回写到引擎历史库', async () => {
    jest
      .mocked(getXposedEngineHistory)
      .mockResolvedValue(
        JSON.stringify([
          { id: 'engine-1', type: 'Text', text: 'a', profileHash: 'hash-1', hasData: false },
        ])
      );
    jest.mocked(historyStorage.getItem).mockResolvedValue(null);
    jest.mocked(historyStorage.addItem).mockResolvedValue({} as never);
    await syncEngineHistoryToApp();

    jest.mocked(updateXposedEngineHistoryItem).mockResolvedValue(true);
    jest.mocked(deleteXposedEngineHistoryItem).mockResolvedValue(true);

    await expect(syncEngineRecordUpdate('Text', 'hash-1', { starred: true })).resolves.toBe(
      'synced'
    );
    expect(updateXposedEngineHistoryItem).toHaveBeenCalledWith('engine-1', 'toggleStar');

    await expect(syncEngineRecordUpdate('Text', 'hash-1', { pinned: true })).resolves.toBe(
      'synced'
    );
    expect(updateXposedEngineHistoryItem).toHaveBeenCalledWith('engine-1', 'togglePin');

    await expect(syncEngineRecordUpdate('Text', 'hash-1', { isDelete: true })).resolves.toBe(
      'synced'
    );
    expect(deleteXposedEngineHistoryItem).toHaveBeenCalledWith('engine-1');
  });

  it('引擎库没有对应条目时直接返回 synced 且不调用引擎命令', async () => {
    await expect(syncEngineRecordUpdate('Text', 'missing', { isDelete: true })).resolves.toBe(
      'synced'
    );
    expect(deleteXposedEngineHistoryItem).not.toHaveBeenCalled();
  });
});

describe('isEngineHistoryActive', () => {
  it('仅在引擎开启且选择引擎历史同步实现时返回 true', async () => {
    jest.mocked(configService.getConfig).mockResolvedValue({
      enableSystemUiEngine: true,
      enableBackgroundTasks: true,
      enableHistorySync: true,
      historySyncImplementation: 'engine',
    } as never);
    await expect(isEngineHistoryActive()).resolves.toBe(true);

    jest.mocked(configService.getConfig).mockResolvedValue({
      enableSystemUiEngine: true,
      enableBackgroundTasks: true,
      enableHistorySync: true,
      historySyncImplementation: 'app',
    } as never);
    await expect(isEngineHistoryActive()).resolves.toBe(false);

    jest.mocked(configService.getConfig).mockResolvedValue({
      appMode: 'nonroot',
      enableSystemUiEngine: true,
      enableBackgroundTasks: true,
      enableHistorySync: true,
      historySyncImplementation: 'engine',
    } as never);
    await expect(isEngineHistoryActive()).resolves.toBe(false);
  });
});
