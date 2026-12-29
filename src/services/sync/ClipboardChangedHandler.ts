/**
 * ClipboardChangedHandler
 * 处理远程和本地剪贴板变化的业务逻辑
 */

import { AppState, Platform, ToastAndroid } from 'react-native';
import AsyncStorage from '@react-native-async-storage/async-storage';
import { recordDiagnostic } from '@/utils/DiagnosticEvents';
import { ClipboardContent } from '../../types/clipboard';
import type { AppConfig } from '../../types';
import { clipboardSyncState } from './SyncState';
import { configService } from '../ConfigService';
import { remoteClipboardMonitor } from './RemoteClipboardMonitor';
import { uploadLocalClipboard, downloadRemoteClipboard } from './ClipboardSyncActions';
import {
  getJustUploadedHash,
  clearJustUploadedHash,
  getJustSetLocalHash,
  clearJustSetLocalHash,
} from './JustSetHash';
import { updateForegroundNotification } from '../notification/ForegroundNotification';
import {
  showRemoteClipboardNotification,
  consumeRemoteNotificationCopy,
} from '../notification/RemoteClipboardNotification';
import { historyService } from '../history/HistoryService';
import { isClipboardFileSyncEnabled } from '../clipboard/ProviderPolicy';
import { localClipboard } from '../clipboard/LocalClipboard';
import { calculateTextHash } from '../../utils/hash';
import i18n from '@/i18n';
import { logStartupPoint, getStartupElapsedMs } from '../StartupTiming';

const STARTUP_BASELINE_WINDOW_MS = 2_000;

/** 判断下一次剪贴板内容是否应仅作为应用启动基线。 */
function shouldUseStartupBaseline(
  previousHash: string | null,
  direction: 'local' | 'remote'
): boolean {
  const appUptimeMs = getStartupElapsedMs();
  const useBaseline =
    previousHash === null && appUptimeMs >= 0 && appUptimeMs < STARTUP_BASELINE_WINDOW_MS;
  logStartupPoint(`${direction}.firstBaselineDecision`, {
    decisionUptimeMs: Math.round(appUptimeMs),
    windowMs: STARTUP_BASELINE_WINDOW_MS,
    hadPreviousHash: previousHash !== null,
    useBaseline,
    appState: AppState.currentState,
  });
  return useBaseline;
}

class ClipboardChangedHandler {
  private static instance: ClipboardChangedHandler | null = null;
  private lastRemoteProfileHash: string | null = null;
  private lastLocalProfileHash: string | null = null;
  private remoteGeneration = 0;
  private lastNotificationHash: string | null = null;
  private lastAppliedHash: string | null = null;
  private lastEchoHash: string | null = null;

  private constructor() {}

  static getInstance(): ClipboardChangedHandler {
    if (!ClipboardChangedHandler.instance) {
      ClipboardChangedHandler.instance = new ClipboardChangedHandler();
    }
    return ClipboardChangedHandler.instance;
  }

  resetLastRemoteProfileHash(): void {
    this.remoteGeneration++;
    this.lastRemoteProfileHash = null;
    this.lastNotificationHash = null;
    this.lastAppliedHash = null;
    this.lastEchoHash = null;
  }

  resetLastLocalProfileHash(): void {
    this.lastLocalProfileHash = null;
  }

  resetHashes(): void {
    this.resetLastRemoteProfileHash();
    this.lastLocalProfileHash = null;
  }

  setLastRemoteProfileHash(hash: string): void {
    this.lastRemoteProfileHash = hash;
  }

  setLastLocalProfileHash(hash: string): void {
    this.lastLocalProfileHash = hash;
  }

  async processRemoteClipboardContent(content: ClipboardContent): Promise<void> {
    const generation = this.remoteGeneration;
    const server = await configService.getActiveServer();
    if (generation !== this.remoteGeneration) return;

    if (!content.hasData && content.type === 'Text' && !content.profileHash && content.text) {
      content.profileHash = await calculateTextHash(content.text);
    }

    const currentHash = content.profileHash || content.text;
    if (generation !== this.remoteGeneration) return;
    // Always publish received content, including the echo of our own upload.
    const stateRemote = clipboardSyncState.getState().remoteContent;
    if (currentHash !== (stateRemote?.profileHash || stateRemote?.text)) {
      clipboardSyncState.setRemoteContent(content);
    }

    // 如果匹配刚上传的 hash，跳过处理
    if (currentHash && currentHash === getJustUploadedHash()) {
      console.log('[ClipboardChangedHandler] Ignoring echo of local upload');
      // 清除刚上传 hash（只忽略一次）
      clearJustUploadedHash();
      // 更新 lastRemoteProfileHash，防止后续重复处理
      this.lastRemoteProfileHash = currentHash;
      this.lastEchoHash = currentHash;
      return;
    }
    clearJustUploadedHash();

    const config = await configService.getConfig();
    if (generation !== this.remoteGeneration) return;
    const duplicate = currentHash === this.lastRemoteProfileHash;
    if (duplicate && this.lastEchoHash === currentHash) return;
    if (!duplicate) this.lastEchoHash = null;
    const previousHash = this.lastRemoteProfileHash;
    this.lastRemoteProfileHash = currentHash;
    const isCurrent = () =>
      generation === this.remoteGeneration && this.lastRemoteProfileHash === currentHash;

    // Notification and history must not depend on a privileged clipboard provider.
    // Store only a hash, never the clipboard itself or server credentials.
    const receiptKey = server?.id ? '@yclipboard:remote-notified:' + server.id : null;
    if (
      config?.showRemoteClipboardNotification === true &&
      content.type === 'Text' &&
      !content.hasData &&
      content.text &&
      currentHash
    ) {
      const receipt = await this.readReceipt(receiptKey);
      const latestConfig = await configService.getConfig();
      if (
        isCurrent() &&
        latestConfig?.showRemoteClipboardNotification === true &&
        this.lastNotificationHash !== currentHash &&
        receipt !== currentHash
      ) {
        if (showRemoteClipboardNotification(content.text, server?.id, currentHash)) {
          this.lastNotificationHash = currentHash;
          if (content.profileHash) await this.writeReceipt(receiptKey, content.profileHash);
        }
      } else {
        recordDiagnostic('remote', 'preview', 'skipped');
      }
    }

    // Foreground return may follow a notification permission change. Retry only
    // the undelivered preview, not the already-persisted history or clipboard write.
    if (duplicate) return;

    let historyError: unknown;
    let historyFailed = false;
    let fileUri: string | undefined;
    if (content.profileHash && isCurrent()) {
      try {
        const addedItem = await historyService.addRemoteContent(content);
        fileUri = addedItem.fileUri;
      } catch (error) {
        historyFailed = true;
        historyError = error;
      }
    }

    try {
      if (!isCurrent()) return;
      if (fileUri && !content.fileUri) {
        content = { ...content, fileUri };
      } else if (content.hasData && content.fileName && content.fileSize !== undefined) {
        const downloadedContent = await this.tryAutoDownload(content, config);
        if (!downloadedContent) return;
        content = downloadedContent;
      }

      if (!isCurrent()) return;
      clipboardSyncState.setRemoteContent(content);

      // Cold start is not evidence that a remote profile is old. Only a previous
      // successful application of this server's hash is a valid dedupe marker.
      if (config?.autoApplyRemoteClipboard === true && currentHash) {
        const appliedKey = server?.id ? '@yclipboard:remote-applied:' + server.id : null;
        const applied = await this.readReceipt(appliedKey);
        if (isCurrent() && applied !== currentHash && this.lastAppliedHash !== currentHash) {
          if (await this.tryAutoCopyToClipboard(content)) {
            this.lastAppliedHash = currentHash;
            if (content.profileHash) await this.writeReceipt(appliedKey, content.profileHash);
          }
        }
      }
    } catch (error) {
      if (isCurrent()) this.lastRemoteProfileHash = previousHash;
      throw error;
    } finally {
      if (historyFailed && isCurrent()) {
        this.lastRemoteProfileHash = previousHash;
        throw historyError;
      }
    }
  }

  private async readReceipt(key: string | null): Promise<string | null> {
    if (!key) return null;
    try {
      return await AsyncStorage.getItem(key);
    } catch {
      recordDiagnostic('remote', 'read', 'failed');
      return null;
    }
  }

  private async writeReceipt(key: string | null, hash: string): Promise<void> {
    if (!key) return;
    try {
      await AsyncStorage.setItem(key, hash);
    } catch {
      recordDiagnostic('remote', 'write', 'failed');
    }
  }

  private async tryAutoDownload(
    content: ClipboardContent,
    config: AppConfig
  ): Promise<ClipboardContent | null> {
    const allowed =
      AppState.currentState === 'active'
        ? config?.autoSync === true
        : config?.backgroundRuntimeMode !== 'scheduled' &&
          config?.enableBackgroundTasks === true &&
          config?.enableBackgroundDownload === true;
    if (!allowed) return null;
    const autoDownloadMaxSize = config?.autoDownloadMaxSize ?? 5 * 1024 * 1024;

    if (content.fileSize! > autoDownloadMaxSize) {
      console.log(
        `[ClipboardChangedHandler] File too large (${content.fileSize} > ${autoDownloadMaxSize}), skipping auto-download`
      );
      return null;
    }

    try {
      const result = await downloadRemoteClipboard(content);
      if (!result?.fileUri) return null;
      console.log('[ClipboardChangedHandler] Auto-download completed');
      return result;
    } catch (error) {
      if (error instanceof Error && error.name === 'AbortError') return null;
      recordDiagnostic('remote', 'download', 'failed', { type: content.type });
      // Do not acknowledge the hash when the data transfer failed. The normal
      // server polling/reconnect path will deliver the same profile again.
      throw new Error('Remote clipboard attachment download failed');
    }
  }

  private async tryAutoCopyToClipboard(content: ClipboardContent): Promise<boolean> {
    const activeServer = await configService.getActiveServer();
    if (!activeServer) return false;
    // Re-read the preference after async downloads/server checks so disabling
    // automatic application also protects against already-running downloads.
    const config = await configService.getConfig();
    if (config?.autoApplyRemoteClipboard !== true) return false;
    if (
      content.type !== 'Text' &&
      content.type !== 'Image' &&
      !(content.type === 'File' && isClipboardFileSyncEnabled(config))
    )
      return false;
    if (content.type !== 'Text' && (config.autoCopyTextOnly || !content.fileUri)) return false;

    if (AppState.currentState !== 'active' && config.backgroundRuntimeMode === 'scheduled')
      return false;
    const autoSyncEnabled = config?.autoSync ?? false;
    const bgDownloadEnabled = !!(config?.enableBackgroundTasks && config?.enableBackgroundDownload);
    const isAppActive = AppState.currentState === 'active';
    const shouldAutoCopy = autoSyncEnabled || (!isAppActive && bgDownloadEnabled);

    if (!shouldAutoCopy) return false;

    const remoteHash = content.profileHash || content.text;
    const localMatchesRemote = remoteHash === this.lastLocalProfileHash;

    if (localMatchesRemote) return true;
    if (remoteHash !== this.lastRemoteProfileHash) {
      return false;
    }

    if (!content.text && !content.fileUri) {
      console.log('[ClipboardChangedHandler] No content available for auto-copy');
      return false;
    }

    try {
      await this.copyToLocalClipboard(content);
      if (Platform.OS === 'android') {
        const preview = this.getContentPreview(content);
        try {
          updateForegroundNotification(false, preview);
        } catch {
          // The foreground service notification is optional; copying already succeeded.
        }
        if (config?.syncToastEnabled !== false) {
          ToastAndroid.show(i18n.t('common.downloaded', { preview }), ToastAndroid.SHORT);
        }
      }
      recordDiagnostic('remote', 'copy', 'ok', { type: content.type });
      return true;
    } catch (error) {
      recordDiagnostic('remote', 'copy', 'failed', { type: content.type });
      throw error;
    }
  }

  private getContentPreview(content: ClipboardContent): string {
    if (content.type === 'Text' && content.text) {
      return content.text.trim().replace(/\s+/g, ' ').slice(0, 30);
    }
    return content.fileName || content.type;
  }

  private async copyToLocalClipboard(content: ClipboardContent): Promise<void> {
    await localClipboard.setClipboardContent(content, true);
    this.lastLocalProfileHash = content.profileHash || content.text;
    console.log('[ClipboardChangedHandler] Copied to local clipboard');
  }

  async handleAutoUpload(content: ClipboardContent): Promise<void> {
    if (content.type === 'Text' && content.text && consumeRemoteNotificationCopy(content.text)) {
      this.lastLocalProfileHash = content.profileHash || content.text;
      return;
    }
    const isStartupBaseline = shouldUseStartupBaseline(this.lastLocalProfileHash, 'local');
    const config = await configService.getConfig();

    if (AppState.currentState !== 'active' && config?.backgroundRuntimeMode === 'scheduled') return;
    const autoSync = config?.autoSync ?? false;
    const bgUpload = config?.enableBackgroundTasks && config?.enableBackgroundUpload;
    if (!autoSync && !bgUpload) return;

    const activeServer = await configService.getActiveServer();
    if (!activeServer) return;

    const currentHash = content.profileHash || content.text;

    // 如果匹配刚设置到本地剪贴板的 hash，跳过自动上传
    if (currentHash && currentHash === getJustSetLocalHash()) {
      console.log('[ClipboardChangedHandler] Ignoring local echo of remote content');
      // 清除刚设置 hash（只忽略一次）
      clearJustSetLocalHash();
      // 更新 lastLocalProfileHash，防止后续重复处理
      this.lastLocalProfileHash = currentHash;
      return;
    }
    clearJustSetLocalHash();

    if (currentHash === this.lastLocalProfileHash) return;
    this.lastLocalProfileHash = currentHash;
    if (isStartupBaseline) return;

    try {
      const uploaded = await uploadLocalClipboard(content, true);
      if (uploaded && Platform.OS === 'android') {
        const preview = this.getContentPreview(content);
        updateForegroundNotification(true, preview);
        if (config?.syncToastEnabled !== false) {
          ToastAndroid.show(i18n.t('common.uploaded', { preview }), ToastAndroid.SHORT);
        }
        remoteClipboardMonitor.refresh().catch(() => {});
      }
    } catch (e: unknown) {
      if (!(e instanceof DOMException && e.name === 'AbortError')) {
        console.error('[ClipboardChangedHandler] Auto-upload failed:', e);
      }
    }
  }
}

export function getClipboardChangedHandler(): ClipboardChangedHandler {
  return ClipboardChangedHandler.getInstance();
}
