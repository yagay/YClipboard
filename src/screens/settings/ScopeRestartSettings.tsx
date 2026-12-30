import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert } from 'react-native';
import { useTranslation } from 'react-i18next';
import { SettingAction, SettingItem, SettingsSection } from '@/components/settings';
import { restartGboard } from '@/services/gboard/GboardSettings';
import {
  getScopeRestartStatus,
  restartSystemUi,
  unavailableScopeStatus,
} from '@/services/gboard/ScopeRestart';
import type { SettingsModuleProps } from './types';

/** Explicit maintenance controls, separate from clipboard access and synchronization modes. */
export function ScopeRestartSettings({
  showMessage,
  rootMode,
}: SettingsModuleProps & { rootMode: boolean }) {
  const { t } = useTranslation();
  const [status, setStatus] = useState(unavailableScopeStatus);
  const [busy, setBusy] = useState(false);
  const pending = useRef(false);
  const active = useRef(false);
  const currentRoot = useRef(rootMode);
  currentRoot.current = rootMode;

  const refresh = useCallback(async () => {
    try {
      const next = await getScopeRestartStatus();
      if (active.current) setStatus(next);
    } catch {
      if (active.current) setStatus(unavailableScopeStatus);
    }
  }, []);
  useEffect(() => {
    active.current = true;
    void refresh();
    return () => {
      active.current = false;
    };
  }, [refresh]);

  const description = (
    scoped: boolean,
    ready: 'settings.gboardRestartDesc' | 'settings.scopeRestartSystemUiDesc'
  ): string =>
    !rootMode
      ? t('settings.scopeRestartRootRequired')
      : !status.connected
        ? t('settings.scopeRestartDisconnected')
        : !scoped
          ? t('settings.scopeRestartNotScoped')
          : t(ready);

  const confirm = (target: 'gboard' | 'systemUi') => {
    const gboard = target === 'gboard';
    const scoped = gboard ? status.gboardScoped : status.systemUiScoped;
    if (!rootMode || !status.connected || !scoped || pending.current) return;
    const title = t(gboard ? 'settings.gboardRestart' : 'settings.scopeRestartSystemUi');
    Alert.alert(
      title,
      t(gboard ? 'settings.gboardRestartConfirm' : 'settings.scopeRestartSystemUiConfirm'),
      [
        { text: t('common.cancel'), style: 'cancel' },
        {
          text: title,
          onPress: async () => {
            if (!active.current || !currentRoot.current || pending.current) return;
            pending.current = true;
            setBusy(true);
            try {
              const result = await (gboard ? restartGboard() : restartSystemUi());
              if (!active.current) return;
              const ok = result.status === 'ok';
              showMessage(
                ok
                  ? t(
                      gboard ? 'settings.gboardRestartSuccess' : 'settings.scopeRestartSystemUiSent'
                    )
                  : `${t('settings.scopeRestartFailed')} (${result.status})`,
                ok ? 'success' : 'error'
              );
            } catch {
              if (active.current) showMessage(t('settings.scopeRestartFailed'), 'error');
            } finally {
              pending.current = false;
              if (active.current) {
                setBusy(false);
                void refresh();
              }
            }
          },
        },
      ]
    );
  };
  return (
    <SettingsSection title={t('settings.scopeRestartSection')}>
      <SettingAction
        label={t('settings.gboardRestart')}
        buttonText={t('settings.gboardRestart')}
        description={description(status.gboardScoped, 'settings.gboardRestartDesc')}
        disabled={!rootMode || !status.connected || !status.gboardScoped || busy}
        onPress={() => confirm('gboard')}
      />
      <SettingAction
        label={t('settings.scopeRestartSystemUi')}
        buttonText={t('settings.scopeRestartSystemUi')}
        description={description(status.systemUiScoped, 'settings.scopeRestartSystemUiDesc')}
        disabled={!rootMode || !status.connected || !status.systemUiScoped || busy}
        onPress={() => confirm('systemUi')}
      />
      <SettingItem
        label={t('settings.scopeRestartFramework')}
        description={t('settings.scopeRestartFrameworkDesc')}
      />
      <SettingAction
        label={t('settings.scopeRestartStatus')}
        buttonText={t('settings.gboardRefresh')}
        disabled={busy}
        onPress={() => void refresh()}
      />
    </SettingsSection>
  );
}
