import type { AppConfig } from '@/types/storage';

export type AppMode = 'nonroot' | 'root';
export type SyncMode = 'app' | 'engine' | 'root';

/** 是否 root 模式；旧配置缺少 appMode 时按 root 兼容（保持原有引擎行为）。 */
export function isRootMode(config: Pick<AppConfig, 'appMode'> | null | undefined): boolean {
  return config?.appMode !== 'nonroot';
}

/** 解析当前后台同步模式；非 root 模式一律应用内实现，root 模式按 syncMode 或旧字段推断。 */
export function resolveSyncMode(
  config:
    | Pick<AppConfig, 'appMode' | 'syncMode' | 'enableSystemUiEngine' | 'useRootNetworkModule'>
    | null
    | undefined
): SyncMode {
  if (!isRootMode(config)) {
    return 'app';
  }
  if (config?.syncMode === 'engine' || config?.syncMode === 'root') {
    return config.syncMode;
  }
  if (config?.enableSystemUiEngine === true) {
    return config.useRootNetworkModule === true ? 'root' : 'engine';
  }
  return 'app';
}

/** 当前是否由 SystemUI 引擎 / Root 联网模块接管后台同步（仅 root 模式且模式不是应用内）。 */
export function isEngineModeActive(
  config:
    | Pick<AppConfig, 'appMode' | 'syncMode' | 'enableSystemUiEngine' | 'useRootNetworkModule'>
    | null
    | undefined
): boolean {
  return (
    config?.enableSystemUiEngine === true && isRootMode(config) && resolveSyncMode(config) !== 'app'
  );
}
