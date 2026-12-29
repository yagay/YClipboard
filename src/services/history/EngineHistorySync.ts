/**
 * SystemUI 引擎历史 ↔ 应用历史的合并适配层。
 *
 * 应用历史仍是唯一 UI 数据源；当用户选择「SystemUI 引擎」作为历史同步实现时，
 * 引擎在后台同步/记录的历史条目会通过 bridge 拉取并按 profileHash 合并进应用历史；
 * 应用侧的收藏、置顶、删除操作则通过引擎 bridge 回写到引擎历史库。
 * 该适配层只调用现有历史存储方法，不修改 mobile 原有历史业务方法签名。
 */
import AsyncStorage from '@react-native-async-storage/async-storage';
import { historyStorage } from '@/storage';
import { HistorySyncStatus, type HistoryItem } from '@/types/clipboard';
import type { HistoryRecordUpdateDto } from '@/types/history';
import { configService } from '@/services/ConfigService';
import {
  deleteXposedEngineHistoryItem,
  forceXposedEngineHistorySync,
  getXposedEngineHistory,
  isRootMode,
  updateXposedEngineHistoryItem,
} from '@/services/xposedEngine/XposedEngine';
import { recordDiagnostic } from '@/utils/DiagnosticEvents';

const ENGINE_ID_MAP_KEY = '@syncclipboard:engine-history-ids';

/** 引擎 HistoryItem JSON（Kotlin 序列化字段，仅取合并所需）。 */
export interface EngineHistoryRecord {
  id?: string;
  type?: HistoryItem['type'];
  text?: string;
  profileHash?: string;
  hasData?: boolean;
  dataName?: string | null;
  size?: number | null;
  timestamp?: number;
  deviceName?: string | null;
  starred?: boolean;
  pinned?: boolean;
  isDeleted?: boolean;
  syncStatus?: string;
  lastModified?: number;
  lastAccessed?: number;
  from?: string | null;
}

/** 引擎历史同步是否由当前配置接管（与 buildEngineConfig 的判定保持一致）。 */
export async function isEngineHistoryActive(): Promise<boolean> {
  try {
    const config = await configService.getConfig();
    return (
      isRootMode(config) &&
      config.enableSystemUiEngine === true &&
      config.enableBackgroundTasks === true &&
      config.enableHistorySync === true &&
      config.historySyncImplementation === 'engine'
    );
  } catch {
    return false;
  }
}

/** 把引擎历史条目转换为应用历史条目；已删除或缺少 profileHash 的条目返回 null。 */
export function mapEngineHistoryRecord(
  record: EngineHistoryRecord | null | undefined
): HistoryItem | null {
  if (!record || !record.profileHash || record.isDeleted === true) return null;
  if (!record.type) return null;
  const now = Date.now();
  return {
    type: record.type,
    text: record.text ?? '',
    profileHash: record.profileHash,
    hasData: record.hasData === true,
    dataName: record.dataName ?? undefined,
    size: record.size ?? undefined,
    timestamp: record.timestamp ?? now,
    deviceName: record.deviceName ?? undefined,
    starred: record.starred === true,
    pinned: record.pinned === true,
    // 引擎条目已与服务器同步过，导入时不再触发应用侧上传。
    syncStatus: HistorySyncStatus.Synced,
    version: 0,
    lastModified: record.lastModified ?? now,
    lastAccessed: record.lastAccessed ?? now,
    isDeleted: false,
    from: record.from ?? undefined,
  };
}

async function loadEngineIdMap(): Promise<Record<string, string>> {
  try {
    const raw = await AsyncStorage.getItem(ENGINE_ID_MAP_KEY);
    if (!raw) return {};
    const parsed: unknown = JSON.parse(raw);
    return parsed && typeof parsed === 'object' ? (parsed as Record<string, string>) : {};
  } catch {
    return {};
  }
}

async function saveEngineIdMap(map: Record<string, string>): Promise<void> {
  try {
    await AsyncStorage.setItem(ENGINE_ID_MAP_KEY, JSON.stringify(map));
  } catch {
    // 映射表写入失败不影响历史合并。
  }
}

let syncing = false;

/**
 * 拉取 SystemUI 引擎历史并合并进应用历史（按 profileHash 去重）。
 * 已存在的条目只同步收藏/置顶标记；新条目导入元数据，附件由应用按需从服务器下载。
 */
export async function syncEngineHistoryToApp(): Promise<number> {
  if (syncing) return 0;
  syncing = true;
  try {
    const raw = await getXposedEngineHistory();
    if (!raw || raw === '[]') return 0;
    let records: EngineHistoryRecord[];
    try {
      const parsed: unknown = JSON.parse(raw);
      records = Array.isArray(parsed) ? (parsed as EngineHistoryRecord[]) : [];
    } catch {
      return 0;
    }
    if (records.length === 0) return 0;

    const idMap = await loadEngineIdMap();
    let imported = 0;
    for (const record of records) {
      const item = mapEngineHistoryRecord(record);
      if (!item) continue;
      if (record.id) {
        idMap[item.profileHash] = record.id;
      }
      try {
        const existing = await historyStorage.getItem(item.profileHash);
        if (existing) {
          if (existing.starred !== item.starred || existing.pinned !== item.pinned) {
            await historyStorage.updateItem(item.profileHash, {
              starred: item.starred,
              pinned: item.pinned,
            });
          }
          continue;
        }
        await historyStorage.addItem(item);
        imported++;
      } catch {
        // 单条导入失败不阻断其它历史合并。
      }
    }
    await saveEngineIdMap(idMap);
    if (imported > 0) {
      recordDiagnostic('history', 'import', 'ok', { provider: 'lsposed', count: imported });
    }
    return imported;
  } catch {
    recordDiagnostic('history', 'import', 'failed', { provider: 'lsposed' });
    return 0;
  } finally {
    syncing = false;
  }
}

/** 触发引擎历史同步（引擎异步执行，完成后通过事件触发合并）。 */
export async function triggerEngineHistorySync(): Promise<boolean> {
  try {
    const result = await forceXposedEngineHistorySync();
    return result.started;
  } catch {
    return false;
  }
}

/** 应用侧历史变更回写引擎历史库：按映射到的引擎条目 id 执行删除/置顶/收藏。 */
export async function syncEngineRecordUpdate(
  _type: HistoryItem['type'],
  hash: string,
  update: HistoryRecordUpdateDto
): Promise<'synced' | 'notFound' | 'conflict'> {
  const idMap = await loadEngineIdMap();
  const engineId = idMap[hash];
  if (!engineId) {
    // 引擎库没有该条目时无需回写，应用历史已更新。
    return 'synced';
  }
  try {
    if (update.isDelete) {
      const ok = await deleteXposedEngineHistoryItem(engineId);
      return ok ? 'synced' : 'notFound';
    }
    if (typeof update.starred === 'boolean') {
      await updateXposedEngineHistoryItem(engineId, 'toggleStar');
    }
    if (typeof update.pinned === 'boolean') {
      await updateXposedEngineHistoryItem(engineId, 'togglePin');
    }
    return 'synced';
  } catch {
    return 'notFound';
  }
}
