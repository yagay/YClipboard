import { Platform } from 'react-native';
import * as native from 'native-util';
import i18n from '@/i18n';
import { recordDiagnostic } from '@/utils/DiagnosticEvents';

export function showRemoteClipboardNotification(
  text: string,
  serverId?: string,
  hash?: string
): boolean {
  if (Platform.OS !== 'android' || !text.trim()) return false;
  try {
    const nativeShown =
      serverId && hash
        ? native.publishNativeRemotePreview?.(
            serverId,
            hash,
            text,
            i18n.t('settings.remoteClipboardNotificationTitle'),
            i18n.t('settings.remoteClipboardNotification'),
            i18n.t('settings.remoteClipboardNotificationCopy')
          )
        : undefined;
    const shown =
      nativeShown ??
      native.showRemoteClipboardNotification?.(
        text,
        i18n.t('settings.remoteClipboardNotificationTitle'),
        i18n.t('settings.remoteClipboardNotification'),
        i18n.t('settings.remoteClipboardNotificationCopy')
      ) === true;
    recordDiagnostic('remote', 'preview', shown ? 'ok' : 'blocked');
    return shown;
  } catch {
    // Notification permission/availability must never affect history and syncing.
    recordDiagnostic('remote', 'preview', 'failed');
    return false;
  }
}

export function cancelRemoteClipboardNotification(): void {
  if (Platform.OS !== 'android') return;
  try {
    native.cancelRemoteClipboardNotification?.();
  } catch {
    // Native module may not be present in development or on older builds.
  }
}

export function consumeRemoteNotificationCopy(text: string): boolean {
  if (Platform.OS !== 'android') return false;
  try {
    return native.consumeRemoteNotificationCopy?.(text) === true;
  } catch {
    return false;
  }
}
