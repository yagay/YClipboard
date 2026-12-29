import { Platform } from 'react-native';
import * as native from 'native-util';
import i18n from '@/i18n';

export function showRemoteClipboardNotification(text: string): void {
  if (Platform.OS !== 'android' || !text.trim()) return;
  try {
    native.showRemoteClipboardNotification?.(
      text,
      i18n.t('settings.remoteClipboardNotificationTitle'),
      i18n.t('settings.remoteClipboardNotification'),
      i18n.t('settings.remoteClipboardNotificationCopy')
    );
  } catch {
    // Notification permission/availability must never affect history and syncing.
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
