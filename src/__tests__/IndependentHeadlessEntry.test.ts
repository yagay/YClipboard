import * as ForegroundService from 'foreground-service';
import { configService } from '../services/ConfigService';
import ServiceRuntimeHeadlessTask from '../services/headless/ServiceRuntimeHeadlessTask';
import { runHeadlessServiceRuntimeSession } from '../services/headless/headlessServiceRuntimeSession';
import { DEFAULT_APP_CONFIG } from '../types/storage';

jest.mock('react-native', () => ({ Platform: { OS: 'android' } }));
jest.mock('foreground-service', () => ({
  getSessionId: jest.fn(),
  getStopReason: jest.fn(),
  cancelIndependentStartup: jest.fn(),
}));
jest.mock('../services/ConfigService', () => ({ configService: { getConfig: jest.fn() } }));
jest.mock('../services/ServiceRuntime', () => ({}));
jest.mock('../services/overlay/OverlayManager', () => ({}));
jest.mock('../services/statistics/HeadlessLifetimeTracking', () => ({
  startHeadlessLifetimeTracking: () => async () => {},
}));
jest.mock('../services/headless/headlessServiceRuntimeSession', () => ({
  runHeadlessServiceRuntimeSession: jest.fn(),
}));

const enabled = {
  ...DEFAULT_APP_CONFIG,
  enableIndependentBackground: true,
  enableBackgroundTasks: true,
  enableBackgroundUpload: true,
  backgroundRuntimeMode: 'foreground' as const,
  clipboardAccessMode: 'lsposed' as const,
};

beforeEach(() => {
  jest.clearAllMocks();
  (ForegroundService.getSessionId as jest.Mock).mockReturnValue('current');
  (ForegroundService.getStopReason as jest.Mock).mockReturnValue(null);
  (configService.getConfig as jest.Mock).mockResolvedValue(enabled);
});

it('runs the existing headless sync without an Activity when authorized', async () => {
  await ServiceRuntimeHeadlessTask({ sessionId: 'current', independentEntry: true });
  expect(runHeadlessServiceRuntimeSession).toHaveBeenCalledWith('current', expect.any(Object));
  expect(ForegroundService.cancelIndependentStartup).not.toHaveBeenCalled();
});

it.each(['stop', 'temporary'])('respects a saved %s command', async (reason) => {
  (ForegroundService.getStopReason as jest.Mock).mockReturnValue(reason);
  await ServiceRuntimeHeadlessTask({ sessionId: 'current', independentEntry: true });
  expect(ForegroundService.cancelIndependentStartup).toHaveBeenCalledWith('current');
  expect(runHeadlessServiceRuntimeSession).not.toHaveBeenCalled();
});

it('rejects stale native opt-in before initializing any sync tasks', async () => {
  (configService.getConfig as jest.Mock).mockResolvedValue(DEFAULT_APP_CONFIG);
  await ServiceRuntimeHeadlessTask({ sessionId: 'current', independentEntry: true });
  expect(ForegroundService.cancelIndependentStartup).toHaveBeenCalledWith('current');
  expect(runHeadlessServiceRuntimeSession).not.toHaveBeenCalled();
});

it('rejects unreadable config and ignores stale session IDs', async () => {
  (configService.getConfig as jest.Mock).mockRejectedValue(new Error('storage unavailable'));
  await ServiceRuntimeHeadlessTask({ sessionId: 'current', independentEntry: true });
  await ServiceRuntimeHeadlessTask({ sessionId: 'old', independentEntry: true });
  expect(ForegroundService.cancelIndependentStartup).toHaveBeenCalledTimes(1);
  expect(runHeadlessServiceRuntimeSession).not.toHaveBeenCalled();
});
