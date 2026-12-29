import { isEngineModeActive } from '@/utils/syncMode';
import { buildEngineConfig, resolveSyncMode } from '@/services/xposedEngine/XposedEngine';
import { ConflictResolution } from '@/types/sync';
import type { AppConfig } from '@/types/storage';

function config(overrides: Partial<AppConfig> = {}): AppConfig {
  return {
    servers: [
      {
        type: 'syncclipboard',
        name: 'Home',
        url: 'https://clip.example.com',
        username: 'user',
        password: 'secret',
      },
    ],
    activeServerIndex: 0,
    syncInterval: 5000,
    autoSync: true,
    conflictResolution: ConflictResolution.UseLocal,
    syncLargeFiles: true,
    largeFileThreshold: 10 * 1024 * 1024,
    enableBackgroundTasks: true,
    enableBackgroundDownload: true,
    enableBackgroundUpload: true,
    enableSystemUiEngine: true,
    enableHistorySync: true,
    historySyncImplementation: 'engine',
    autoDownloadMaxSize: 5 * 1024 * 1024,
    remotePollingInterval: 3000,
    maxHistoryItems: 500,
    debugMode: false,
    logLevel: 'info',
    ...overrides,
  } as AppConfig;
}

it('开启 SystemUI 引擎时由引擎接管后台上传、下载与历史同步', () => {
  const result = buildEngineConfig(config());
  expect(result.enableAutoSync).toBe(true);
  expect(result.enableBackgroundUpload).toBe(true);
  expect(result.enableBackgroundDownload).toBe(true);
  expect(result.enableHistorySync).toBe(true);
  expect(result.conflictResolution).toBe('Local');
  expect(result.pollingIntervalSec).toBe(3);
  expect(result.useRootNetworkModule).toBe(false);
  expect(result.servers).toEqual([
    {
      type: 'syncclipboard',
      name: 'Home',
      url: 'https://clip.example.com',
      username: 'user',
      password: 'secret',
      region: null,
      bucketName: null,
      objectPrefix: null,
      forcePathStyle: null,
    },
  ]);
});

it('关闭引擎或后台任务总开关时下发禁用配置，避免引擎继续同步', () => {
  expect(buildEngineConfig(config({ enableSystemUiEngine: false }))).toMatchObject({
    enableAutoSync: false,
    enableBackgroundUpload: false,
    enableBackgroundDownload: false,
    enableHistorySync: false,
  });
  expect(buildEngineConfig(config({ enableBackgroundTasks: false }))).toMatchObject({
    enableAutoSync: false,
    enableBackgroundUpload: false,
    enableBackgroundDownload: false,
    enableHistorySync: false,
  });
});

it('引擎接管后台上传/下载，不受 JS 后台上传下载开关影响', () => {
  const result = buildEngineConfig(
    config({ enableBackgroundUpload: false, enableBackgroundDownload: false })
  );
  expect(result.enableAutoSync).toBe(true);
  expect(result.enableBackgroundUpload).toBe(true);
  expect(result.enableBackgroundDownload).toBe(true);
});

it('映射冲突策略、日志等级与轮询间隔', () => {
  expect(
    buildEngineConfig(
      config({
        conflictResolution: ConflictResolution.UseRemote,
        logLevel: 'debug',
        remotePollingInterval: 6500,
      })
    )
  ).toMatchObject({
    conflictResolution: 'Remote',
    logLevel: 'Debug',
    enableLogging: true,
    remotePollingInterval: 6500,
    pollingIntervalSec: 7,
  });
  expect(buildEngineConfig(config({ conflictResolution: ConflictResolution.Skip }))).toMatchObject({
    conflictResolution: 'Newest',
  });
});

it('映射引擎高级选项：省电策略、自动保存、通知验证码、SignalR、局域网与 Root 联网', () => {
  const result = buildEngineConfig(
    config({
      stopPollingOnBatterySaver: true,
      stopPollingOnScreenOff: true,
      screenOffDisconnectDelaySec: 30,
      disconnectOnMobileData: true,
      autoSaveSyncFile: true,
      enableSmsForwarding: false,
      enableNotificationUpload: true,
      enableVerificationCodeAutoCleanup: true,
      enableSignalRPush: false,
      enableSystemUiLocalNetworkAccess: false,
      useRootNetworkModule: true,
      logBufferSize: 5000,
    })
  );
  expect(result).toMatchObject({
    stopPollingOnBatterySaver: true,
    stopPollingOnScreenOff: true,
    screenOffDisconnectDelaySec: 30,
    disconnectOnMobileData: true,
    enableAutoSave: true,
    enableSmsUpload: false,
    enableNotificationUpload: true,
    enableVerificationCodeAutoCleanup: true,
    enableSignalRPush: false,
    enableSystemUiLocalNetworkAccess: false,
    useRootNetworkModule: true,
    logBufferSize: 5000,
  });
});

it('高级选项缺省时使用安全默认值并限制数值范围', () => {
  const defaults = buildEngineConfig(config());
  expect(defaults).toMatchObject({
    stopPollingOnBatterySaver: false,
    stopPollingOnScreenOff: false,
    screenOffDisconnectDelaySec: 0,
    disconnectOnMobileData: false,
    enableAutoSave: false,
    enableNotificationUpload: false,
    enableVerificationCodeAutoCleanup: false,
    enableSignalRPush: true,
    enableSystemUiLocalNetworkAccess: true,
    useRootNetworkModule: false,
    logBufferSize: 2000,
  });
  const clamped = buildEngineConfig(
    config({ screenOffDisconnectDelaySec: -5, logBufferSize: 999999 })
  );
  expect(clamped.screenOffDisconnectDelaySec).toBe(0);
  expect(clamped.logBufferSize).toBe(20000);
});

it('应用在前台或后台任务关闭时不下发通知验证码上传', () => {
  const base = config({ enableNotificationUpload: true });
  expect(buildEngineConfig(base, true)).toMatchObject({
    enableAutoSync: false,
    enableNotificationUpload: false,
  });
  expect(buildEngineConfig({ ...base, enableBackgroundTasks: false })).toMatchObject({
    enableAutoSync: false,
    enableNotificationUpload: false,
  });
});

it('短信转发与通知验证码上传互斥：开启短信转发时不下发通知验证码上传', () => {
  expect(
    buildEngineConfig(config({ enableSmsForwarding: true, enableNotificationUpload: true }))
  ).toMatchObject({
    enableSmsUpload: true,
    enableNotificationUpload: false,
  });
  expect(
    buildEngineConfig(config({ enableSmsForwarding: false, enableNotificationUpload: true }))
  ).toMatchObject({
    enableSmsUpload: false,
    enableNotificationUpload: true,
  });
});

it('历史同步实现为应用内时不下发引擎历史同步', () => {
  expect(
    buildEngineConfig(config({ historySyncImplementation: 'app', enableHistorySync: true }))
  ).toMatchObject({ enableHistorySync: false });
});

it('引擎未开启时不使用 Root 联网模块', () => {
  expect(
    buildEngineConfig(config({ enableSystemUiEngine: false, useRootNetworkModule: true }))
  ).toMatchObject({
    enableAutoSync: false,
    useRootNetworkModule: false,
  });
});

it('解析后台同步模式：优先显式模式，兼容旧的引擎与 Root 开关字段', () => {
  expect(resolveSyncMode({ syncMode: 'app', enableSystemUiEngine: false } as never)).toBe('app');
  expect(resolveSyncMode({ syncMode: 'engine', enableSystemUiEngine: true } as never)).toBe(
    'engine'
  );
  expect(resolveSyncMode({ syncMode: 'root', enableSystemUiEngine: true } as never)).toBe('root');
  expect(
    resolveSyncMode({ enableSystemUiEngine: true, useRootNetworkModule: false } as never)
  ).toBe('engine');
  expect(resolveSyncMode({ enableSystemUiEngine: true, useRootNetworkModule: true } as never)).toBe(
    'root'
  );
  expect(resolveSyncMode({} as never)).toBe('app');
  expect(resolveSyncMode(null)).toBe('app');
});

it('下发配置携带运行模式，非 root 模式标记为 nonroot', () => {
  expect(buildEngineConfig(config())).toMatchObject({ appMode: 'root' });
  expect(buildEngineConfig(config({ appMode: 'nonroot' }))).toMatchObject({ appMode: 'nonroot' });
});

it('非 root 模式一律使用应用内实现，不启用引擎或 Root 联网模块', () => {
  const nonRoot = config({
    appMode: 'nonroot',
    syncMode: 'root',
    enableSystemUiEngine: true,
    useRootNetworkModule: true,
    enableHistorySync: true,
    historySyncImplementation: 'engine',
  });
  expect(resolveSyncMode(nonRoot)).toBe('app');
  expect(buildEngineConfig(nonRoot)).toMatchObject({
    enableAutoSync: false,
    enableBackgroundUpload: false,
    enableBackgroundDownload: false,
    enableHistorySync: false,
    useRootNetworkModule: false,
  });
});

it('关闭引擎开关后不因保留的模式值继续阻断应用同步', () => {
  expect(isEngineModeActive(config({ syncMode: 'engine', enableSystemUiEngine: false }))).toBe(
    false
  );
  expect(isEngineModeActive(config({ syncMode: 'engine', enableSystemUiEngine: true }))).toBe(true);
});
