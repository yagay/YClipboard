import * as native from 'native-util';
import { Platform } from 'react-native';
import i18n from '@/i18n';
import type { AppConfig } from '@/types/storage';
import type { ProfileDto } from '@/types/api';
import { recordDiagnostic } from '@/utils/DiagnosticEvents';
import { profileDtoToContent } from '@/utils/clipboard/convert';
import { historyService } from '../history/HistoryService';
import { configService } from '../ConfigService';
import { drainInboxBatches } from './NativeInboxDrain';
import { nativeUploadScope } from './NativeUploadScope';

/** Persist settings before native service startup. No credentials in logs or JS events. */
export async function configureNativeReception(
  config: AppConfig | null,
  allowed: boolean,
  scheduled = false,
  allowUpload = false
): Promise<void> {
  if (Platform.OS !== 'android') return;
  const server = config?.servers?.[config.activeServerIndex];
  const receiveAllowed =
    allowed &&
    server?.id &&
    (config?.enableBackgroundDownload || config?.showRemoteClipboardNotification);
  const uploadScope = allowUpload && !scheduled ? nativeUploadScope(config, server) : null;
  try {
    const result = await native.configureNativeRemoteReceiver?.(
      (receiveAllowed || uploadScope) && config
        ? JSON.stringify({
            server,
            receiveAllowed: Boolean(receiveAllowed),
            uploadAllowed: uploadScope !== null,
            uploadScope,
            interval: config.remotePollingInterval,
            notify: config.showRemoteClipboardNotification === true,
            scheduled,
            persisted: scheduled && config.enableIndependentBackground === true,
            title: i18n.t('settings.remoteClipboardNotificationTitle'),
            channel: i18n.t('settings.remoteClipboardNotification'),
            copy: i18n.t('settings.remoteClipboardNotificationCopy'),
          })
        : null
    );
    recordDiagnostic('remote', 'settings', result ? 'ok' : 'skipped');
  } catch {
    recordDiagnostic('remote', 'settings', 'failed');
  }
}

interface NativeInboxEntry {
  id: string;
  serverId: string;
  timestamp: number;
  profile: ProfileDto;
}

let draining: Promise<void> | null = null;

/** Native fallback records survive process death. Acknowledge only after durable history insertion. */
export function drainNativeRemoteInbox(): Promise<void> {
  if (draining) return draining;
  draining = (async () => {
    try {
      await drainInboxBatches<NativeInboxEntry>({
        read: async () => JSON.parse((await native.readNativeRemoteInbox?.()) ?? '[]'),
        persist: async (row) => {
          if (
            !row.serverId ||
            row.profile.type !== 'Text' ||
            row.profile.hasData ||
            !row.profile.hash
          ) {
            throw new Error('Invalid native remote inbox entry');
          }
          const content = profileDtoToContent(row.profile);
          content.timestamp = row.timestamp;
          await historyService.addRemoteContent(content);
        },
        ack: async (id) => {
          const acknowledged = (await native.ackNativeRemoteInbox?.(id)) === true;
          if (acknowledged) recordDiagnostic('remote', 'write', 'ok');
          return acknowledged;
        },
      });
    } catch {
      recordDiagnostic('remote', 'write', 'failed');
    }
  })().finally(() => {
    draining = null;
  });
  return draining;
}

/** A completed JS delivery renews the native fallback's lease for the same server. */
export async function noteNativeRemoteDelivery(
  hash: string,
  expectedServerId?: string
): Promise<void> {
  try {
    const server = await configService.getActiveServer();
    if (server?.id && (!expectedServerId || expectedServerId === server.id)) {
      await native.recordNativeRemoteDelivery?.(server.id, hash);
    }
  } catch {
    recordDiagnostic('remote', 'recover', 'failed');
  }
}
