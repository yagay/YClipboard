import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert } from 'react-native';
import { useTranslation } from 'react-i18next';
import { SettingAction, SettingItem, SettingsSection } from '@/components/settings';
import { restartGboard } from '@/services/gboard/GboardSettings';
import { scopeRestartErrorKey } from '@/services/gboard/ScopeRestartError';
import {
  getScopeRestartStatus,
  restartSystemUi,
  unavailableScopeStatus,
} from '@/services/gboard/ScopeRestart';
import {
  getReloadSnapshot,
  reloadScope,
  scopeState,
  unavailableReloadSnapshot,
} from '@/services/gboard/ScopeHotReload';
import type { ReloadScope, ScopeState } from '@/services/gboard/ScopeReloadPolicy';
import type { SettingsModuleProps } from './types';

/** Explicit maintenance controls, separate from clipboard access and synchronization modes. */
export function ScopeRestartSettings({
  showMessage,
  rootMode,
}: SettingsModuleProps & { rootMode: boolean }) {
  const { t } = useTranslation();
  const [status, setStatus] = useState(unavailableScopeStatus);
  const [reloadSnapshot, setReloadSnapshot] = useState(unavailableReloadSnapshot);
  const [busy, setBusy] = useState(false);
  const pending = useRef(false);
  const active = useRef(false);
  const currentRoot = useRef(rootMode);
  currentRoot.current = rootMode;

  const refresh = useCallback(async () => {
    try {
      const [next, reload] = await Promise.all([getScopeRestartStatus(), getReloadSnapshot()]);
      if (active.current) {
        setStatus(next);
        setReloadSnapshot(reload);
      }
    } catch {
      if (active.current) {
        setStatus(unavailableScopeStatus);
        setReloadSnapshot(unavailableReloadSnapshot);
      }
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
                  : `${t(scopeRestartErrorKey(result.status))} (${result.status})`,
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
  const stateLabel = {
    notRunning: 'settings.scopeReloadNotRunning',
    current: 'settings.scopeReloadCurrent',
    unchanged: 'settings.scopeReloadUnchanged',
    changed: 'settings.scopeReloadChanged',
    unknown: 'settings.scopeReloadUnknown',
    reloading: 'settings.scopeReloadInProgress',
    failed: 'settings.scopeReloadFailed',
  } as const satisfies Record<ScopeState, string>;
  const reloadAction = async (scope: ReloadScope) => {
    if (!rootMode || pending.current) return;
    pending.current = true;
    setBusy(true);
    try {
      const result = await reloadScope(scope);
      if (active.current)
        showMessage(
          result.status === 'ok'
            ? t('settings.scopeReloadVerified')
            : `${t('settings.scopeReloadNotVerified')} (${result.status})`,
          result.status === 'ok' ? 'success' : 'error'
        );
    } finally {
      pending.current = false;
      if (active.current) {
        setBusy(false);
        void refresh();
      }
    }
  };
  const canReload = (scope: ReloadScope) =>
    rootMode &&
    reloadSnapshot.connected &&
    !busy &&
    ['changed', 'unknown', 'failed'].includes(scopeState(reloadSnapshot, scope)) &&
    reloadSnapshot.evidence[scope].targets.length > 0;
  return (
    <SettingsSection title={t('settings.scopeRestartSection')}>
      <SettingAction
        label={t('settings.scopeReloadGboard')}
        description={t(stateLabel[scopeState(reloadSnapshot, 'gboard')])}
        buttonText={t('settings.scopeReloadAction')}
        disabled={!canReload('gboard')}
        onPress={() => void reloadAction('gboard')}
      />
      <SettingAction
        label={t('settings.scopeReloadSystemUi')}
        description={t(stateLabel[scopeState(reloadSnapshot, 'systemUi')])}
        buttonText={t('settings.scopeReloadAction')}
        disabled={!canReload('systemUi')}
        onPress={() => void reloadAction('systemUi')}
      />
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
