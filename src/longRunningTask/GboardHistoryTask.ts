import { LongRunningTask } from './LongRunningTask';
import { clearTimer, setTimer } from 'native-timer';
import { historyStorage } from '@/storage/HistoryStorage';
import { historyService } from '@/services/history/HistoryService';
import { localClipboard } from '@/services/clipboard/LocalClipboard';
import { calculateTextHash } from '@/utils/hash';
import { exchangeGboardHistory, getGboardStatus } from '@/services/gboard/GboardSettings';
import { importGboardTexts } from '@/services/gboard/importHistory';

/**
 * Gboard 历史交换任务：应用运行期间每 20 秒与 Gboard 主进程同步一次内存快照。
 * 仅在用户启用历史合并或自动导入且模块已连接、已授权作用域、Gboard 已注入时工作。
 */
class GboardHistoryTask extends LongRunningTask {
  readonly name = 'gboardHistory';
  private timer?: string;
  private busy = false;

  async start() {
    if (this.timer) return;
    this.timer = setTimer(() => void this.sync(), 20_000, 'gboardHistory');
    void this.sync();
  }

  async stop() {
    if (this.timer) clearTimer(this.timer);
    this.timer = undefined;
  }

  isRunning() {
    return !!this.timer;
  }

  async onForeground() {
    void this.sync();
  }

  async sync() {
    if (this.busy) return;
    this.busy = true;
    try {
      const status = await getGboardStatus();
      if (
        !status.enabled ||
        !status.connected ||
        !status.scoped ||
        !status.running ||
        (!status.mergeHistory && !status.autoImport)
      ) {
        return;
      }
      const entries = status.mergeHistory
        ? (await historyStorage.getAllItems())
            .filter(
              (item) =>
                item.type === 'Text' &&
                !item.hasData &&
                !item.isDeleted &&
                item.text.trim() &&
                item.text.length <= 4000
            )
            .map((item) => ({
              text: item.text,
              timestamp: Math.max(item.timestamp, item.lastAccessed ?? item.timestamp),
              starred: item.starred,
              pinned: !!item.starred,
            }))
            .filter((item) => Number.isFinite(item.timestamp) && item.timestamp > 0)
            .sort((a, b) => Number(b.starred) - Number(a.starred) || b.timestamp - a.timestamp)
            .slice(0, 30)
            .sort((a, b) => b.timestamp - a.timestamp)
        : [];
      const reply = await exchangeGboardHistory(entries);
      if (reply?.status !== 'ok' || !status.autoImport || !reply.items?.length) {
        return;
      }
      const latest = await getGboardStatus();
      if (!latest.enabled || !latest.autoImport || !latest.connected || !latest.scoped) {
        return;
      }
      await importGboardTexts(reply.items, {
        hash: calculateTextHash,
        exists: async (hash) =>
          !!(
            (await historyStorage.getItemByLocalHash(hash)) ?? (await historyService.getItem(hash))
          ),
        add: async (text) => {
          await historyService.addLocalContent(await localClipboard.getTextContentFromString(text));
        },
      });
      // 文本导入完成后再应用 Gboard 原生置顶状态。
      // 只自动加星，不自动取消：某次未观察到置顶不等于用户已取消置顶。
      for (const text of reply.pinnedItems ?? []) {
        const hash = await calculateTextHash(text);
        const item =
          (await historyStorage.getItemByLocalHash(hash)) ?? (await historyService.getItem(hash));
        if (item && !item.isDeleted && !item.starred) {
          await historyStorage.toggleStar(item.profileHash);
        }
      }
    } catch (error) {
      console.warn('[GboardHistoryTask] History exchange failed:', error);
    } finally {
      this.busy = false;
    }
  }
}

export const gboardHistoryTask = new GboardHistoryTask();
