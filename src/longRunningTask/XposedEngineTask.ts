import { AppState } from 'react-native';
import { LongRunningTask } from './LongRunningTask';
import { configService } from '@/services/ConfigService';
import {
  applyXposedEngineConfig,
  buildEngineConfig,
  isRootMode,
  isXposedEngineAvailable,
  subscribeXposedEngineEvents,
  type XposedEngineEvent,
} from '@/services/xposedEngine/XposedEngine';
import {
  isEngineHistoryActive,
  syncEngineHistoryToApp,
} from '@/services/history/EngineHistorySync';
import { recordDiagnostic, type DiagnosticAction } from '@/utils/DiagnosticEvents';

const INITIAL_RETRY_MS = 2_000;
const MAX_RETRY_MS = 30_000;

/**
 * 把应用配置同步到 SystemUI 后台引擎，并在前后台之间交接同步职责：
 * - 应用在前台：下发禁用配置，由 JS 引擎处理前台同步，避免双引擎重复请求；
 * - 应用退到后台：下发启用配置，由 SystemUI 引擎接管后台上传/下载/历史同步；
 * - 应用进程被回收后，SystemUI 引擎继续使用最后一次下发的配置运行。
 *
 * 配置推送做了合并与失败退避重试：推送期间的新变化不会丢失，失败后按 2s→30s 退避重试。
 */
class XposedEngineTask extends LongRunningTask {
  readonly name = 'xposedEngine';
  private started = false;
  private busy = false;
  private pending = false;
  private foreground = AppState.currentState === 'active';
  private lastSignature: string | null = null;
  private lastRevision = 0;
  private retryTimer: ReturnType<typeof setTimeout> | null = null;
  private retryDelay = INITIAL_RETRY_MS;
  private unsubscribeEvents: (() => void) | null = null;
  private appStateSubscription?: ReturnType<typeof AppState.addEventListener>;

  async start(): Promise<void> {
    if (this.started) return;
    this.started = true;
    this.foreground = AppState.currentState === 'active';
    // 引擎交接直接响应 AppState，避免排在其他后台任务的启动或清理之后。
    this.appStateSubscription = AppState.addEventListener('change', (state) => {
      if (state !== 'active' && state !== 'background') return;
      const foreground = state === 'active';
      if (foreground === this.foreground) return;
      this.foreground = foreground;
      void this.push();
    });
    this.subscribeEvents();
    await this.push();
    void this.syncEngineHistory();
  }

  /** 引擎历史同步实现下，把引擎历史库合并进应用历史（应用历史仍是唯一 UI 数据源）。 */
  private async syncEngineHistory(): Promise<void> {
    try {
      if (!(await isEngineHistoryActive())) return;
      if (!(await isXposedEngineAvailable())) return;
      await syncEngineHistoryToApp();
    } catch {
      // 历史合并失败不影响引擎配置推送
    }
  }

  async stop(): Promise<void> {
    this.started = false;
    this.pending = false;
    this.clearRetry();
    this.appStateSubscription?.remove();
    this.appStateSubscription = undefined;
    this.unsubscribeEvents?.();
    this.unsubscribeEvents = null;
  }

  /** 消费 SystemUI 引擎广播：记录结构化诊断，供状态/历史刷新逻辑订阅同一事件源。 */
  private subscribeEvents(): void {
    if (this.unsubscribeEvents) {
      return;
    }
    this.unsubscribeEvents = subscribeXposedEngineEvents((event) => this.handleEngineEvent(event));
  }

  private handleEngineEvent(event: XposedEngineEvent): void {
    try {
      const type = event.type;
      if (type === 'event_clipboard_changed') {
        recordDiagnostic('engine', 'signal', 'changed', { provider: 'lsposed' });
        void this.syncEngineHistory();
        return;
      }
      if (type === 'event_sync_state_changed') {
        recordDiagnostic('engine', 'refresh', 'changed', { provider: 'lsposed' });
        return;
      }
      if (type === 'event_action_result') {
        const action = event.action ?? '';
        const mapped: DiagnosticAction = action.includes('upload')
          ? 'upload'
          : action.includes('download')
            ? 'download'
            : action.includes('history')
              ? 'fullSync'
              : 'refresh';
        recordDiagnostic('engine', mapped, event.success ? 'ok' : 'failed', {
          provider: 'lsposed',
        });
        return;
      }
      if (type === 'event_history_sync_completed') {
        recordDiagnostic('engine', 'fullSync', event.success ? 'ok' : 'failed', {
          provider: 'lsposed',
          count: typeof event.fetched === 'number' ? event.fetched : undefined,
        });
        void this.syncEngineHistory();
        return;
      }
      if (type === 'event_transfer_progress') {
        recordDiagnostic('engine', 'download', 'started', { provider: 'lsposed' });
      }
    } catch {
      // 事件处理失败不影响引擎配置推送
    }
  }

  isRunning(): boolean {
    return this.started;
  }

  override async onConfigChanged(): Promise<void> {
    await this.push();
  }

  private clearRetry(): void {
    if (this.retryTimer) {
      clearTimeout(this.retryTimer);
      this.retryTimer = null;
    }
  }

  private scheduleRetry(): void {
    if (!this.started || this.retryTimer) {
      return;
    }
    const delay = this.retryDelay;
    this.retryDelay = Math.min(this.retryDelay * 2, MAX_RETRY_MS);
    this.retryTimer = setTimeout(() => {
      this.retryTimer = null;
      void this.push();
    }, delay);
  }

  /** 合并并发推送：忙碌期间的新请求只标记 pending，当前请求结束后补推最新配置。 */
  private async push(): Promise<void> {
    if (!this.started) {
      return;
    }
    if (this.busy) {
      this.pending = true;
      return;
    }
    this.busy = true;
    try {
      do {
        this.pending = false;
        await this.pushOnce();
      } while (this.pending && this.started);
    } finally {
      this.busy = false;
    }
  }

  private async pushOnce(): Promise<void> {
    try {
      const config = await configService.getConfig();
      if (!this.started) return;
      const foreground = this.foreground;
      const engineConfig = buildEngineConfig(config, foreground);
      const signature = JSON.stringify(engineConfig);
      if (signature === this.lastSignature) {
        this.clearRetry();
        this.retryDelay = INITIAL_RETRY_MS;
        return;
      }
      let revision = Math.max(Date.now(), this.lastRevision + 1);
      this.lastRevision = revision;
      let result = await applyXposedEngineConfig(config, revision, foreground);
      if (!result.applied && result.revision > 0 && !result.error) {
        // 引擎已应用过更大的版本号（例如系统时间回拨）：用引擎返回的版本号重试一次。
        revision = Math.max(revision + 1, result.revision + 1);
        this.lastRevision = revision;
        result = await applyXposedEngineConfig(config, revision, foreground);
      }
      if (result.applied) {
        this.lastSignature = signature;
        this.retryDelay = INITIAL_RETRY_MS;
        this.clearRetry();
        recordDiagnostic('engine', 'apply', 'ok', {
          enabled: engineConfig.enableAutoSync === true,
          ready: true,
        });
        console.info(
          `[XposedEngineTask] Config applied, foreground=${foreground}, engineActive=${engineConfig.enableAutoSync === true}`
        );
      } else if (!isRootMode(config) && result.error === 'unavailable') {
        // 非 root 模式且 LSPosed 引导器不可用：无需下发或重试，配置变化时会再次尝试。
        this.lastSignature = signature;
        this.retryDelay = INITIAL_RETRY_MS;
        this.clearRetry();
        recordDiagnostic('engine', 'apply', 'skipped', { enabled: false, ready: false });
      } else {
        recordDiagnostic('engine', 'apply', 'failed', {
          enabled: engineConfig.enableAutoSync === true,
          ready: false,
        });
        console.warn('[XposedEngineTask] Engine config not applied:', result.error ?? 'unknown');
        this.scheduleRetry();
      }
    } catch (error) {
      recordDiagnostic('engine', 'apply', 'failed');
      console.warn('[XposedEngineTask] Failed to push config:', error);
      this.scheduleRetry();
    }
  }
}

export const xposedEngineTask = new XposedEngineTask();
