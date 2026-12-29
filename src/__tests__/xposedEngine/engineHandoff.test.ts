import { AppState } from 'react-native';
import { configService } from '@/services/ConfigService';
import { applyXposedEngineConfig } from '@/services/xposedEngine/XposedEngine';
import { DEFAULT_APP_CONFIG } from '@/types/storage';
import { xposedEngineTask } from '@/longRunningTask/XposedEngineTask';

jest.mock('react-native', () => ({
  Platform: { OS: 'android' },
  AppState: { currentState: 'active', addEventListener: jest.fn() },
}));
jest.mock('@/services/ConfigService', () => ({ configService: { getConfig: jest.fn() } }));
jest.mock('@/services/history/EngineHistorySync', () => ({
  isEngineHistoryActive: async () => false,
}));
jest.mock('@/services/xposedEngine/XposedEngine', () => ({
  ...jest.requireActual('@/services/xposedEngine/XposedEngine'),
  applyXposedEngineConfig: jest.fn(),
  subscribeXposedEngineEvents: () => () => {},
}));

afterEach(async () => {
  await xposedEngineTask.stop();
  jest.clearAllMocks();
});

it('applies the background handoff from AppState while the foreground configuration is in flight', async () => {
  const remove = jest.fn();
  jest.mocked(AppState.addEventListener).mockReturnValue({ remove });
  const config = {
    ...DEFAULT_APP_CONFIG,
    appMode: 'root' as const,
    enableBackgroundTasks: true,
    enableSystemUiEngine: true,
  };
  jest.mocked(configService.getConfig).mockResolvedValue(config);
  const apply = jest.mocked(applyXposedEngineConfig);
  apply.mockResolvedValue({ applied: true, revision: 2 });
  let acknowledge!: (result: Awaited<ReturnType<typeof applyXposedEngineConfig>>) => void;
  apply.mockReturnValueOnce(
    new Promise((resolve) => {
      acknowledge = resolve;
    })
  );

  const starting = xposedEngineTask.start();
  await Promise.resolve();
  expect(apply).toHaveBeenNthCalledWith(1, config, expect.any(Number), true);
  const onStateChange = jest.mocked(AppState.addEventListener).mock.calls[0][1];
  onStateChange('inactive');
  onStateChange('background');
  acknowledge({ applied: true, revision: 1 });
  await starting;

  expect(apply).toHaveBeenCalledTimes(2);
  expect(apply).toHaveBeenNthCalledWith(2, config, expect.any(Number), false);
  await xposedEngineTask.stop();
  expect(remove).toHaveBeenCalledTimes(1);
});
