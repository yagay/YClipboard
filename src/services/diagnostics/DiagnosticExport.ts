import { Directory, File, Paths } from 'expo-file-system';
import { randomUUID } from 'expo-crypto';
import { Platform } from 'react-native';
import {
  collectRootModuleLogs,
  flushNativeDiagnostics,
  flushNativeLogs,
  shareLogArchive,
  zipLogFiles,
} from 'native-util';
import { copyFileToDirectory, pickSaveDirectory, shareFile } from '@/utils/fileActions';
import { nativeSleep } from 'native-timer';
import { abortError, throwIfAborted, waitAsync } from '@/utils/async';
import { flushDiagnosticEvents, recordDiagnostic } from '@/utils/DiagnosticEvents';
import { getDiagnosticSnapshot } from './DiagnosticSnapshot';
import { configService } from '@/services/ConfigService';
import { isRootMode } from '@/services/xposedEngine/XposedEngine';

const LOG_DIR = new Directory(Paths.document, 'logs');
const SHARE_GRACE_MS = 5 * 60 * 1000;
const DIAGNOSTIC_FILE_PATTERN =
  /^(diagnostic_(js|native)_\d{4}-\d{2}-\d{2}\.txt|module_root_.+\.txt)$/;

function formatLocalDateTime(date: Date): string {
  const pad = (value: number) => String(value).padStart(2, '0');
  return (
    `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}_` +
    `${pad(date.getHours())}-${pad(date.getMinutes())}-${pad(date.getSeconds())}`
  );
}

function diagnosticLogUris(): string[] {
  if (!LOG_DIR.exists) {
    return [];
  }
  return LOG_DIR.list()
    .filter(
      (entry): entry is File => entry instanceof File && DIAGNOSTIC_FILE_PATTERN.test(entry.name)
    )
    .map((file) => file.uri);
}

function removeArchive(directory: Directory): void {
  try {
    directory.delete();
  } catch {
    // 系统可随时清理缓存，下次启动/导出时重试。
  }
}

function scheduleArchiveCleanup(directory: Directory, delay: number): void {
  void nativeSleep(delay, new AbortController().signal).then(
    () => removeArchive(directory),
    () => setTimeout(() => removeArchive(directory), delay)
  );
}

/** 生成综合诊断 ZIP：状态快照 + 结构化 JS/原生事件 + 通过 root 采集的模块/LSPosed 日志。 */
export async function exportDiagnostics(
  action: 'save' | 'share',
  signal?: AbortSignal,
  onFinalizing?: () => void
): Promise<{ rootLogs: 'ok' | 'unavailable' | 'failed' | 'skipped' }> {
  if (Platform.OS !== 'android' && Platform.OS !== 'ios') {
    throw new Error('Diagnostic export requires Android or iOS');
  }

  flushNativeLogs();
  flushNativeDiagnostics();
  await flushDiagnosticEvents();

  let rootLogs: 'ok' | 'unavailable' | 'failed' | 'skipped' = 'skipped';
  if (Platform.OS === 'android') {
    const config = await Promise.resolve()
      .then(() => configService?.getConfig?.())
      .catch(() => null);
    // 非 root 模式不调用 su 采集模块/LSPosed 日志。
    if (isRootMode(config)) {
      const result = await collectRootModuleLogs().catch(() => ({ status: 'failed' as const }));
      rootLogs =
        result.status === 'ok' ? 'ok' : result.status === 'failed' ? 'failed' : 'unavailable';
      recordDiagnostic('logs', 'collect', result.status === 'ok' ? 'ok' : 'unavailable', {
        provider: 'root',
      });
    }
  }
  // 再刷新一次，确保 root 采集事件与快照之后的事件都落盘。
  flushNativeDiagnostics();
  await flushDiagnosticEvents();

  const snapshot = await getDiagnosticSnapshot();
  const zipName = `diagnostics_${formatLocalDateTime(new Date())}.zip`;
  const androidShare = Platform.OS === 'android' && action === 'share';
  const directory = new Directory(
    Paths.cache,
    androidShare ? 'shared-diagnostics' : 'diagnostic-exports',
    randomUUID()
  );
  const snapshotFile = new File(directory, 'snapshot.json');
  const zip = new File(directory, zipName);
  directory.create({ intermediates: true });
  snapshotFile.write(JSON.stringify(snapshot, null, 2));

  const fileUris = [snapshotFile.uri, ...diagnosticLogUris()];
  let sharedOnAndroid = false;
  try {
    await zipLogFiles(fileUris, zip.uri, signal);
    throwIfAborted(signal);
    if (action === 'save') {
      const destination = await pickSaveDirectory(() => undefined);
      if (!destination) {
        throw abortError();
      }
      throwIfAborted(signal);
      // SAF 可能直接写入目标文件，开始复制后不再允许中途取消。
      onFinalizing?.();
      await copyFileToDirectory(zip.uri, destination, zip.name, true);
    } else if (Platform.OS === 'ios') {
      await shareLogArchive(zip.uri);
    } else {
      sharedOnAndroid = true;
      await waitAsync(shareFile(zip.uri, zip.name), signal);
    }
    recordDiagnostic('logs', 'export', 'ok', { provider: 'root' });
    return { rootLogs };
  } finally {
    if (sharedOnAndroid) {
      try {
        new File(directory, '.shared').create();
      } catch {
        // 缓存可能已被系统回收。
      }
      scheduleArchiveCleanup(directory, SHARE_GRACE_MS);
    } else {
      removeArchive(directory);
    }
  }
}
