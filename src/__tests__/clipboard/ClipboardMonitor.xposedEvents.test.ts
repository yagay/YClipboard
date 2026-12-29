import { ClipboardMonitor } from '../../services/clipboard/ClipboardMonitor';
import type { LocalClipboard } from '../../services/clipboard/LocalClipboard';
import { setTimer, clearTimer } from 'native-timer';
import { AppState } from 'react-native';
import { isShizukuClipboardRequested, isXposedClipboardRequested } from '@/utils/clipboardProxy';
import * as shizuku from 'shizuku-clipboard';
import * as xposed from 'xposed-clipboard';

jest.mock('react-native', () => ({
  Platform: { OS: 'android' },
  AppState: { currentState: 'active' },
}));
jest.mock('native-timer', () => ({ setTimer: jest.fn(() => 'poll'), clearTimer: jest.fn() }));
jest.mock('../../services/clipboard/LocalClipboard', () => ({
  localClipboard: { registerCopyLifecycleCallbacks: jest.fn() },
}));
jest.mock('@/utils/clipboardProxy', () => ({
  isShizukuClipboardRequested: jest.fn(),
  isXposedClipboardRequested: jest.fn(),
}));
jest.mock('shizuku-clipboard', () => ({
  subscribeToPrimaryClipChanges: jest.fn(),
}));
jest.mock('xposed-clipboard', () => ({
  subscribeToPrimaryClipChanges: jest.fn(),
  isXposedModuleSupported: jest.fn(() => true),
  isXposedModuleActive: jest.fn(async () => true),
}));
jest.mock('../../services/StartupTiming', () => ({
  logStartupPoint: jest.fn(),
  measureStartup: (_stage: string, action: () => unknown) => action(),
}));

interface SubscriptionHandlers {
  changed: () => void;
  unavailable: () => void;
  available: () => void;
}

function setupSubscription(subscribe: jest.Mock, mode: 'ready' | 'unavailable') {
  const cleanup = jest.fn(async () => {});
  const handlers: SubscriptionHandlers = {
    changed: () => {},
    unavailable: () => {},
    available: () => {},
  };
  subscribe.mockImplementationOnce(async (changed, unavailable, available) => {
    handlers.changed = changed;
    handlers.unavailable = unavailable;
    handlers.available = available;
    if (mode === 'ready') {
      available?.();
    } else {
      unavailable?.();
    }
    return cleanup;
  });
  return { handlers, cleanup };
}

const flush = async () => {
  for (let i = 0; i < 6; i++) {
    await Promise.resolve();
  }
  await new Promise<void>((resolve) => setImmediate(resolve));
};

let monitor: ClipboardMonitor;
let readClipboard: jest.Mock;

beforeEach(() => {
  jest.clearAllMocks();
  jest.mocked(isXposedClipboardRequested).mockResolvedValue(false);
  jest.mocked(isShizukuClipboardRequested).mockResolvedValue(true);
  jest.mocked(xposed.isXposedModuleSupported).mockReturnValue(true);
  jest.mocked(xposed.isXposedModuleActive).mockResolvedValue(true);
  readClipboard = jest.fn(async () => null);
  monitor = new ClipboardMonitor({
    registerCopyLifecycleCallbacks: jest.fn(),
    getClipboardContent: readClipboard,
  } as unknown as LocalClipboard);
});

afterEach(async () => {
  await monitor.stop();
});

it('Xposed 启用且模块在线时使用 Xposed 事件监听，不启动轮询', async () => {
  jest.mocked(isXposedClipboardRequested).mockResolvedValue(true);
  jest.mocked(isShizukuClipboardRequested).mockResolvedValue(false);
  const { handlers } = setupSubscription(
    jest.mocked(xposed.subscribeToPrimaryClipChanges),
    'ready'
  );
  const changed = jest.fn();
  monitor.addCallback(changed);

  await monitor.start();
  await flush();

  expect(xposed.subscribeToPrimaryClipChanges).toHaveBeenCalledTimes(1);
  expect(shizuku.subscribeToPrimaryClipChanges).not.toHaveBeenCalled();
  expect(setTimer).not.toHaveBeenCalled();

  const content = { type: 'Text', text: 'from xposed event', hasData: false, profileHash: 'x1' };
  readClipboard.mockResolvedValue(content);
  handlers.changed();
  await flush();
  expect(changed).toHaveBeenCalledWith(content);
});

it('Xposed 暂不可用时进入轮询，模块恢复后停止轮询并补读', async () => {
  jest.mocked(isXposedClipboardRequested).mockResolvedValue(true);
  jest.mocked(isShizukuClipboardRequested).mockResolvedValue(false);
  const { handlers } = setupSubscription(
    jest.mocked(xposed.subscribeToPrimaryClipChanges),
    'unavailable'
  );
  const changed = jest.fn();
  monitor.addCallback(changed);

  await monitor.start();
  await flush();
  expect(setTimer).toHaveBeenCalledTimes(1);

  const content = {
    type: 'Text',
    text: 'copied while inactive',
    hasData: false,
    profileHash: 'x2',
  };
  readClipboard.mockResolvedValue(content);
  handlers.available();
  await flush();

  expect(clearTimer).toHaveBeenCalledWith('poll');
  expect(changed).toHaveBeenCalledWith(content);
});

it('配置从 Shizuku 切换到 Xposed 时释放旧订阅并改用 Xposed 事件源', async () => {
  const shizukuSubscription = setupSubscription(
    jest.mocked(shizuku.subscribeToPrimaryClipChanges),
    'ready'
  );
  const xposedSubscription = setupSubscription(
    jest.mocked(xposed.subscribeToPrimaryClipChanges),
    'ready'
  );

  await monitor.start();
  await flush();
  expect(shizuku.subscribeToPrimaryClipChanges).toHaveBeenCalledTimes(1);
  expect(xposed.subscribeToPrimaryClipChanges).not.toHaveBeenCalled();

  jest.mocked(isXposedClipboardRequested).mockResolvedValue(true);
  await monitor.refreshListeningMode();
  await flush();

  expect(shizukuSubscription.cleanup).toHaveBeenCalledTimes(1);
  expect(xposed.subscribeToPrimaryClipChanges).toHaveBeenCalledTimes(1);
  expect(setTimer).not.toHaveBeenCalled();
  expect(xposedSubscription.cleanup).not.toHaveBeenCalled();
});

it('Xposed 未激活且同时启用 Shizuku 时回退使用 Shizuku 事件源', async () => {
  jest.mocked(isXposedClipboardRequested).mockResolvedValue(true);
  jest.mocked(isShizukuClipboardRequested).mockResolvedValue(true);
  jest.mocked(xposed.isXposedModuleActive).mockResolvedValue(false);
  setupSubscription(jest.mocked(shizuku.subscribeToPrimaryClipChanges), 'ready');

  await monitor.start();
  await flush();

  expect(shizuku.subscribeToPrimaryClipChanges).toHaveBeenCalledTimes(1);
  expect(xposed.subscribeToPrimaryClipChanges).not.toHaveBeenCalled();
  expect(setTimer).not.toHaveBeenCalled();
});

it('关闭全部获取开关后注销事件监听并回退轮询', async () => {
  const shizukuSubscription = setupSubscription(
    jest.mocked(shizuku.subscribeToPrimaryClipChanges),
    'ready'
  );

  await monitor.start();
  await flush();
  expect(setTimer).not.toHaveBeenCalled();

  jest.mocked(isShizukuClipboardRequested).mockResolvedValue(false);
  jest.mocked(isXposedClipboardRequested).mockResolvedValue(false);
  await monitor.refreshListeningMode();
  await flush();

  expect(shizukuSubscription.cleanup).toHaveBeenCalledTimes(1);
  expect(setTimer).toHaveBeenCalledTimes(1);
});

it('Xposed 事件源启用时进入后台仍保留监听，不注销订阅', async () => {
  jest.mocked(isXposedClipboardRequested).mockResolvedValue(true);
  jest.mocked(isShizukuClipboardRequested).mockResolvedValue(false);
  const { cleanup } = setupSubscription(jest.mocked(xposed.subscribeToPrimaryClipChanges), 'ready');

  await monitor.start();
  await flush();
  monitor.setNativeClipboardRequested(true);
  (AppState as { currentState: string }).currentState = 'background';

  await monitor.handleBackground();
  await flush();

  expect(cleanup).not.toHaveBeenCalled();
  expect(setTimer).not.toHaveBeenCalled();
  (AppState as { currentState: string }).currentState = 'active';
});

it('未启用原生事件源且后台开关关闭时，进入后台停止监听', async () => {
  jest.mocked(isXposedClipboardRequested).mockResolvedValue(true);
  jest.mocked(isShizukuClipboardRequested).mockResolvedValue(false);
  const { cleanup } = setupSubscription(jest.mocked(xposed.subscribeToPrimaryClipChanges), 'ready');

  await monitor.start();
  await flush();
  monitor.setNativeClipboardRequested(false);
  (AppState as { currentState: string }).currentState = 'background';

  await monitor.handleBackground();
  await flush();

  expect(cleanup).toHaveBeenCalledTimes(1);
  (AppState as { currentState: string }).currentState = 'active';
});
