import * as native from 'native-util';
import { historyService } from '../services/history/HistoryService';
import {
  configureNativeReception,
  drainNativeRemoteInbox,
} from '../services/sync/NativeRemoteReception';
import { DEFAULT_APP_CONFIG } from '../types/storage';

jest.mock('react-native', () => ({ Platform: { OS: 'android' } }));
jest.mock('native-util', () => ({
  configureNativeRemoteReceiver: jest.fn(),
  readNativeRemoteInbox: jest.fn(),
  ackNativeRemoteInbox: jest.fn(),
}));
jest.mock('../services/history/HistoryService', () => ({
  historyService: { addRemoteContent: jest.fn() },
}));
jest.mock('../services/ConfigService', () => ({ configService: {} }));
jest.mock('@/i18n', () => ({ __esModule: true, default: { t: (key: string) => key } }));

const config = {
  ...DEFAULT_APP_CONFIG,
  activeServerIndex: 0,
  servers: [{ id: 's1', type: 'syncclipboard' as const, url: 'https://example.com' }],
  showRemoteClipboardNotification: true,
};

beforeEach(() => jest.resetAllMocks());

it('does not authorize native reception when background execution is disabled', async () => {
  await configureNativeReception(config, false);
  expect(native.configureNativeRemoteReceiver).toHaveBeenCalledWith(null);
});

it('writes a scoped configuration before service startup', async () => {
  await configureNativeReception(config, true);
  const encoded = jest.mocked(native.configureNativeRemoteReceiver).mock.calls[0][0];
  expect(JSON.parse(encoded!)).toMatchObject({ server: { id: 's1' }, notify: true });
});

it('does not remove a native receipt until the existing history database accepts it', async () => {
  const rows = [
    {
      id: 'r1',
      serverId: 's1',
      timestamp: 123,
      profile: { type: 'Text', text: 'example', hash: 'h', hasData: false },
    },
  ];
  jest.mocked(native.readNativeRemoteInbox).mockResolvedValue(JSON.stringify(rows));
  jest.mocked(historyService.addRemoteContent).mockRejectedValueOnce(new Error('DB busy'));
  await drainNativeRemoteInbox();
  expect(native.ackNativeRemoteInbox).not.toHaveBeenCalled();
  jest.mocked(historyService.addRemoteContent).mockResolvedValueOnce({} as never);
  jest.mocked(native.ackNativeRemoteInbox).mockResolvedValue(true);
  await drainNativeRemoteInbox();
  expect(historyService.addRemoteContent).toHaveBeenLastCalledWith(
    expect.objectContaining({ timestamp: 123, text: 'example' })
  );
  expect(native.ackNativeRemoteInbox).toHaveBeenCalledWith('r1');
});

it('sets the native schedule flag only for explicit scheduled reception', async () => {
  await configureNativeReception(config, true, true);
  const encoded = jest.mocked(native.configureNativeRemoteReceiver).mock.calls[0][0];
  expect(JSON.parse(encoded!)).toMatchObject({ scheduled: true, notify: true });
});

it('cancels native reception when scheduled mode is disallowed', async () => {
  await configureNativeReception(config, false, true);
  expect(native.configureNativeRemoteReceiver).toHaveBeenCalledWith(null);
});

it('only requests reboot persistence when the scheduled mode and independent switch are both enabled', async () => {
  const enabled = { ...config, enableIndependentBackground: true };
  await configureNativeReception(enabled, true, true);
  await configureNativeReception(enabled, true, false);
  await configureNativeReception(config, true, true);
  const [scheduled, realtime, disabled] = jest.mocked(native.configureNativeRemoteReceiver).mock
    .calls;
  expect(JSON.parse(scheduled[0]!).persisted).toBe(true);
  expect(JSON.parse(realtime[0]!).persisted).toBe(false);
  expect(JSON.parse(disabled[0]!).persisted).toBe(false);
});

it('can arm native upload without enabling background receive', async () => {
  await configureNativeReception(
    {
      ...config,
      enableBackgroundTasks: true,
      showRemoteClipboardNotification: false,
      enableBackgroundDownload: false,
      enableBackgroundUpload: true,
    },
    false,
    false,
    true
  );
  const [encoded] = jest.mocked(native.configureNativeRemoteReceiver).mock.calls[0];
  expect(JSON.parse(encoded!)).toMatchObject({ uploadAllowed: true, receiveAllowed: false });
});
