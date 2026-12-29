import { SettingAction, SettingItem, SettingsSection, SettingSwitch } from '@/components/settings';
import { useSyncedState } from '@/hooks/useSyncedState';
import { useTheme } from '@/hooks/useTheme';
import { configService } from '@/services/ConfigService';
import { useSettingsStore } from '@/stores';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Alert, Platform } from 'react-native';
import { ChevronRight } from 'react-native-feather';
import { isXposedModuleActive } from 'xposed-clipboard';
import {
  clearXposedEngineData,
  getLastEngineApplyState,
  getSystemUiLocalNetworkAccessStatus,
  getXposedEngineStatus,
  isXposedEngineAvailable,
  resolveSyncMode,
  subscribeEngineApplyState,
  subscribeXposedEngineEvents,
  triggerXposedEngineSync,
  unavailableEngineStatus,
  type SyncMode,
  type SystemUiLocalNetworkStatus,
  type XposedEngineApplyState,
  type XposedEngineStatus,
} from '@/services/xposedEngine/XposedEngine';
import type { ConfigModuleUpdates } from '@/types/configModules';
import type { SettingsModuleProps } from './types';

/** LSPosed 模块与 Root 联网相关设置（Xposed 剪贴板、后台同步模式、引擎、Root 模块、Gboard 增强入口等）。 */
export const XposedRootSettings = ({
  showMessage,
  onOpenGboard,
}: SettingsModuleProps & { onOpenGboard?: () => void }) => {
  const { t } = useTranslation();
  const { theme } = useTheme();

  const {
    config,
    updateModule,
    setEnableXposedClipboard,
    setSyncMode,
    isTempDisabledBackgroundTasks,
  } = useSettingsStore();

  const backgroundTasksEnabled =
    (config?.enableBackgroundTasks ?? false) && !isTempDisabledBackgroundTasks;
  const syncMode = resolveSyncMode(config);
  const engineActive = backgroundTasksEnabled && syncMode !== 'app';

  const [localXposedClipboardEnabled, setLocalXposedClipboardEnabled] = useState(
    config?.enableXposedClipboard ?? false
  );

  const [engineStatus, setEngineStatus] = useState<XposedEngineStatus>(unavailableEngineStatus);
  const [engineApplyState, setEngineApplyState] =
    useState<XposedEngineApplyState>(getLastEngineApplyState());
  const [localNetworkStatus, setLocalNetworkStatus] = useState<SystemUiLocalNetworkStatus>({
    supported: false,
  });

  useEffect(() => {
    setLocalXposedClipboardEnabled(config?.enableXposedClipboard ?? false);
  }, [config?.enableXposedClipboard]);

  const refreshEngineStatus = async () => {
    setEngineStatus(await getXposedEngineStatus());
    setEngineApplyState(getLastEngineApplyState());
    setLocalNetworkStatus(await getSystemUiLocalNetworkAccessStatus());
  };

  useEffect(() => subscribeEngineApplyState(setEngineApplyState), []);

  useEffect(() => {
    if (!engineActive) {
      setEngineStatus(unavailableEngineStatus);
      return;
    }
    void refreshEngineStatus();
    // 引擎在后台完成同步/历史同步/状态变化时刷新状态与本地网络权限展示。
    return subscribeXposedEngineEvents(() => {
      void refreshEngineStatus();
    });
  }, [engineActive]);

  // 切换 Xposed 读取剪贴板：开启前确认 LSPosed 模块已在系统界面进程生效
  const handleToggleXposedClipboard = async (enabled: boolean) => {
    if (Platform.OS !== 'android') return;
    if (enabled) {
      const active = await isXposedModuleActive();
      if (!active) {
        Alert.alert(t('settings.xposedNotActiveTitle'), t('settings.xposedNotActiveMessage'), [
          { text: t('settings.confirmOk') },
        ]);
        return;
      }
    }

    setLocalXposedClipboardEnabled(enabled);
    try {
      await setEnableXposedClipboard(enabled);
    } catch (error: unknown) {
      setLocalXposedClipboardEnabled(!enabled);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  // 切换后台同步模式（应用内 → SystemUI 引擎 → Root 联网模块）：不同模式使用不同实现并显示对应开关
  const handleCycleSyncMode = async () => {
    if (Platform.OS !== 'android') return;
    const next: SyncMode = syncMode === 'app' ? 'engine' : syncMode === 'engine' ? 'root' : 'app';
    if (next !== 'app') {
      const available = await isXposedEngineAvailable();
      if (!available) {
        Alert.alert(
          t('settings.systemUiEngineUnavailableTitle'),
          t('settings.systemUiEngineUnavailableMessage'),
          [{ text: t('settings.confirmOk') }]
        );
        return;
      }
    }
    try {
      await setSyncMode(next);
      void refreshEngineStatus();
    } catch (error: unknown) {
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  const handleEngineSyncNow = async () => {
    const sent = await triggerXposedEngineSync();
    showMessage(
      sent ? t('settings.systemUiEngineSyncSent') : t('settings.systemUiEngineUnavailableTitle'),
      sent ? 'success' : 'error'
    );
    void refreshEngineStatus();
  };

  const handleClearEngineData = () => {
    Alert.alert(
      t('settings.systemUiEngineClearConfirmTitle'),
      t('settings.systemUiEngineClearConfirmMessage'),
      [
        { text: t('common.cancel'), style: 'cancel' },
        {
          text: t('settings.systemUiEngineClear'),
          onPress: () => {
            void (async () => {
              const cleared = await clearXposedEngineData();
              showMessage(
                cleared
                  ? t('settings.systemUiEngineCleared')
                  : t('settings.systemUiEngineUnavailableTitle'),
                cleared ? 'success' : 'error'
              );
              void refreshEngineStatus();
            })();
          },
        },
      ]
    );
  };

  return (
    <>
      <SettingsSection title={t('settings.xposedRootSection')}>
        <SettingAction
          label={t('settings.syncMode')}
          description={t('settings.syncModeDesc')}
          buttonText={
            syncMode === 'engine'
              ? t('settings.syncModeEngine')
              : syncMode === 'root'
                ? t('settings.syncModeRoot')
                : t('settings.syncModeApp')
          }
          onPress={() => void handleCycleSyncMode()}
        />

        <SettingSwitch
          label={t('settings.xposedClipboard')}
          description={t('settings.xposedClipboardDesc')}
          value={backgroundTasksEnabled && localXposedClipboardEnabled}
          onChange={handleToggleXposedClipboard}
          disabled={!backgroundTasksEnabled}
        />

        {syncMode === 'app' && (
          <SettingItem
            label={t('settings.syncModeApp')}
            description={t('settings.syncModeAppHint')}
          />
        )}

        {engineActive && (
          <SettingAction
            label={t('settings.smsUploadImplementation')}
            description={t('settings.smsUploadImplementationDesc')}
            buttonText={
              (config?.smsUploadImplementation ?? 'app') === 'engine'
                ? t('settings.smsUploadImplementationEngine')
                : t('settings.smsUploadImplementationApp')
            }
            onPress={() => {
              void (async () => {
                const next =
                  (config?.smsUploadImplementation ?? 'app') === 'engine' ? 'app' : 'engine';
                try {
                  await updateModule('clipboard', { smsUploadImplementation: next });
                } catch (error: unknown) {
                  showMessage(
                    error instanceof Error ? error.message : t('common.setFailed'),
                    'error'
                  );
                }
              })();
            }}
          />
        )}

        {engineActive && (
          <>
            <SettingItem
              label={t('settings.systemUiEngineStatus')}
              description={
                !engineStatus.available
                  ? t('settings.systemUiEngineStatusUnavailable')
                  : engineStatus.running
                    ? t('settings.systemUiEngineStatusText', {
                        connection: engineStatus.connected
                          ? t('settings.systemUiEngineConnected')
                          : t('settings.systemUiEngineDisconnected'),
                      })
                    : t('settings.systemUiEngineIdle')
              }
            />
            <SettingItem
              label={t('settings.systemUiEngineApplyState')}
              description={
                engineApplyState.state === 'applied'
                  ? t('settings.systemUiEngineApplyApplied', {
                      revision: engineApplyState.revision,
                    })
                  : engineApplyState.state === 'error'
                    ? engineApplyState.error === 'storage_unavailable'
                      ? t('settings.systemUiEngineApplyStorageError')
                      : t('settings.systemUiEngineApplyError', {
                          error: engineApplyState.error ?? 'unknown',
                        })
                    : engineApplyState.state === 'pending'
                      ? t('settings.systemUiEngineApplyPending')
                      : t('settings.systemUiEngineApplyIdle')
              }
            />
            <SettingItem
              label={t('settings.engineLocalNetworkStatus')}
              description={
                !localNetworkStatus.supported
                  ? t('settings.engineLocalNetworkUnsupported')
                  : localNetworkStatus.verified
                    ? t('settings.engineLocalNetworkVerified')
                    : localNetworkStatus.granted
                      ? t('settings.engineLocalNetworkGranted')
                      : t('settings.engineLocalNetworkNotGranted')
              }
            />
            <SettingAction
              label={t('settings.systemUiEngineSyncNow')}
              buttonText={t('settings.systemUiEngineSyncNow')}
              onPress={() => void handleEngineSyncNow()}
            />
            <SettingAction
              label={t('settings.systemUiEngineClear')}
              buttonText={t('settings.systemUiEngineClear')}
              onPress={handleClearEngineData}
            />
          </>
        )}

        <SettingItem
          label={t('settings.gboardSection')}
          description={t('settings.gboardSectionDesc')}
          pressFeedback="highlight"
          onPress={() => onOpenGboard?.()}
        >
          <ChevronRight color={theme.colors.textSecondary} width={20} height={20} />
        </SettingItem>
      </SettingsSection>

      {engineActive && (
        <SettingsSection title={t('settings.systemUiEngineAdvanced')}>
          <SettingAction
            label={t('settings.historySyncImplementation')}
            description={t('settings.historySyncImplementationDesc')}
            buttonText={
              config?.historySyncImplementation === 'engine'
                ? t('settings.historySyncImplementationEngine')
                : t('settings.historySyncImplementationApp')
            }
            onPress={() => {
              void (async () => {
                const next = config?.historySyncImplementation === 'engine' ? 'app' : 'engine';
                try {
                  await configService.updateModule('history', {
                    historySyncImplementation: next,
                  });
                } catch (error: unknown) {
                  showMessage(
                    error instanceof Error ? error.message : t('common.setFailed'),
                    'error'
                  );
                }
              })();
            }}
          />
          <EngineOptionSwitch
            optionKey="stopPollingOnBatterySaver"
            label={t('settings.engineStopPollingBatterySaver')}
            showMessage={showMessage}
          />
          <EngineOptionSwitch
            optionKey="stopPollingOnScreenOff"
            label={t('settings.engineStopPollingScreenOff')}
            showMessage={showMessage}
          />
          <EngineNumberAction
            optionKey="screenOffDisconnectDelaySec"
            options={[0, 15, 30, 60, 120]}
            label={t('settings.engineScreenOffDisconnectDelay')}
            format={(value) =>
              t('settings.engineScreenOffDisconnectDelayValue', { seconds: value })
            }
            showMessage={showMessage}
          />
          <EngineOptionSwitch
            optionKey="disconnectOnMobileData"
            label={t('settings.engineDisconnectMobileData')}
            showMessage={showMessage}
          />
          <EngineOptionSwitch
            optionKey="enableSignalRPush"
            label={t('settings.engineSignalRPush')}
            showMessage={showMessage}
          />
          <EngineNumberAction
            optionKey="logBufferSize"
            options={[500, 1000, 2000, 5000, 10000]}
            label={t('settings.engineLogBufferSize')}
            format={(value) => t('settings.engineLogBufferSizeValue', { lines: value })}
            showMessage={showMessage}
          />
          <EngineOptionSwitch
            optionKey="enableNotificationUpload"
            label={t('settings.engineNotificationUpload')}
            description={t('settings.engineNotificationUploadDesc')}
            showMessage={showMessage}
            onAfterChange={(enabled) => {
              if (!enabled) return;
              void configService
                .updateModule('clipboard', { enableSmsForwarding: false })
                .catch(() => undefined);
            }}
          />
          <EngineOptionSwitch
            optionKey="enableVerificationCodeAutoCleanup"
            label={t('settings.engineVerificationCodeCleanup')}
            description={t('settings.engineVerificationCodeCleanupDesc')}
            showMessage={showMessage}
          />
          <EngineOptionSwitch
            optionKey="enableSystemUiLocalNetworkAccess"
            label={t('settings.engineLocalNetworkAccess')}
            description={t('settings.engineLocalNetworkAccessDesc')}
            showMessage={showMessage}
            onAfterChange={() => {
              void refreshEngineStatus();
            }}
          />
          {syncMode === 'root' && (
            <SettingItem
              label={t('settings.engineUseRootNetwork')}
              description={t('settings.syncModeRootHint')}
            />
          )}
        </SettingsSection>
      )}
    </>
  );
};

type EngineBoolOptionKey =
  | 'stopPollingOnBatterySaver'
  | 'stopPollingOnScreenOff'
  | 'disconnectOnMobileData'
  | 'enableSignalRPush'
  | 'enableNotificationUpload'
  | 'enableVerificationCodeAutoCleanup'
  | 'enableSystemUiLocalNetworkAccess';

type EngineNumberOptionKey = 'screenOffDisconnectDelaySec' | 'logBufferSize';

const ENGINE_BOOL_DEFAULTS: Partial<Record<EngineBoolOptionKey, boolean>> = {
  enableSignalRPush: true,
  enableSystemUiLocalNetworkAccess: true,
};

interface EngineOptionSwitchProps {
  optionKey: EngineBoolOptionKey;
  label: string;
  description?: string;
  showMessage: SettingsModuleProps['showMessage'];
  onAfterChange?: (enabled: boolean) => void;
}

/** SystemUI 引擎高级布尔开关：本地即时反馈，失败时回滚。 */
const EngineOptionSwitch = ({
  optionKey,
  label,
  description,
  showMessage,
  onAfterChange,
}: EngineOptionSwitchProps) => {
  const { t } = useTranslation();
  const { config } = useSettingsStore();
  const stored = config?.[optionKey];
  const [local, setLocal] = useSyncedState(stored ?? ENGINE_BOOL_DEFAULTS[optionKey] ?? false);

  const handleChange = async (enabled: boolean) => {
    setLocal(enabled);
    try {
      await configService.updateModule('background', {
        [optionKey]: enabled,
      } as ConfigModuleUpdates<'background'>);
      onAfterChange?.(enabled);
    } catch (error: unknown) {
      setLocal(!enabled);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  return (
    <SettingSwitch label={label} description={description} value={local} onChange={handleChange} />
  );
};

interface EngineNumberActionProps {
  optionKey: EngineNumberOptionKey;
  options: number[];
  label: string;
  format: (value: number) => string;
  showMessage: SettingsModuleProps['showMessage'];
}

/** SystemUI 引擎数值选项：点击按钮在预设值之间循环切换。 */
const EngineNumberAction = ({
  optionKey,
  options,
  label,
  format,
  showMessage,
}: EngineNumberActionProps) => {
  const { t } = useTranslation();
  const { config } = useSettingsStore();
  const stored = config?.[optionKey];
  const current = typeof stored === 'number' && stored >= 0 ? stored : options[0];

  const handlePress = async () => {
    const index = options.indexOf(current);
    const next = options[(index + 1) % options.length];
    try {
      await configService.updateModule('background', {
        [optionKey]: next,
      } as ConfigModuleUpdates<'background'>);
    } catch (error: unknown) {
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  return (
    <SettingAction label={label} buttonText={format(current)} onPress={() => void handlePress()} />
  );
};
