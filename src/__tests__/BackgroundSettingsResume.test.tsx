jest.mock('@/services/clipboard/PrivilegedClipboard', () => ({
  readPrivilegedText: jest.fn(),
  closePrivilegedRoot: jest.fn(),
}));
import React from 'react';
// @ts-expect-error React Native 的 Jest 依赖提供 renderer，但未附带类型声明。
import TestRenderer, { act } from 'react-test-renderer';
import { Alert, Platform } from 'react-native';
import { openClipboardNotificationChannel } from 'native-util';
import { BackgroundSettings } from '../screens/settings/BackgroundSettings';
import { requestServiceRuntime } from '../services/ServiceRuntime';
import { useSettingsStore } from '../stores';
import { configService } from '../services/ConfigService';
import { DEFAULT_APP_CONFIG, type AppConfig } from '../types/storage';

jest.mock('native-util', () => ({ openClipboardNotificationChannel: jest.fn(() => true) }));
jest.mock('../components/settings', () => ({
  SettingsSection: 'section',
  SettingSwitch: 'setting-switch',
  SettingDropdown: 'setting-dropdown',
  SettingAction: 'setting-action',
}));
jest.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
jest.mock('../stores', () => ({ useSettingsStore: jest.fn() }));
jest.mock('../services/ServiceRuntime', () => ({ requestServiceRuntime: jest.fn() }));
jest.mock('../services/ConfigService', () => ({ configService: { updateModule: jest.fn() } }));
jest.mock('../utils/notificationPermission', () => ({ requestNotificationPermission: jest.fn() }));
jest.mock('clipboard-overlay', () => ({
  hasOverlayPermission: jest.fn(() => false),
  requestOverlayPermission: jest.fn(),
}));
jest.mock('shizuku-clipboard', () => ({
  isShizukuAvailable: jest.fn(() => true),
  hasShizukuPermission: jest.fn(() => false),
  requestShizukuPermission: jest.fn(() => true),
}));

const mockEnable = jest.fn();
const mockPause = jest.fn();
const showMessage = jest.fn();
let root: ReturnType<typeof TestRenderer.create>;
const testGlobal = globalThis as typeof globalThis & { IS_REACT_ACT_ENVIRONMENT?: boolean };
let previousAct: boolean | undefined;
function toggle() {
  return root.root.findAllByType('setting-switch')[0];
}
async function render(
  paused: boolean,
  config: Partial<AppConfig> = { enableBackgroundTasks: paused }
) {
  (useSettingsStore as unknown as jest.Mock).mockReturnValue({
    config,
    isTempDisabledBackgroundTasks: paused,
    setEnableBackgroundTasks: mockEnable,
    setTempDisabledBackgroundTasks: mockPause,
  });
  await act(async () => {
    root = TestRenderer.create(<BackgroundSettings showMessage={showMessage} />);
  });
}
beforeEach(() => {
  jest.clearAllMocks();
  previousAct = testGlobal.IS_REACT_ACT_ENVIRONMENT;
  testGlobal.IS_REACT_ACT_ENVIRONMENT = true;
  (requestServiceRuntime as jest.Mock).mockResolvedValue(undefined);
  jest.mocked(configService.updateModule).mockResolvedValue(DEFAULT_APP_CONFIG);
});
afterEach(async () => {
  await act(async () => root?.unmount());
  testGlobal.IS_REACT_ACT_ENVIRONMENT = previousAct;
  jest.restoreAllMocks();
});
it('临时停止后，按钮等待共享运行时恢复再显示开启', async () => {
  let release!: () => void;
  (requestServiceRuntime as jest.Mock).mockReturnValue(
    new Promise<void>((resolve) => {
      release = resolve;
    })
  );
  await render(true);
  let pending!: Promise<void>;
  await act(async () => {
    pending = toggle().props.onChange(true);
  });
  const requested = (requestServiceRuntime as jest.Mock).mock.calls;
  const enabledEarly = toggle().props.value;
  release();
  await act(async () => {
    await pending;
  });
  expect(requested).toEqual([[true]]);
  expect(enabledEarly).toBe(false);
  expect(toggle().props.value).toBe(true);
});
it('恢复失败保留关闭显示并提示原因', async () => {
  (requestServiceRuntime as jest.Mock).mockRejectedValueOnce(new Error('startup failed'));
  await render(true);
  await act(async () => {
    await toggle().props.onChange(true);
  });
  expect(toggle().props.value).toBe(false);
  expect(showMessage).toHaveBeenCalledWith('startup failed', 'error');
});
it('永久停止后的确认开启也请求运行时', async () => {
  const alert = jest.spyOn(Alert, 'alert').mockImplementation(() => {});
  await render(false);
  await act(async () => {
    await toggle().props.onChange(true);
  });
  const buttons = alert.mock.calls[0][2]!;
  await act(async () => {
    await buttons[1].onPress?.();
  });
  expect(requestServiceRuntime).toHaveBeenCalledWith(true);
  expect(mockEnable).toHaveBeenCalledWith(true);
});

it('旧配置缺少新增字段时仍展示 Root 和 LSPosed 读取模式以及独立后台策略', async () => {
  const original = Platform.OS;
  Platform.OS = 'android';
  try {
    await render(false);
    const selector = root.root
      .findAllByType('setting-dropdown')
      .find(
        (item: { props: { label: string } }) => item.props.label === 'settings.clipboardAccessMode'
      );
    expect(selector.props.value).toBe('legacy');
    expect(selector.props.options.map((option: { value: string }) => option.value)).toEqual(
      expect.arrayContaining(['root', 'lsposed', 'shizuku', 'overlay'])
    );
    expect(
      root.root
        .findAllByType('setting-dropdown')
        .some((item: { props: { label: string } }) => item.props.label === 'settings.runtimeMode')
    ).toBe(true);
  } finally {
    Platform.OS = original;
  }
});

it.each(['root', 'lsposed'] as const)('严格 %s 模式不显示无关的旧读取开关', async (mode) => {
  const original = Platform.OS;
  Platform.OS = 'android';
  try {
    await render(false, {
      enableBackgroundTasks: true,
      clipboardAccessMode: mode,
      clipboardFallback: false,
    });
    const labels = root.root
      .findAllByType('setting-switch')
      .map((item: { props: { label: string } }) => item.props.label);
    expect(labels).not.toContain('settings.clipboardOverlay');
    expect(labels).not.toContain('settings.shizukuClipboard');
  } finally {
    Platform.OS = original;
  }
});

function settingLabels() {
  return root.root
    .findAllByType('setting-switch')
    .map((item: { props: { label: string } }) => item.props.label);
}

it.each([
  ['root', false, true, true, false, false],
  ['lsposed', true, true, true, false, false],
  ['shizuku', true, false, true, false, false],
  ['overlay', true, false, true, false, false],
  ['native', true, false, false, false, false],
  ['legacy', true, false, false, true, true],
  ['auto', false, false, false, false, false],
] as const)(
  'mode %s exposes only effective controls',
  async (mode, fallback, file, canFallback, shizuku, overlay) => {
    const original = Platform.OS;
    Platform.OS = 'android';
    try {
      await render(false, {
        enableBackgroundTasks: true,
        clipboardAccessMode: mode,
        clipboardFallback: fallback,
      });
      const labels = settingLabels();
      expect(labels.includes('settings.clipboardFileSync')).toBe(file);
      expect(labels.includes('settings.clipboardFallback')).toBe(canFallback);
      expect(labels.includes('settings.shizukuClipboard')).toBe(shizuku);
      expect(labels.includes('settings.clipboardOverlay')).toBe(overlay);
      expect(
        root.root
          .findAllByType('setting-dropdown')
          .some(
            (item: { props: { label: string } }) =>
              item.props.label === 'settings.clipboardFallbackMethod'
          )
      ).toBe(mode === 'auto' || (canFallback && fallback));
    } finally {
      Platform.OS = original;
    }
  }
);

it.each(['root', 'foreground', 'shizuku', 'legacy'] as const)(
  'runtime %s shows only independently configurable controls',
  async (mode) => {
    const original = Platform.OS;
    Platform.OS = 'android';
    try {
      await render(false, { enableBackgroundTasks: true, backgroundRuntimeMode: mode });
      const labels = settingLabels();
      expect(labels.includes('settings.foregroundNotification')).toBe(mode === 'legacy');
      expect(labels.includes('settings.foregroundServiceSticky')).toBe(mode === 'legacy');
      expect(labels.includes('settings.overlayKeepAlive')).toBe(mode === 'legacy');
      expect(labels.includes('settings.shizukuRecovery')).toBe(mode === 'legacy');
      expect(labels).toContain('settings.tileRecovery');
    } finally {
      Platform.OS = original;
    }
  }
);

it('explicit overlay selection persists only the mode before requesting permission', async () => {
  const original = Platform.OS;
  Platform.OS = 'android';
  const alert = jest.spyOn(Alert, 'alert').mockImplementation(() => {});
  try {
    await render(false, { enableBackgroundTasks: true, enableClipboardOverlay: false });
    await act(async () => {
      root.root.findAllByType('setting-dropdown')[0].props.onChange('overlay');
    });
    await act(async () => {
      await alert.mock.calls[0][2]![1].onPress?.();
    });
    expect(configService.updateModule).toHaveBeenCalledWith('clipboard', {
      clipboardAccessMode: 'overlay',
    });
  } finally {
    Platform.OS = original;
  }
});

it('runtime selection keeps original switches saved rather than overwriting them', async () => {
  const original = Platform.OS;
  Platform.OS = 'android';
  try {
    await render(false, {
      enableBackgroundTasks: true,
      enableShizukuRecovery: true,
      enableOverlayKeepAlive: true,
      enableForegroundNotification: false,
    });
    await act(async () => {
      await root.root
        .findAllByType('setting-dropdown')
        .find((item: { props: { label: string } }) => item.props.label === 'settings.runtimeMode')
        .props.onChange('root');
    });
    expect(configService.updateModule).toHaveBeenCalledWith('background', {
      backgroundRuntimeMode: 'root',
      backgroundRuntimeModeExplicit: true,
    });
  } finally {
    Platform.OS = original;
  }
});

it('auto with a privileged priority exposes file sync but not a redundant fallback switch', async () => {
  const original = Platform.OS;
  Platform.OS = 'android';
  try {
    await render(false, {
      enableBackgroundTasks: true,
      clipboardAccessMode: 'auto',
      clipboardAutoPriority: 'lsposed-first',
    });
    expect(settingLabels()).toContain('settings.clipboardFileSync');
    expect(settingLabels()).not.toContain('settings.clipboardFallback');
  } finally {
    Platform.OS = original;
  }
});

it('Root backup method is separately selected without changing old reading switches', async () => {
  const original = Platform.OS;
  Platform.OS = 'android';
  try {
    await render(false, {
      clipboardAccessMode: 'root',
      clipboardFallback: true,
      enableShizukuClipboard: true,
      enableClipboardOverlay: true,
    });
    const backup = root.root
      .findAllByType('setting-dropdown')
      .find(
        (item: { props: { label: string } }) =>
          item.props.label === 'settings.clipboardFallbackMethod'
      );
    expect(backup.props.value).toBe('shizuku-overlay');
    await act(async () => {
      await backup.props.onChange('native');
    });
    expect(configService.updateModule).toHaveBeenCalledWith('clipboard', {
      clipboardFallbackMethod: 'native',
    });
  } finally {
    Platform.OS = original;
  }
});

it.each(['root', 'lsposed'] as const)(
  'default follows %s without unrelated recovery settings',
  async (mode) => {
    const original = Platform.OS;
    Platform.OS = 'android';
    try {
      await render(false, {
        enableBackgroundTasks: true,
        clipboardAccessMode: mode,
        enableShizukuRecovery: true,
        enableOverlayKeepAlive: true,
      });
      const selector = root.root
        .findAllByType('setting-dropdown')
        .find((item: { props: { label: string } }) => item.props.label === 'settings.runtimeMode');
      expect(selector.props.value).toBe('auto');
      expect(selector.props.description).toContain(`settings.runtimeHint_${mode}`);
      expect(settingLabels()).not.toContain('settings.shizukuRecovery');
      expect(settingLabels()).not.toContain('settings.overlayKeepAlive');
      expect(settingLabels()).not.toContain('settings.foregroundNotification');
      await act(async () => {
        await selector.props.onChange('legacy');
      });
      expect(configService.updateModule).toHaveBeenCalledWith('background', {
        backgroundRuntimeMode: 'legacy',
        backgroundRuntimeModeExplicit: true,
      });
    } finally {
      Platform.OS = original;
    }
  }
);

it('opens independent service and content notification channels without changing sync settings', async () => {
  const previous = Platform.OS;
  Platform.OS = 'android';
  try {
    await render(false, { enableBackgroundTasks: true, backgroundRuntimeMode: 'root' });
    const actions = root.root.findAllByType('setting-action');
    const service = actions.find(
      (item: { props: { label: string } }) =>
        item.props.label === 'settings.backgroundServiceChannel'
    );
    const remote = actions.find(
      (item: { props: { label: string } }) =>
        item.props.label === 'settings.remoteClipboardNotification'
    );
    await act(async () => {
      service.props.onPress();
      remote.props.onPress();
    });
    expect(openClipboardNotificationChannel).toHaveBeenNthCalledWith(
      1,
      false,
      'settings.foregroundNotification'
    );
    expect(openClipboardNotificationChannel).toHaveBeenNthCalledWith(
      2,
      true,
      'settings.remoteClipboardNotification'
    );
    expect(configService.updateModule).not.toHaveBeenCalled();
  } finally {
    Platform.OS = previous;
  }
});
