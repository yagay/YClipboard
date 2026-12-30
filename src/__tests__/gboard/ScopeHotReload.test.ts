import { Platform } from 'react-native';
import {
  automaticallyReloadChangedScopes,
  getReloadSnapshot,
  scopeState,
} from '@/services/gboard/ScopeHotReload';
const current = 'a'.repeat(64),
  previous = 'b'.repeat(64);
let mockGboardLoaded = previous;
let mockGboardState = 'stale';
const mockHotReloadScope = jest.fn(async (scope: string) => {
  if (scope === 'gboard') {
    mockGboardLoaded = current;
    mockGboardState = 'up_to_date';
  }
  return { status: 'submitted' };
});
const mockSnapshot = jest.fn(async () => ({
  connected: true,
  systemUiInstalled: current,
  systemUiLoaded: current,
  systemUiTargets: ['stale'],
  gboardInstalled: current,
  gboardTargets: [mockGboardState],
}));
jest.mock('expo-modules-core', () => ({
  requireOptionalNativeModule: () => ({
    getScopeReloadSnapshot: mockSnapshot,
    hotReloadScope: mockHotReloadScope,
  }),
}));
jest.mock('@/services/gboard/GboardSettings', () => ({
  probeGboardHooks: async () => ({ status: 'ok', scopeRevision: mockGboardLoaded }),
}));
jest.mock('@/utils/DiagnosticEvents', () => ({ recordDiagnostic: jest.fn() }));
it('automatically reloads only the changed Gboard target and verifies live revision', async () => {
  const previousPlatform = Platform.OS;
  Platform.OS = 'android';
  try {
    await automaticallyReloadChangedScopes(() => true);
    expect(mockHotReloadScope.mock.calls).toEqual([['gboard']]);
    const after = await getReloadSnapshot();
    expect(scopeState(after, 'systemUi')).toBe('unchanged');
    expect(scopeState(after, 'gboard')).toBe('current');
  } finally {
    Platform.OS = previousPlatform;
  }
});
