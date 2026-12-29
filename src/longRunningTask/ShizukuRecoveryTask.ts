import { Platform } from 'react-native';
import { setRecoveryEnabled } from 'shizuku-clipboard';
import {
  setRootRecoveryEnabled,
  setLsposedRecoveryEnabled,
} from '../services/clipboard/PrivilegedClipboard';
import { getStopReason } from 'foreground-service';
import { LongRunningTask } from './LongRunningTask';
import { configService } from '../services/ConfigService';
import { backgroundRuntimeState } from '../services/BackgroundRuntimeState';
import { runtimePolicy } from '../services/BackgroundRuntimePolicy';
import type { AppConfig } from '../types/storage';

/** 守护只恢复用户允许的后台任务；原生注册与上传下载、剪贴板读取方式无关。 */
export class ShizukuRecoveryTask extends LongRunningTask {
  readonly name = 'shizukuRecovery';
  private running = false;
  private config: AppConfig | null = null;
  private revision = 0;
  private unsubscribeConfig: (() => void) | null = null;
  private unsubscribeState: (() => void) | null = null;

  async start(): Promise<void> {
    if (Platform.OS !== 'android' || this.running) return;
    this.running = true;
    const revision = ++this.revision;
    this.unsubscribeConfig = configService.subscribe((config) => {
      this.revision++;
      this.config = config;
      this.apply();
    });
    this.unsubscribeState = backgroundRuntimeState.subscribe(() => this.apply());
    try {
      const config = await configService.getConfig();
      if (this.running && revision === this.revision) {
        this.config = config;
        this.apply();
      }
    } catch (error) {
      await this.stop();
      throw error;
    }
  }

  async stop(): Promise<void> {
    // 初始化可能在任务启动前失败；仅已知的停用配置才能撤销上一进程留下的凭证。
    if (!this.running) {
      const revision = this.revision;
      const config = await configService.getConfig().catch(() => null);
      if (this.running || revision !== this.revision) return;
      if (
        (config && !this.isConfigEnabled(config)) ||
        backgroundRuntimeState.isTempDisabled() ||
        getStopReason()
      ) {
        setRecoveryEnabled(false);
        setRootRecoveryEnabled(false);
        setLsposedRecoveryEnabled(false);
      }
      return;
    }
    const preserveStartupFailure =
      (!this.config || this.isConfigEnabled(this.config)) &&
      !backgroundRuntimeState.isTempDisabled() &&
      !getStopReason();
    this.running = false;
    this.revision++;
    this.config = null;
    this.unsubscribeConfig?.();
    this.unsubscribeState?.();
    this.unsubscribeConfig = null;
    this.unsubscribeState = null;
    setRecoveryEnabled(false, preserveStartupFailure);
    setRootRecoveryEnabled(false, preserveStartupFailure);
    setLsposedRecoveryEnabled(false, preserveStartupFailure);
  }

  isRunning(): boolean {
    return this.running;
  }

  private isConfigEnabled(config: AppConfig): boolean {
    const policy = runtimePolicy(config);
    return (
      config.enableBackgroundTasks &&
      policy.recovery !== null &&
      // The automatic guardian is for actual background sync. Manual/legacy policies
      // retain their existing behavior even with both directions off.
      (policy.mode !== 'auto' ||
        (policy.recovery !== 'root' && policy.recovery !== 'lsposed') ||
        config.enableBackgroundUpload ||
        config.enableBackgroundDownload ||
        config.showRemoteClipboardNotification)
    );
  }

  private apply(): void {
    const config = this.config;
    const enabled =
      this.running &&
      config !== null &&
      this.isConfigEnabled(config) &&
      !backgroundRuntimeState.isTempDisabled() &&
      !getStopReason();
    const recovery = enabled ? runtimePolicy(config).recovery : null;
    // Disable all old owners before granting the one new revocable capability.
    if (recovery !== 'shizuku') setRecoveryEnabled(false);
    if (recovery !== 'root') setRootRecoveryEnabled(false);
    if (recovery !== 'lsposed') setLsposedRecoveryEnabled(false);
    if (recovery === 'shizuku') setRecoveryEnabled(true);
    if (recovery === 'root') setRootRecoveryEnabled(true);
    if (recovery === 'lsposed') setLsposedRecoveryEnabled(true);
  }
}

export const shizukuRecoveryTask = new ShizukuRecoveryTask();
