/**
 * HistoryTracker
 * 监听本地剪贴板变化并写入历史记录，无需服务器配置。
 */

import type { ClipboardContent } from '@/types/clipboard';
import { clipboardMonitor } from '../clipboard/ClipboardMonitor';
import { loadLastTrackedHash, saveLastTrackedHash } from './lastTrackedHashStorage';
import { historyService } from './HistoryService';

export class HistoryTracker {
  private _clipboardCallback: ((content: ClipboardContent) => Promise<void>) | null = null;
  private lastTrackedHash: string | null = null;
  private pending: Promise<void> = Promise.resolve();
  private initialized = false;

  /**
   * 开始追踪本地剪贴板内容变化并添加到历史记录。
   * 无需服务器配置，始终可调用，幂等。
   */
  startTracking(): void {
    if (this._clipboardCallback) return;

    // Drain changes in order, including changes observed during initialization.
    if (!this.initialized) {
      this.initialized = true;
      this.pending = loadLastTrackedHash()
        .then((hash) => {
          this.lastTrackedHash = hash;
        })
        .catch(() => {});
    }

    const callback = (content: ClipboardContent): Promise<void> => {
      const write = this.pending.then(async () => {
        const hash = content.localClipboardHash ?? content.profileHash ?? null;
        if (hash && hash === this.lastTrackedHash) return;

        try {
          try {
            await historyService.addLocalContent(content);
          } catch {
            // A transient failure must not poison the deduplication cursor.
            await historyService.addLocalContent(content);
          }
        } catch {
          console.error('[HistoryTracker] Local history write failed after retry');
          return;
        }

        this.lastTrackedHash = hash;
        await saveLastTrackedHash(content);
      });
      // A storage failure must not leave future clipboard changes blocked.
      this.pending = write.catch(() => {});
      return this.pending;
    };

    this._clipboardCallback = callback;
    clipboardMonitor.addCallback(callback);

    console.log('[HistoryTracker] Local clipboard tracking started');
  }

  /**
   * 停止追踪本地剪贴板内容变化。
   */
  stopTracking(): void {
    if (this._clipboardCallback) {
      clipboardMonitor.removeCallback(this._clipboardCallback);
      this._clipboardCallback = null;
      console.log('[HistoryTracker] Local clipboard tracking stopped');
    }
  }
}

// 单例实例
let historyTrackerInstance: HistoryTracker | null = null;

export function getHistoryTracker(): HistoryTracker {
  if (!historyTrackerInstance) {
    historyTrackerInstance = new HistoryTracker();
  }
  return historyTrackerInstance;
}
