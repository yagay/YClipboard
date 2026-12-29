import type { ClipboardContent } from '@/types/clipboard';
import { HistoryTracker } from '../services/history/HistoryTracker';
import { clipboardMonitor } from '../services/clipboard/ClipboardMonitor';
import { historyService } from '../services/history/HistoryService';
import {
  loadLastTrackedHash,
  saveLastTrackedHash,
} from '../services/history/lastTrackedHashStorage';

jest.mock('../services/clipboard/ClipboardMonitor', () => ({
  clipboardMonitor: { addCallback: jest.fn(), removeCallback: jest.fn() },
}));
jest.mock('../services/history/HistoryService', () => ({
  historyService: { addLocalContent: jest.fn() },
}));
jest.mock('../services/history/lastTrackedHashStorage', () => ({
  loadLastTrackedHash: jest.fn(),
  saveLastTrackedHash: jest.fn(),
}));

const save = jest.mocked(historyService.addLocalContent);
const cursor = jest.mocked(saveLastTrackedHash);
const clip = (text: string): ClipboardContent => ({
  type: 'Text',
  text,
  profileHash: text,
  hasData: false,
});

function start() {
  const tracker = new HistoryTracker();
  tracker.startTracking();
  return jest.mocked(clipboardMonitor.addCallback).mock.calls[0][0];
}

beforeEach(() => {
  jest.clearAllMocks();
  jest.mocked(loadLastTrackedHash).mockResolvedValue(null);
  save.mockResolvedValue({} as Awaited<ReturnType<typeof historyService.addLocalContent>>);
});

it('串行保存本地内容，并在成功入库之后才更新去重游标', async () => {
  let finishFirst!: () => void;
  save.mockImplementationOnce(
    () =>
      new Promise((resolve) => {
        finishFirst = () =>
          resolve({} as Awaited<ReturnType<typeof historyService.addLocalContent>>);
      })
  );
  const callback = start();
  const first = callback(clip('one'));
  const second = callback(clip('two'));
  for (let i = 0; i < 10 && !finishFirst; i++) await Promise.resolve();
  expect(save).toHaveBeenCalledTimes(1);
  expect(cursor).not.toHaveBeenCalled();
  finishFirst();
  await Promise.all([first, second]);
  expect(cursor.mock.calls.map(([item]) => item.text)).toEqual(['one', 'two']);
});

it('短暂写入失败时重试一次，同一条内容不重复提交', async () => {
  save.mockRejectedValueOnce(new Error('database busy'));
  const callback = start();
  const item = clip('offline sample');
  await Promise.all([callback(item), callback(item)]);
  expect(save).toHaveBeenCalledTimes(2);
  expect(cursor).toHaveBeenCalledTimes(1);
});

it('持续失败不标记成功，后续同一条仍可入库', async () => {
  save.mockRejectedValueOnce(new Error('busy')).mockRejectedValueOnce(new Error('busy'));
  const callback = start();
  const item = clip('retry later');
  await callback(item);
  expect(cursor).not.toHaveBeenCalled();
  await callback(item);
  expect(save).toHaveBeenCalledTimes(3);
  expect(cursor).toHaveBeenCalledTimes(1);
});
