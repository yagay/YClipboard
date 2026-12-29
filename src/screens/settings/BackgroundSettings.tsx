import {
  SettingsSection,
  SettingSwitch,
  SettingDropdown,
  SettingAction,
} from '@/components/settings';
import { configService } from '@/services/ConfigService';
import { useSyncedState } from '@/hooks/useSyncedState';
import { requestServiceRuntime } from '@/services/ServiceRuntime';
import { useSettingsStore } from '@/stores';
import { requestNotificationPermission } from '@/utils/notificationPermission';
import { hasOverlayPermission, requestOverlayPermission } from 'clipboard-overlay';
import React, { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Alert, Linking, Platform } from 'react-native';
import {
  hasShizukuPermission,
  isShizukuAvailable,
  requestShizukuPermission,
} from 'shizuku-clipboard';
import type { SettingsModuleProps } from './types';
import type { AppConfig } from '@/types/storage';
import {
  clipboardModeOptions,
  providerOrder,
  type ClipboardAccessMode,
  type ClipboardFallbackMethod,
} from '@/services/clipboard/ProviderPolicy';
import { independentBackgroundAllowed, runtimePolicy } from '@/services/BackgroundRuntimePolicy';
import { openClipboardNotificationChannel } from 'native-util';
import { closePrivilegedRoot } from '@/services/clipboard/PrivilegedClipboard';

/** 后台任务及 Android 保活和剪贴板访问设置。 */
export const BackgroundSettings = ({ showMessage }: SettingsModuleProps) => {
  const { t } = useTranslation();

  const {
    config,
    setEnableBackgroundDownload,
    setEnableBackgroundUpload,
    setEnableBackgroundTasks,
    isTempDisabledBackgroundTasks,
    setTempDisabledBackgroundTasks,
  } = useSettingsStore();

  const access = clipboardModeOptions(config);
  const clipboardAccessMode = access.mode;
  const runtime = runtimePolicy(config);
  const accessDescription = [
    t('settings.clipboardAccessModeDesc'),
    t('settings.providerOrder', {
      order: access.order.map((provider) => t(`settings.provider_${provider}`)).join(' → '),
    }),
    ...access.order
      .filter(
        (provider) =>
          provider === 'root' ||
          provider === 'lsposed' ||
          provider === 'shizuku' ||
          provider === 'overlay'
      )
      .map((provider) => t(`settings.accessHint_${provider}`)),
    ...(clipboardAccessMode === 'native' ? [t('settings.accessHint_native')] : []),
  ].join('\n');

  const [localBackgroundDownloadEnabled, setLocalBackgroundDownloadEnabled] = useState(
    config?.enableBackgroundDownload ?? false
  );

  const [localBackgroundUploadEnabled, setLocalBackgroundUploadEnabled] = useState(
    config?.enableBackgroundUpload ?? false
  );

  const [localBackgroundTasksEnabled, setLocalBackgroundTasksEnabled] = useState(
    (config?.enableBackgroundTasks ?? false) && !isTempDisabledBackgroundTasks
  );

  const [localClipboardOverlayEnabled, setLocalClipboardOverlayEnabled] = useState(
    config?.enableClipboardOverlay ?? false
  );

  const [localShizukuClipboardEnabled, setLocalShizukuClipboardEnabled] = useState(
    config?.enableShizukuClipboard ?? false
  );

  const [localOverlayKeepAlive, setLocalOverlayKeepAlive] = useSyncedState(
    config?.enableOverlayKeepAlive ?? false
  );

  const [localShizukuRecovery, setLocalShizukuRecovery] = useSyncedState(
    config?.enableShizukuRecovery ?? false
  );

  const [localTileRecovery, setLocalTileRecovery] = useSyncedState(
    config?.enableTileRecovery ?? false
  );

  const [localForegroundServiceSticky, setLocalForegroundServiceSticky] = useSyncedState(
    config?.enableForegroundServiceSticky ?? true
  );

  const [localForegroundNotification, setLocalForegroundNotification] = useState(
    config?.enableForegroundNotification ?? true
  );

  useEffect(() => {
    setLocalBackgroundDownloadEnabled(config?.enableBackgroundDownload ?? false);
  }, [config?.enableBackgroundDownload]);

  useEffect(() => {
    setLocalBackgroundUploadEnabled(config?.enableBackgroundUpload ?? false);
  }, [config?.enableBackgroundUpload]);

  useEffect(() => {
    setLocalBackgroundTasksEnabled(
      (config?.enableBackgroundTasks ?? false) && !isTempDisabledBackgroundTasks
    );
  }, [config?.enableBackgroundTasks, isTempDisabledBackgroundTasks]);

  useEffect(() => {
    setLocalClipboardOverlayEnabled(config?.enableClipboardOverlay ?? false);
  }, [config?.enableClipboardOverlay]);

  useEffect(() => {
    setLocalShizukuClipboardEnabled(config?.enableShizukuClipboard ?? false);
  }, [config?.enableShizukuClipboard]);

  useEffect(() => {
    setLocalForegroundNotification(config?.enableForegroundNotification ?? true);
  }, [config?.enableForegroundNotification]);

  /** 用户主动恢复必须重新请求 Headless；共享入口负责等待上一轮停止完成。 */
  const enableBackgroundTasks = async () => {
    try {
      await requestServiceRuntime(true);
      await setEnableBackgroundTasks(true);
      setLocalBackgroundTasksEnabled(true);
    } catch (error: unknown) {
      setTempDisabledBackgroundTasks(true);
      setLocalBackgroundTasksEnabled(false);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  // 处理切换后台任务总开关
  const handleToggleBackgroundTasks = async (enabled: boolean) => {
    if (enabled) {
      if (isTempDisabledBackgroundTasks) {
        await enableBackgroundTasks();
        return;
      }
      Alert.alert(
        t('settings.enableBackgroundTasksTitle'),
        t('settings.enableBackgroundTasksMessage'),
        [
          { text: t('common.cancel'), style: 'cancel' },
          { text: t('common.confirmEnable'), onPress: enableBackgroundTasks },
        ]
      );
      return;
    }

    setLocalBackgroundTasksEnabled(false);
    try {
      await setEnableBackgroundTasks(false);
    } catch (error: unknown) {
      setLocalBackgroundTasksEnabled(true);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  // 处理切换后台下载远程
  const handleToggleBackgroundDownload = async (enabled: boolean) => {
    if (enabled) {
      setLocalBackgroundDownloadEnabled(true);
      try {
        await setEnableBackgroundDownload(true);
      } catch (error: unknown) {
        setLocalBackgroundDownloadEnabled(false);
        showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
      }
      return;
    }

    setLocalBackgroundDownloadEnabled(false);
    try {
      await setEnableBackgroundDownload(false);
    } catch (error: unknown) {
      setLocalBackgroundDownloadEnabled(true);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  // 处理切换后台上传本地
  const handleToggleBackgroundUpload = async (enabled: boolean) => {
    if (enabled) {
      Alert.alert(
        t('settings.enableBackgroundUploadTitle'),
        t(
          access.order[0] === 'root' || access.order[0] === 'lsposed'
            ? 'settings.enableBackgroundUploadPrivilegedMessage'
            : 'settings.enableBackgroundUploadMessage'
        ),
        [
          { text: t('common.cancel'), style: 'cancel' },
          {
            text: t('common.confirmEnable'),
            onPress: async () => {
              setLocalBackgroundUploadEnabled(true);
              try {
                await setEnableBackgroundUpload(true);
              } catch (error: unknown) {
                setLocalBackgroundUploadEnabled(false);
                showMessage(
                  error instanceof Error ? error.message : t('common.setFailed'),
                  'error'
                );
              }
            },
          },
        ]
      );
      return;
    }

    setLocalBackgroundUploadEnabled(false);
    try {
      await setEnableBackgroundUpload(false);
    } catch (error: unknown) {
      setLocalBackgroundUploadEnabled(true);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  const handleToggleForegroundServiceSticky = async (enabled: boolean) => {
    setLocalForegroundServiceSticky(enabled);
    try {
      await configService.updateModule('background', { enableForegroundServiceSticky: enabled });
    } catch (error: unknown) {
      setLocalForegroundServiceSticky(!enabled);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  /** 模式选择和原版开关共用授权检查；已保存的模式授权后无需再次选择。 */
  const ensureShizukuReady = (selected = false): boolean => {
    if (Platform.OS !== 'android') return false;
    if (!isShizukuAvailable()) {
      Alert.alert(t('settings.shizukuNotRunningTitle'), t('settings.shizukuNotRunningMessage'), [
        { text: t('common.cancel'), style: 'cancel' },
        {
          text: t('common.learnMore'),
          onPress: () => Linking.openURL('https://shizuku.rikka.app/guide/setup/'),
        },
      ]);
      return false;
    }
    if (!hasShizukuPermission()) {
      if (!requestShizukuPermission()) {
        Alert.alert(
          t('settings.permissionRequestFailed'),
          t('settings.shizukuPermissionRequestFailed')
        );
        return false;
      }
      showMessage(
        t(selected ? 'settings.shizukuGrantSelected' : 'settings.shizukuGrantThenEnable'),
        'info'
      );
      return false;
    }
    return true;
  };

  const handleToggleShizukuRecovery = async (enabled: boolean) => {
    if (enabled && !ensureShizukuReady()) return;
    setLocalShizukuRecovery(enabled);
    try {
      await configService.updateModule('background', { enableShizukuRecovery: enabled });
    } catch (error: unknown) {
      setLocalShizukuRecovery(!enabled);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  const handleToggleTileRecovery = async (enabled: boolean) => {
    setLocalTileRecovery(enabled);
    try {
      await configService.updateModule('background', { enableTileRecovery: enabled });
    } catch (error: unknown) {
      setLocalTileRecovery(!enabled);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  const handleToggleOverlayKeepAlive = async (enabled: boolean) => {
    if (enabled && !hasOverlayPermission()) {
      Alert.alert(t('settings.overlayKeepAlive'), t('settings.overlayKeepAlivePermission'), [
        { text: t('common.cancel'), style: 'cancel' },
        { text: t('common.goToSettings'), onPress: requestOverlayPermission },
      ]);
      return;
    }
    setLocalOverlayKeepAlive(enabled);
    try {
      await configService.updateModule('background', { enableOverlayKeepAlive: enabled });
    } catch (error: unknown) {
      setLocalOverlayKeepAlive(!enabled);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  // 处理切换悬浮窗获取剪贴板
  const handleToggleClipboardOverlay = async (enabled: boolean) => {
    if (enabled && Platform.OS === 'android') {
      Alert.alert(
        t('settings.enableClipboardOverlayTitle'),
        t('settings.enableClipboardOverlayMessage'),
        [
          { text: t('common.cancel'), style: 'cancel' },
          {
            text: t('settings.confirmOk'),
            onPress: async () => {
              if (!hasOverlayPermission()) {
                requestOverlayPermission();
                return;
              }
              setLocalClipboardOverlayEnabled(true);
              try {
                await configService.updateModule('clipboard', { enableClipboardOverlay: true });
              } catch (error: unknown) {
                setLocalClipboardOverlayEnabled(false);
                showMessage(
                  error instanceof Error ? error.message : t('common.setFailed'),
                  'error'
                );
              }
            },
          },
        ]
      );
      return;
    }

    setLocalClipboardOverlayEnabled(enabled);

    try {
      await configService.updateModule('clipboard', { enableClipboardOverlay: enabled });
    } catch (error: unknown) {
      setLocalClipboardOverlayEnabled(!enabled);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  // 处理切换 Shizuku 获取剪贴板
  const handleToggleShizukuClipboard = async (enabled: boolean) => {
    if (enabled && !ensureShizukuReady()) return;

    setLocalShizukuClipboardEnabled(enabled);
    try {
      await configService.updateModule('clipboard', { enableShizukuClipboard: enabled });
    } catch (error: unknown) {
      setLocalShizukuClipboardEnabled(!enabled);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };

  // 处理切换前台服务常驻通知
  const handleToggleForegroundNotification = async (enabled: boolean) => {
    if (!enabled) {
      Alert.alert(
        t('settings.disableForegroundNotifTitle'),
        t('settings.disableForegroundNotifMessage'),
        [
          { text: t('common.cancel'), style: 'cancel' },
          {
            text: t('settings.confirmClose'),
            onPress: async () => {
              setLocalForegroundNotification(false);
              try {
                await configService.updateModule('background', {
                  enableForegroundNotification: false,
                });
              } catch (error: unknown) {
                setLocalForegroundNotification(true);
                showMessage(
                  error instanceof Error ? error.message : t('common.setFailed'),
                  'error'
                );
              }
            },
          },
        ]
      );
      return;
    }

    setLocalForegroundNotification(true);
    try {
      await configService.updateModule('background', { enableForegroundNotification: true });
      await requestNotificationPermission();
    } catch (error: unknown) {
      setLocalForegroundNotification(false);
      showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
    }
  };
  const changeAccess = (mode: ClipboardAccessMode) => {
    const apply = async () => {
      try {
        // Selecting a provider is sufficient; do not overwrite the legacy candidates.
        const saved = await configService.updateModule('clipboard', { clipboardAccessMode: mode });
        if (!providerOrder(saved).includes('root')) {
          closePrivilegedRoot();
        }
        if (mode === 'shizuku') ensureShizukuReady(true);
        if (mode === 'overlay' && !hasOverlayPermission()) requestOverlayPermission();
        const selectedRuntime = runtimePolicy(saved);
        if (
          saved.enableBackgroundTasks &&
          selectedRuntime.mode === 'auto' &&
          !selectedRuntime.legacy
        ) {
          await requestNotificationPermission();
        }
      } catch (error: unknown) {
        showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
      }
    };
    if (mode === 'root' || mode === 'lsposed' || mode === 'overlay') {
      const overlay = mode === 'overlay';
      Alert.alert(
        t(overlay ? 'settings.enableClipboardOverlayTitle' : 'settings.privilegedConsentTitle'),
        t(overlay ? 'settings.enableClipboardOverlayMessage' : 'settings.privilegedConsentMessage'),
        [
          { text: t('common.cancel'), style: 'cancel' },
          { text: t('common.confirmEnable'), onPress: apply },
        ]
      );
      return;
    }
    void apply();
  };
  const changeBackup = (method: ClipboardFallbackMethod) => {
    const apply = async () => {
      try {
        await configService.updateModule('clipboard', { clipboardFallbackMethod: method });
      } catch (error: unknown) {
        showMessage(error instanceof Error ? error.message : t('common.setFailed'), 'error');
      }
    };
    if (method.includes('overlay')) {
      Alert.alert(
        t('settings.enableClipboardOverlayTitle'),
        t('settings.enableClipboardOverlayMessage'),
        [
          { text: t('common.cancel'), style: 'cancel' },
          { text: t('common.confirmEnable'), onPress: apply },
        ]
      );
      return;
    }
    return apply();
  };
  return (
    <>
      <SettingsSection title={t('settings.backgroundTasksSection')}>
        <SettingSwitch
          label={t('settings.backgroundTasksToggle')}
          description={
            isTempDisabledBackgroundTasks ? t('settings.backgroundTasksTempStopped') : undefined
          }
          value={localBackgroundTasksEnabled}
          onChange={handleToggleBackgroundTasks}
        />

        <SettingSwitch
          label={t('settings.backgroundDownload')}
          value={localBackgroundTasksEnabled && localBackgroundDownloadEnabled}
          onChange={handleToggleBackgroundDownload}
          disabled={!localBackgroundTasksEnabled}
        />

        <SettingSwitch
          label={t('settings.backgroundUpload')}
          value={localBackgroundTasksEnabled && localBackgroundUploadEnabled}
          onChange={handleToggleBackgroundUpload}
          disabled={!localBackgroundTasksEnabled}
        />
        {Platform.OS === 'android' && (
          <SettingSwitch
            label={t('settings.independentBackground')}
            description={[
              runtimePolicy(config).scheduledReception
                ? t('settings.independentBackgroundScheduledDesc')
                : t('settings.independentBackgroundDesc'),
              config?.enableIndependentBackground &&
              !runtimePolicy(config).scheduledReception &&
              !independentBackgroundAllowed(config)
                ? t('settings.independentBackgroundInactive')
                : undefined,
            ]
              .filter(Boolean)
              .join('\n')}
            value={config?.enableIndependentBackground === true}
            disabled={!config}
            onChange={async (enabled) => {
              try {
                await configService.updateModule('background', {
                  enableIndependentBackground: enabled,
                });
              } catch (error: unknown) {
                showMessage(
                  error instanceof Error ? error.message : t('common.setFailed'),
                  'error'
                );
              }
            }}
          />
        )}
      </SettingsSection>

      <SettingsSection title={t('settings.clipboardAccessSection')}>
        {Platform.OS === 'android' && (
          <>
            <SettingDropdown<ClipboardAccessMode>
              label={t('settings.clipboardAccessMode')}
              description={accessDescription}
              options={(
                ['legacy', 'auto', 'root', 'lsposed', 'shizuku', 'overlay', 'native'] as const
              ).map((value) => ({
                label: t(`settings.provider_${value}`),
                value,
              }))}
              value={clipboardAccessMode}
              disabled={!config}
              onChange={changeAccess}
            />
            {clipboardAccessMode === 'auto' && (
              <SettingDropdown
                label={t('settings.autoPriority')}
                options={(
                  ['legacy', 'root', 'lsposed', 'root-first', 'lsposed-first'] as const
                ).map((value) => ({
                  value,
                  label: t(`settings.priority_${value}`),
                }))}
                value={config?.clipboardAutoPriority ?? 'legacy'}
                disabled={!config}
                onChange={(value) => {
                  const apply = async () => {
                    try {
                      const saved = await configService.updateModule('clipboard', {
                        clipboardAutoPriority: value,
                      });
                      const selectedRuntime = runtimePolicy(saved);
                      if (
                        saved.enableBackgroundTasks &&
                        selectedRuntime.mode === 'auto' &&
                        !selectedRuntime.legacy
                      ) {
                        await requestNotificationPermission();
                      }
                    } catch (error: unknown) {
                      showMessage(
                        error instanceof Error ? error.message : t('common.setFailed'),
                        'error'
                      );
                    }
                  };
                  if (value === 'legacy') void apply();
                  else
                    Alert.alert(
                      t('settings.privilegedConsentTitle'),
                      t('settings.privilegedConsentMessage'),
                      [
                        { text: t('common.cancel'), style: 'cancel' },
                        { text: t('common.confirmEnable'), onPress: apply },
                      ]
                    );
                }}
              />
            )}
            {access.supportsFiles && (
              <SettingSwitch
                label={t('settings.clipboardFileSync')}
                description={t('settings.clipboardFileSyncDesc')}
                value={config?.enableClipboardFileSync === true}
                disabled={!config}
                onChange={async (enabled) => {
                  try {
                    await configService.updateModule('clipboard', {
                      enableClipboardFileSync: enabled,
                    });
                  } catch (error: unknown) {
                    showMessage(
                      error instanceof Error ? error.message : t('common.setFailed'),
                      'error'
                    );
                  }
                }}
              />
            )}
            {access.canFallback && (
              <SettingSwitch
                label={t('settings.clipboardFallback')}
                description={t('settings.clipboardFallbackDesc')}
                value={config?.clipboardFallback === true}
                disabled={!config}
                onChange={async (enabled) => {
                  try {
                    await configService.updateModule('clipboard', { clipboardFallback: enabled });
                  } catch (error: unknown) {
                    showMessage(
                      error instanceof Error ? error.message : t('common.setFailed'),
                      'error'
                    );
                  }
                }}
              />
            )}
            {access.showBackupSelector && (
              <SettingDropdown<ClipboardFallbackMethod>
                label={t('settings.clipboardFallbackMethod')}
                description={t('settings.clipboardFallbackMethodDesc')}
                options={access.backupOptions.map((value) => ({
                  value,
                  label: t(`settings.backup_${value}`),
                }))}
                value={access.backupMethod}
                disabled={!config}
                onChange={changeBackup}
              />
            )}
          </>
        )}
        {access.showLegacySwitches && (
          <SettingSwitch
            label={t('settings.clipboardOverlay')}
            value={localClipboardOverlayEnabled}
            onChange={handleToggleClipboardOverlay}
            disabled={!config}
          />
        )}
        {access.showLegacySwitches && (
          <SettingSwitch
            label={t('settings.shizukuClipboard')}
            descriptionLink={{
              text: t('settings.shizukuWebsite'),
              onPress: () => Linking.openURL('https://shizuku.rikka.app/'),
            }}
            value={localShizukuClipboardEnabled}
            onChange={handleToggleShizukuClipboard}
            disabled={!config}
          />
        )}
      </SettingsSection>

      <SettingsSection
        title={t('settings.backgroundReliabilitySection')}
        description={t('settings.backgroundReliabilityDesc')}
      >
        {Platform.OS === 'android' && (
          <SettingDropdown<NonNullable<AppConfig['backgroundRuntimeMode']>>
            label={t('settings.runtimeMode')}
            description={
              t('settings.runtimeModeDesc') +
              '\n' +
              t(
                runtime.mode === 'auto' && access.order[0] === 'lsposed'
                  ? 'settings.runtimeHint_lsposed'
                  : `settings.runtimeHint_${runtime.effectiveMode}`
              )
            }
            options={[
              { label: t('settings.runtimeAuto'), value: 'auto' },
              { label: t('settings.provider_legacy'), value: 'legacy' },
              { label: t('settings.runtimeForeground'), value: 'foreground' },
              { label: t('settings.runtimeScheduled'), value: 'scheduled' },
              { label: t('settings.runtimeRoot'), value: 'root' },
              { label: t('settings.provider_shizuku'), value: 'shizuku' },
            ]}
            value={runtime.mode}
            disabled={!config}
            onChange={async (mode) => {
              try {
                const saved = await configService.updateModule('background', {
                  backgroundRuntimeMode: mode,
                  backgroundRuntimeModeExplicit: mode !== 'auto',
                });
                if (mode === 'shizuku') ensureShizukuReady(true);
                if (mode !== 'legacy' && runtimePolicy(saved).foregroundNotification)
                  await requestNotificationPermission();
              } catch (error: unknown) {
                showMessage(
                  error instanceof Error ? error.message : t('common.setFailed'),
                  'error'
                );
              }
            }}
          />
        )}
        {Platform.OS === 'android' && (
          <>
            <SettingAction
              label={t('settings.backgroundServiceChannel')}
              description={t('settings.backgroundServiceChannelDesc')}
              buttonText={t('settings.notificationChannelSettings')}
              buttonStyle="secondary"
              onPress={() => {
                if (
                  !openClipboardNotificationChannel(false, t('settings.foregroundNotification'))
                ) {
                  showMessage(t('common.setFailed'), 'error');
                }
              }}
            />
            <SettingAction
              label={t('settings.remoteClipboardNotification')}
              description={t('settings.remoteClipboardChannelDesc')}
              buttonText={t('settings.notificationChannelSettings')}
              buttonStyle="secondary"
              onPress={() => {
                if (
                  !openClipboardNotificationChannel(true, t('settings.remoteClipboardNotification'))
                ) {
                  showMessage(t('common.setFailed'), 'error');
                }
              }}
            />
          </>
        )}
        {runtime.legacy && (
          <>
            <SettingSwitch
              label={t('settings.foregroundNotification')}
              value={localBackgroundTasksEnabled && localForegroundNotification}
              onChange={handleToggleForegroundNotification}
              disabled={!localBackgroundTasksEnabled}
            />

            <SettingSwitch
              label={t('settings.overlayKeepAlive')}
              value={localBackgroundTasksEnabled && localOverlayKeepAlive}
              onChange={handleToggleOverlayKeepAlive}
              disabled={!localBackgroundTasksEnabled}
            />
          </>
        )}
      </SettingsSection>

      <SettingsSection
        title={t('settings.backgroundRecoverySection')}
        description={t('settings.backgroundRecoveryDesc')}
      >
        {runtime.legacy && (
          <>
            <SettingSwitch
              label={t('settings.foregroundServiceSticky')}
              description={t('settings.foregroundServiceStickyDesc', {
                notification: t('settings.foregroundNotification'),
              })}
              value={
                localBackgroundTasksEnabled &&
                localForegroundNotification &&
                localForegroundServiceSticky
              }
              onChange={handleToggleForegroundServiceSticky}
              disabled={!localBackgroundTasksEnabled || !localForegroundNotification}
            />

            <SettingSwitch
              label={t('settings.shizukuRecovery')}
              value={localBackgroundTasksEnabled && localShizukuRecovery}
              onChange={handleToggleShizukuRecovery}
              disabled={!localBackgroundTasksEnabled}
            />
          </>
        )}
        <SettingSwitch
          label={t('settings.tileRecovery')}
          description={t('settings.tileRecoveryDesc')}
          value={localBackgroundTasksEnabled && localTileRecovery}
          onChange={handleToggleTileRecovery}
          disabled={!localBackgroundTasksEnabled}
        />
      </SettingsSection>
    </>
  );
};
