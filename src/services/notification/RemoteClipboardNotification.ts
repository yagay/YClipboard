import { Platform } from 'react-native';
import * as native from 'native-util';
import i18n from '@/i18n';
import { recordDiagnostic } from '@/utils/DiagnosticEvents';

/**
 * 远端文字通知：只显示最新一条远端纯文本，锁屏隐藏。
 * 用户点击通知中的「复制」且设备已解锁时，才由原生层写入系统剪贴板。
 */
export function showRemoteClipboardNotification(text: string): boolean {
  if (Platform.OS !== 'android' || !text.trim()) {
    return false;
  }
  try {
    const shown =
      native.showRemoteClipboardNotification(
        text,
        i18n.t('settings.remoteClipboardNotificationTitle'),
        i18n.t('settings.remoteClipboardNotification'),
        i18n.t('settings.remoteClipboardNotificationCopy')
      ) === true;
    recordDiagnostic('remote', 'preview', shown ? 'ok' : 'blocked');
    return shown;
  } catch {
    // 通知权限或系统通知服务不可用不应影响历史保存与同步。
    recordDiagnostic('remote', 'preview', 'failed');
    return false;
  }
}

export function cancelRemoteClipboardNotification(): void {
  if (Platform.OS !== 'android') {
    return;
  }
  try {
    native.cancelRemoteClipboardNotification();
  } catch {
    // 原生模块不可用时忽略。
  }
}

/** 消费远端通知「复制」动作产生的回声标记，避免把用户点击复制误判为新的本地复制。 */
export function consumeRemoteNotificationCopy(text: string): boolean {
  if (Platform.OS !== 'android') {
    return false;
  }
  try {
    return native.consumeRemoteNotificationCopy(text) === true;
  } catch {
    return false;
  }
}
