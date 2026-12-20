import {
  SettingsSection,
  SettingAction,
  SettingDropdown,
  SettingItem,
  SettingSwitch,
} from '@/components/settings';
import { useFocusEffect } from '@react-navigation/native';
import React, { useCallback, useRef, useState } from 'react';
import { Alert } from 'react-native';
import { useTranslation } from 'react-i18next';
import {
  getGboardStatus,
  previewGboardHistory,
  probeGboardHooks,
  restartGboard,
  type GboardDiagnostics,
  saveGboardSettings,
  saveHideCommaEmoji,
  saveSpaceSwipe,
  saveSymbolSwipe,
  saveMixedInput,
  unavailableGboardStatus,
  type GboardOptions,
} from '@/services/gboard/GboardSettings';
import { gboardHistoryTask } from '@/longRunningTask/GboardHistoryTask';
import { importGboardTexts } from '@/services/gboard/importHistory';
import { calculateTextHash } from '@/utils/hash';
import { historyService } from '@/services/history/HistoryService';
import { localClipboard } from '@/services/clipboard/LocalClipboard';
import { historyStorage } from '@/storage/HistoryStorage';
import type { SettingsModuleProps } from './types';

const LIMIT_OPTIONS = [10, 25, 50, 100, 200, 500];
const DAY_OPTIONS = [1, 3, 7, 14, 30, 90];

/** Separate settings group, independent from Root/LSPosed clipboard provider selection. */
export const GboardSettings = ({ showMessage }: SettingsModuleProps) => {
  const { t } = useTranslation();
  const [status, setStatus] = useState(unavailableGboardStatus);
  const [diagnostics, setDiagnostics] = useState<GboardDiagnostics>({ status: 'unavailable' });
  const [busy, setBusy] = useState(false);
  const [preview, setPreview] = useState<string[]>([]);
  const [selection, setSelection] = useState<string[]>([]);
  const active = useRef(false);
  const locked = useRef(false);
  const showMessageRef = useRef(showMessage);
  showMessageRef.current = showMessage;

  const perform = useCallback(
    async (operation: () => Promise<void>) => {
      if (locked.current) return;
      locked.current = true;
      setBusy(true);
      try {
        await operation();
      } catch {
        if (active.current) showMessageRef.current(t('settings.gboardOperationFailed'), 'error');
      } finally {
        locked.current = false;
        setBusy(false);
      }
    },
    [t]
  );

  const refresh = useCallback(
    () =>
      perform(async () => {
        const next = await getGboardStatus();
        if (!active.current) return;
        setStatus(next);
        const result = next.running ? await probeGboardHooks() : { status: 'unavailable' };
        if (!active.current) return;
        setDiagnostics(result);
        console.info('[Gboard] Hook diagnostics', result);
        if (!next.enabled || !next.allowImport) {
          setPreview([]);
          setSelection([]);
        }
      }),
    [perform]
  );

  useFocusEffect(
    useCallback(() => {
      active.current = true;
      void refresh();
      return () => {
        active.current = false;
        setPreview([]);
        setSelection([]);
      };
    }, [refresh])
  );

  const save = (changes: Partial<GboardOptions>) => {
    void perform(async () => {
      const next = await saveGboardSettings({ ...status, ...changes });
      if (!active.current) return;
      setStatus(next);
      void gboardHistoryTask.sync();
      if (!next.enabled || !next.allowImport) {
        setPreview([]);
        setSelection([]);
      }
    });
  };

  const saveSwipe = (changes: Partial<GboardOptions>) => {
    void perform(async () => {
      const next = await saveSpaceSwipe({ ...status, ...changes });
      if (!active.current) return;
      setStatus(next);
      setDiagnostics(next.running ? await probeGboardHooks() : { status: 'unavailable' });
    });
  };

  const saveSymbol = (changes: Partial<GboardOptions>) => {
    void perform(async () => {
      const next = await saveSymbolSwipe({ ...status, ...changes });
      if (!active.current) return;
      setStatus(next);
      setDiagnostics(next.running ? await probeGboardHooks() : { status: 'unavailable' });
    });
  };

  const restartKeyboard = () => {
    Alert.alert(
      t('settings.gboardRestart', { defaultValue: '重启 Gboard' }),
      t('settings.gboardRestartConfirm', {
        defaultValue: '键盘会暂时关闭。重新打开键盘后，LSPosed 将重新加载 Hook。不会清除键盘数据。',
      }),
      [
        { text: t('common.cancel'), style: 'cancel' },
        {
          text: t('settings.gboardRestart', { defaultValue: '重启 Gboard' }),
          onPress: () =>
            void perform(async () => {
              const result = await restartGboard();
              if (!active.current) return;
              const ok = result.status === 'ok';
              showMessageRef.current(
                ok
                  ? t('settings.gboardRestartSuccess', {
                      defaultValue: 'Gboard 已停止，重新打开键盘以加载 Hook',
                    })
                  : t('settings.gboardRestartFailed', {
                      defaultValue: '重启失败，请检查 Root 权限和 LSPosed 作用域',
                    }) +
                      ' (' +
                      result.status +
                      ')',
                ok ? 'success' : 'error'
              );
              setStatus(await getGboardStatus());
              setDiagnostics({ status: 'unavailable' });
            }),
        },
      ]
    );
  };

  const showPreview = () =>
    void perform(async () => {
      setPreview([]);
      setSelection([]);
      const result = await previewGboardHistory();
      if (!active.current) return;
      if (result.status === 'ok') {
        setPreview(result.items ?? []);
        if (!result.items?.length) showMessage(t('settings.gboardEmpty'), 'info');
      } else if (result.status === 'openHistory') {
        showMessage(t('settings.gboardOpenHistory'), 'info');
      } else {
        showMessage(t('settings.gboardPreviewFailed'), 'error');
      }
    });

  const commitImport = () => {
    const selected = [...selection];
    Alert.alert(t('settings.gboardImport'), t('settings.gboardImportConfirm'), [
      { text: t('common.cancel'), style: 'cancel' },
      {
        text: t('settings.gboardImport'),
        onPress: () =>
          void perform(async () => {
            const latest = await getGboardStatus();
            if (!active.current || !latest.enabled || !latest.allowImport || !latest.connected)
              return;
            const result = await importGboardTexts(selected, {
              hash: calculateTextHash,
              exists: async (hash) => {
                const existing =
                  (await historyStorage.getItemByLocalHash(hash)) ??
                  (await historyService.getItem(hash));
                // Existing entries (including soft-deleted entries) are not resurrected or touched.
                return existing !== null;
              },
              add: async (text) => {
                await historyService.addLocalContent(
                  await localClipboard.getTextContentFromString(text)
                );
              },
            });
            if (!active.current) return;
            setPreview([]);
            setSelection([]);
            showMessage(t('settings.gboardImportResult', result), 'success');
          }),
      },
    ]);
  };

  const editable = status.connected && status.enabled && !busy;
  return (
    <>
      <SettingsSection title={t('settings.gboardSection')}>
        <SettingAction
          label={t('settings.gboardStatus')}
          description={
            !status.installed
              ? t('settings.gboardNotInstalled')
              : !status.connected
                ? t('settings.gboardDisconnected')
                : !status.scoped
                  ? t('settings.gboardNotScoped')
                  : status.running
                    ? t('settings.gboardRunning', { count: status.running })
                    : t('settings.gboardNotRunning')
          }
          buttonText={t('settings.gboardRefresh')}
          onPress={() => void refresh()}
          loading={busy}
        />
        <SettingAction
          label={t('settings.gboardRestart', { defaultValue: '重启 Gboard' })}
          description={t('settings.gboardRestartDesc', {
            defaultValue: '重新启动键盘进程以加载最新 Hook，不清除数据',
          })}
          buttonText={t('settings.gboardRestart', { defaultValue: '重启 Gboard' })}
          onPress={restartKeyboard}
          disabled={busy || !status.installed || !status.scoped}
          loading={busy}
        />
        <SettingItem
          label={t('settings.gboardHookStatus')}
          description={
            diagnostics.status === 'ok'
              ? t('settings.gboardHookResult', {
                  count: diagnostics.registered ?? 0,
                  query: t(
                    diagnostics.queryMatched
                      ? 'settings.gboardMatched'
                      : 'settings.gboardNotMatched'
                  ),
                  cleanup: t(
                    diagnostics.cleanupMatched
                      ? 'settings.gboardMatched'
                      : 'settings.gboardNotMatched'
                  ),
                })
              : t('settings.gboardHookUnavailable')
          }
        />
        <SettingItem
          label={t('settings.gboardMergeStatus')}
          description={
            diagnostics.status === 'ok'
              ? t('settings.gboardMergeResult', {
                  matched: t(
                    diagnostics.mergeMatched
                      ? 'settings.gboardMatched'
                      : 'settings.gboardNotMatched'
                  ),
                  observed: diagnostics.observed ?? 0,
                  rejected: diagnostics.schemaRejected ?? 0,
                  count: diagnostics.merged ?? 0,
                })
              : t('settings.gboardHookUnavailable')
          }
        />
        <SettingItem
          label={t('settings.gboardNativeStatus')}
          description={
            diagnostics.status === 'ok'
              ? t('settings.gboardNativeResult', {
                  discovered: t(
                    diagnostics.nativeDiscovered
                      ? 'settings.gboardMatched'
                      : 'settings.gboardNotMatched'
                  ),
                  registered: t(
                    diagnostics.nativeRegistered
                      ? 'settings.gboardMatched'
                      : 'settings.gboardNotMatched'
                  ),
                  loads: diagnostics.nativeLoads ?? 0,
                  converted: diagnostics.nativeConverted ?? 0,
                  injected: diagnostics.nativeInjected ?? 0,
                  panel: diagnostics.nativePanelCalls ?? 0,
                  trim: diagnostics.nativeTrimCalls ?? 0,
                  retention: diagnostics.nativeRetentionCalls ?? 0,
                  guarded: diagnostics.nativeGuardedWrites ?? 0,
                  accepted: diagnostics.accepted ?? 0,
                  queries: diagnostics.providerQueries ?? 0,
                })
              : t('settings.gboardHookUnavailable')
          }
        />
        <SettingSwitch
          label={t('settings.gboardEnabled')}
          description={t('settings.gboardEnabledDesc')}
          value={status.enabled}
          disabled={busy || !status.connected || (!status.scoped && !status.enabled)}
          onChange={(enabled) => save({ enabled })}
        />
        <SettingSwitch
          label={t('settings.gboardSpaceSwipe')}
          description={t('settings.gboardSpaceSwipeDesc')}
          value={status.spaceSwipe}
          disabled={busy || !status.connected || (!status.scoped && !status.spaceSwipe)}
          onChange={(spaceSwipe) => saveSwipe({ spaceSwipe })}
        />
        {status.spaceSwipe && (
          <>
            <SettingDropdown
              label={t('settings.gboardSpaceSwipeMode')}
              value={status.spaceSwipeMode}
              options={[
                { label: t('settings.gboardSpaceSwipeDirection'), value: 'direction' },
                { label: t('settings.gboardSpaceSwipeToggle'), value: 'toggle' },
                { label: t('settings.gboardSpaceSwipeReverse'), value: 'reverse' },
              ]}
              disabled={busy || !status.connected}
              onChange={(spaceSwipeMode) => saveSwipe({ spaceSwipeMode })}
            />
            <SettingDropdown
              label={t('settings.gboardSpaceSwipeDistance')}
              value={String(status.spaceSwipeDistance)}
              options={[25, 35, 45, 60, 80, 100].map((value) => ({
                label: `${value} dp`,
                value: String(value),
              }))}
              disabled={busy || !status.connected}
              onChange={(value) => saveSwipe({ spaceSwipeDistance: Number(value) })}
            />
            <SettingDropdown
              label={t('settings.gboardSpaceSwipeDuration')}
              value={String(status.spaceSwipeDuration)}
              options={[120, 150, 180, 220, 250, 300].map((value) => ({
                label: `${value} ms`,
                value: String(value),
              }))}
              disabled={busy || !status.connected}
              onChange={(value) => saveSwipe({ spaceSwipeDuration: Number(value) })}
            />
            <SettingItem
              label={t('settings.gboardSpaceSwipeStatus')}
              description={
                diagnostics.status === 'ok'
                  ? t('settings.gboardSpaceSwipeResult', {
                      registered: diagnostics.spaceSwipeRegistered ?? 0,
                      candidates: diagnostics.spaceSwipeCandidates ?? 0,
                      switched: diagnostics.spaceSwipeSwitched ?? 0,
                      confirmed: diagnostics.spaceSwipeConfirmed ?? 0,
                      native: diagnostics.spaceSwipeNative ?? 0,
                      rejected: diagnostics.spaceSwipeRejected ?? 0,
                      same: diagnostics.spaceSwipeSameLanguage ?? 0,
                      dynamic: diagnostics.spaceSwipeDynamic ? 'DexKit' : '—',
                    })
                  : t('settings.gboardHookUnavailable')
              }
            />
          </>
        )}
        <SettingSwitch
          label={t('settings.gboardMixedInput')}
          description={t('settings.gboardMixedInputDesc')}
          value={status.mixedInput}
          disabled={busy || !status.connected || (!status.scoped && !status.mixedInput)}
          onChange={(enabled) =>
            void perform(async () => {
              const next = await saveMixedInput(enabled);
              if (!active.current) return;
              setStatus(next);
              setDiagnostics(next.running ? await probeGboardHooks() : { status: 'unavailable' });
            })
          }
        />
        {status.mixedInput && (
          <SettingItem
            label={t('settings.gboardMixedInputStatus')}
            description={
              diagnostics.status === 'ok'
                ? t('settings.gboardMixedInputResult', {
                    registered: diagnostics.mixedInputRegistered ?? 0,
                    handled: diagnostics.mixedInputHandled ?? 0,
                    rejected: diagnostics.mixedInputRejected ?? 0,
                    swipe: diagnostics.mixedInputSwipe ?? 0,
                    dynamic: diagnostics.mixedInputDynamic ? 'DexKit' : '—',
                  })
                : t('settings.gboardHookUnavailable')
            }
          />
        )}
        <SettingSwitch
          label={t('settings.gboardSymbolSwipe')}
          description={t('settings.gboardSymbolSwipeDesc')}
          value={status.symbolSwipe}
          disabled={busy || !status.connected || (!status.scoped && !status.symbolSwipe)}
          onChange={(symbolSwipe) => saveSymbol({ symbolSwipe })}
        />
        {status.symbolSwipe && (
          <>
            <SettingDropdown
              label={t('settings.gboardSymbolSwipeDistance')}
              value={String(status.symbolSwipeDistance)}
              options={[15, 25, 35, 45, 60].map((value) => ({
                label: `${value} dp`,
                value: String(value),
              }))}
              disabled={busy || !status.connected}
              onChange={(value) => saveSymbol({ symbolSwipeDistance: Number(value) })}
            />
            <SettingDropdown
              label={t('settings.gboardSymbolSwipeDuration')}
              value={String(status.symbolSwipeDuration)}
              options={[120, 160, 200, 250, 300].map((value) => ({
                label: `${value} ms`,
                value: String(value),
              }))}
              disabled={busy || !status.connected}
              onChange={(value) => saveSymbol({ symbolSwipeDuration: Number(value) })}
            />
            <SettingItem
              label={t('settings.gboardSymbolSwipeStatus')}
              description={
                diagnostics.status === 'ok'
                  ? t('settings.gboardSymbolSwipeResult', {
                      registered: diagnostics.symbolSwipeRegistered ?? 0,
                      candidates: diagnostics.symbolSwipeCandidates ?? 0,
                      bound: diagnostics.symbolSwipeBound ?? 0,
                      dispatched: diagnostics.symbolSwipeDispatched ?? 0,
                      gated: diagnostics.symbolSwipeGated ?? 0,
                      touchregistered: diagnostics.symbolSwipeTouchRegistered ?? 0,
                      touchdown: diagnostics.symbolSwipeTouchDown ?? 0,
                      touchcandidates: diagnostics.symbolSwipeTouchCandidates ?? 0,
                      touchup: diagnostics.symbolSwipeTouchUp ?? 0,
                      direct: diagnostics.symbolSwipeDirect ?? 0,
                      touchrejected: diagnostics.symbolSwipeTouchRejected ?? 0,
                      rejected: diagnostics.symbolSwipeRejected ?? 0,
                      dynamic: diagnostics.symbolSwipeDynamic ? 'DexKit' : '—',
                    })
                  : t('settings.gboardHookUnavailable')
              }
            />
          </>
        )}
        <SettingSwitch
          label={t('settings.gboardHideCommaEmoji')}
          description={t('settings.gboardHideCommaEmojiDesc')}
          value={status.hideCommaEmoji}
          disabled={busy || !status.connected || (!status.scoped && !status.hideCommaEmoji)}
          onChange={(hide) =>
            void perform(async () => {
              const next = await saveHideCommaEmoji(hide);
              if (!active.current) return;
              setStatus(next);
              setDiagnostics(next.running ? await probeGboardHooks() : { status: 'unavailable' });
            })
          }
        />
        {status.hideCommaEmoji && (
          <SettingItem
            label={t('settings.gboardCommaEmojiStatus')}
            description={
              diagnostics.status === 'ok'
                ? t('settings.gboardCommaEmojiResult', {
                    registered: diagnostics.commaEmojiRegistered ?? 0,
                    bound: diagnostics.commaEmojiBoundCalls ?? 0,
                    candidates: diagnostics.commaEmojiCandidates ?? 0,
                    longPress: diagnostics.commaEmojiLongPressCalls ?? 0,
                    filtered: diagnostics.commaEmojiFiltered ?? 0,
                    rejected: diagnostics.commaEmojiRejected ?? 0,
                    dynamic: diagnostics.commaEmojiDynamic ? 'DexKit' : '—',
                  })
                : t('settings.gboardHookUnavailable')
            }
          />
        )}
        {status.enabled && (
          <>
            <SettingSwitch
              label={t('settings.gboardExtend')}
              description={t('settings.gboardExtendDesc')}
              value={status.extendHistory}
              disabled={!editable}
              onChange={(extendHistory) => save({ extendHistory })}
            />
            {status.extendHistory && (
              <>
                <SettingDropdown
                  label={t('settings.gboardLimit')}
                  options={LIMIT_OPTIONS.map((value) => ({
                    label: String(value),
                    value: String(value),
                  }))}
                  value={String(status.limit)}
                  disabled={!editable}
                  onChange={(value) => save({ limit: Number(value) })}
                />
                <SettingDropdown
                  label={t('settings.gboardRetention')}
                  options={DAY_OPTIONS.map((value) => ({
                    label: t('settings.gboardDays', { count: value }),
                    value: String(value),
                  }))}
                  value={String(status.days)}
                  disabled={!editable}
                  onChange={(value) => save({ days: Number(value) })}
                />
              </>
            )}
            <SettingSwitch
              label={t('settings.gboardProtect')}
              description={t('settings.gboardProtectDesc')}
              value={status.protectSensitive}
              disabled={!editable}
              onChange={(protectSensitive) => save({ protectSensitive })}
            />
            <SettingSwitch
              label={t('settings.gboardMerge')}
              description={t('settings.gboardMergeDesc')}
              value={status.mergeHistory}
              disabled={!editable}
              onChange={(mergeHistory) => {
                if (!mergeHistory) save({ mergeHistory });
                else
                  Alert.alert(t('settings.gboardMerge'), t('settings.gboardMergeConsent'), [
                    { text: t('common.cancel'), style: 'cancel' },
                    { text: t('settings.gboardMerge'), onPress: () => save({ mergeHistory }) },
                  ]);
              }}
            />
            <SettingSwitch
              label={t('settings.gboardAutoImport')}
              description={t('settings.gboardAutoImportDesc')}
              value={status.autoImport}
              disabled={!editable}
              onChange={(autoImport) => {
                if (!autoImport) save({ autoImport });
                else
                  Alert.alert(
                    t('settings.gboardAutoImport'),
                    t('settings.gboardAutoImportConsent'),
                    [
                      { text: t('common.cancel'), style: 'cancel' },
                      { text: t('settings.gboardAutoImport'), onPress: () => save({ autoImport }) },
                    ]
                  );
              }}
            />
            <SettingAction
              label={t('settings.gboardSyncNow')}
              buttonText={t('settings.gboardRefresh')}
              onPress={() =>
                void perform(async () => {
                  await gboardHistoryTask.sync();
                  setDiagnostics(await probeGboardHooks());
                })
              }
              disabled={!editable || (!status.mergeHistory && !status.autoImport)}
              loading={busy}
            />
            <SettingSwitch
              label={t('settings.gboardAllowImport')}
              description={t('settings.gboardAllowImportDesc')}
              value={status.allowImport}
              disabled={!editable}
              onChange={(allowImport) => save({ allowImport })}
            />
            {status.allowImport && (
              <SettingAction
                label={t('settings.gboardPreview')}
                buttonText={t('settings.gboardRead')}
                onPress={showPreview}
                disabled={!editable || !status.running}
                loading={busy}
              />
            )}
          </>
        )}
        <SettingItem description={t('settings.gboardPrivacy')} showBorder={false} />
      </SettingsSection>
      {status.enabled && status.allowImport && preview.length > 0 && (
        <SettingsSection title={t('settings.gboardPreview')}>
          {preview.map((text, index) => (
            <SettingSwitch
              key={index}
              label={text}
              value={selection.includes(text)}
              disabled={busy}
              onChange={(checked) =>
                setSelection((current) =>
                  checked ? [...current, text] : current.filter((item) => item !== text)
                )
              }
            />
          ))}
          <SettingAction
            label={t('settings.gboardSelected', { count: selection.length })}
            buttonText={t('settings.gboardImport')}
            disabled={busy || selection.length === 0}
            onPress={commitImport}
          />
        </SettingsSection>
      )}
    </>
  );
};
