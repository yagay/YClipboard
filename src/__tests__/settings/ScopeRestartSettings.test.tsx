import { act, render } from '@testing-library/react-native';
import { Alert } from 'react-native';
import { hostNodes } from '../helpers/renderer';
import { ScopeRestartSettings } from '@/screens/settings/ScopeRestartSettings';
import { getScopeRestartStatus, restartSystemUi } from '@/services/gboard/ScopeRestart';
import { restartGboard } from '@/services/gboard/GboardSettings';

jest.mock('@/components/settings', () => ({
  SettingsSection: 'SettingsSection',
  SettingAction: 'SettingAction',
  SettingItem: 'SettingItem',
}));
jest.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
jest.mock('@/services/gboard/ScopeRestart', () => ({
  getScopeRestartStatus: jest.fn(),
  restartSystemUi: jest.fn(),
  unavailableScopeStatus: {
    connected: false,
    gboardScoped: false,
    systemUiScoped: false,
    frameworkScoped: false,
  },
}));
jest.mock('@/services/gboard/GboardSettings', () => ({ restartGboard: jest.fn() }));
jest.mock('@/services/gboard/ScopeHotReload', () => ({
  getReloadSnapshot: jest.fn().mockResolvedValue({
    connected: false,
    evidence: { systemUi: { targets: [] }, gboard: { targets: [] } },
  }),
  unavailableReloadSnapshot: {
    connected: false,
    evidence: { systemUi: { targets: [] }, gboard: { targets: [] } },
  },
  scopeState: jest.fn().mockReturnValue('unknown'),
  reloadScope: jest.fn(),
}));

const showMessage = jest.fn();
beforeEach(() => {
  jest.clearAllMocks();
  (getScopeRestartStatus as jest.Mock).mockResolvedValue({
    connected: true,
    gboardScoped: true,
    systemUiScoped: true,
    frameworkScoped: true,
  });
  (restartGboard as jest.Mock).mockResolvedValue({ status: 'ok' });
  (restartSystemUi as jest.Mock).mockResolvedValue({ status: 'ok' });
});
afterEach(() => jest.restoreAllMocks());

it('only requests the selected restart after confirmation', async () => {
  const alert = jest.spyOn(Alert, 'alert').mockImplementation(() => {});
  const view = await render(<ScopeRestartSettings showMessage={showMessage} rootMode />);
  const find = (label: string) =>
    hostNodes(view, 'SettingAction').find((button) => button.props.label === label)!;
  await act(async () => {
    find('settings.gboardRestart').props.onPress();
  });
  expect(restartGboard).not.toHaveBeenCalled();
  await act(async () => {
    await alert.mock.calls[0][2]?.[1].onPress?.();
  });
  expect(restartGboard).toHaveBeenCalledTimes(1);
  expect(restartSystemUi).not.toHaveBeenCalled();
  await act(async () => {
    find('settings.scopeRestartSystemUi').props.onPress();
  });
  await act(async () => {
    await alert.mock.calls[1][2]?.[1].onPress?.();
  });
  expect(restartSystemUi).toHaveBeenCalledTimes(1);
  expect(
    hostNodes(view, 'SettingItem').some(
      (item) => item.props.label === 'settings.scopeRestartFramework'
    )
  ).toBe(true);
});

it('keeps actions disabled if disconnected or in ordinary mode', async () => {
  (getScopeRestartStatus as jest.Mock).mockResolvedValue({
    connected: false,
    gboardScoped: false,
    systemUiScoped: false,
    frameworkScoped: false,
  });
  const view = await render(<ScopeRestartSettings showMessage={showMessage} rootMode={false} />);
  for (const item of hostNodes(view, 'SettingAction').filter((item) =>
    ['settings.gboardRestart', 'settings.scopeRestartSystemUi'].includes(item.props.label)
  )) {
    expect(item.props.disabled).toBe(true);
  }
});

it.each([
  ['root_not_granted', 'settings.scopeRestartRootNotGranted'],
  ['root_session_failed', 'settings.scopeRestartRootSessionFailed'],
  ['target_lookup_failed', 'settings.scopeRestartTargetLookupFailed'],
  ['root_failed', 'settings.scopeRestartFailed'],
  ['target_not_running', 'settings.scopeRestartTargetNotRunning'],
  ['target_ambiguous', 'settings.scopeRestartTargetAmbiguous'],
  ['restart_rejected', 'settings.scopeRestartRejected'],
  ['not_scoped', 'settings.scopeRestartNotScoped'],
  ['scope_unavailable', 'settings.scopeRestartDisconnected'],
  ['timeout', 'settings.scopeRestartTimeout'],
])('reports %s without claiming the user lacks Root permission', async (status, label) => {
  (restartSystemUi as jest.Mock).mockResolvedValue({ status });
  const alert = jest.spyOn(Alert, 'alert').mockImplementation(() => {});
  const view = await render(<ScopeRestartSettings showMessage={showMessage} rootMode />);
  const button = hostNodes(view, 'SettingAction').find(
    (item) => item.props.label === 'settings.scopeRestartSystemUi'
  )!;
  await act(async () => button.props.onPress());
  await act(async () => {
    await alert.mock.calls[0][2]?.[1].onPress?.();
  });
  expect(showMessage).toHaveBeenLastCalledWith(`${label} (${status})`, 'error');
});
