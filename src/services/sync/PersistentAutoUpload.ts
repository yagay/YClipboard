import AsyncStorage from '@react-native-async-storage/async-storage';
import { AppState } from 'react-native';
import * as native from 'native-util';
import type { ServerConfig } from '@/types/api';
import type { ClipboardContent } from '@/types/clipboard';
import { recordDiagnostic } from '@/utils/DiagnosticEvents';
import { contentToProfileDto, historyItemToContent } from '@/utils/clipboard/convert';
import { calculateFileProfileHash } from '@/utils/hash';
import { isClipboardFileSyncEnabled } from '../clipboard/ProviderPolicy';
import { configService } from '../ConfigService';
import { backgroundRuntimeState } from '../BackgroundRuntimeState';
import { createClientFromConfig } from '../ClientFactory';
import { historyService } from '../history/HistoryService';
import { AutoUploadOutbox, pendingUploadDecision } from './AutoUploadOutbox';
import { noteNativeRemoteDelivery } from './NativeRemoteReception';
import { setJustUploadedHash } from './JustSetHash';
import { nativeUploadScope, serverKey } from './NativeUploadScope';

const STORAGE_KEY = '@yclipboard:auto-upload-outbox:v1';
const outbox = new AutoUploadOutbox({
  get: () => AsyncStorage.getItem(STORAGE_KEY),
  set: (value) => AsyncStorage.setItem(STORAGE_KEY, value),
  clear: () => AsyncStorage.removeItem(STORAGE_KEY),
});
let revision = 0;
let retry: AbortController | null = null;
let nextRetry = 0;
let backoff = 0;
let busy = false;

let nativeTail: Promise<unknown> = Promise.resolve();

function serializeNative<T>(work: () => Promise<T>): Promise<T> {
  const result = nativeTail.then(work);
  nativeTail = result.catch(() => {});
  return result;
}

function clearNativeUpload(): void {
  void serializeNative(async () => native.cancelNativeTextUpload?.()).catch(() =>
    recordDiagnostic('sync', 'upload', 'failed')
  );
}

export function stopPendingRetry(): void {
  retry?.abort();
}

export function cancelPendingUpload(): void {
  revision++;
  busy = false;
  stopPendingRetry();
  clearNativeUpload();
  void outbox.replace(null).catch(() => recordDiagnostic('sync', 'upload', 'failed'));
}

export function beginClipboardUpload(): number {
  busy = true;
  const version = ++revision;
  stopPendingRetry();
  nextRetry = 0;
  backoff = 0;
  clearNativeUpload();
  void outbox.replace(null).catch(() => recordDiagnostic('sync', 'upload', 'failed'));
  return version;
}

export async function rememberClipboardUpload(
  version: number,
  server: ServerConfig,
  content: ClipboardContent,
  baseline: string,
  automatic: boolean
): Promise<void> {
  if (version !== revision) return;
  try {
    const hash = content.profileHash;
    const type = resumableType(content);
    await outbox.replace(
      automatic && type && hash && baseline
        ? {
            id: `${Date.now()}:${version}:${hash}`,
            serverKey: serverKey(server),
            historyHash: hash.toUpperCase(),
            baseline: baseline.toUpperCase(),
            type,
            createdAt: Date.now(),
          }
        : null
    );
  } catch {
    recordDiagnostic('sync', 'upload', 'failed');
  }
}

/** Authorize the initial attempt only for automatic text already recorded by this app. */
export async function offerInitialNativeUpload(
  version: number,
  server: ServerConfig,
  signal: AbortSignal
): Promise<boolean> {
  if (AppState.currentState === 'active' || signal.aborted) return false;
  try {
    return await handoffNativeUpload(version, { server, signal });
  } catch {
    recordDiagnostic('sync', 'upload', 'failed');
    return false;
  }
}

async function handoffNativeUpload(
  version: number,
  initial?: { server: ServerConfig; signal: AbortSignal }
): Promise<boolean> {
  const active = () =>
    version === revision &&
    !backgroundRuntimeState.isTempDisabled() &&
    (!initial || (!initial.signal.aborted && AppState.currentState !== 'active'));
  const entry = await outbox.read();
  if (entry?.type !== 'Text' || !active()) return false;
  return serializeNative(async () => {
    const serverMatches = async () => {
      const config = await configService.getConfig();
      const selected = await configService.getActiveServer();
      return (
        active() &&
        !!selected &&
        nativeUploadScope(config, selected) === entry.serverKey &&
        (!initial || JSON.stringify(initial.server) === JSON.stringify(selected))
      );
    };
    if (!(await serverMatches())) return false;
    const saved = await historyService.getItem(entry.historyHash);
    if (!saved || saved.isDeleted || saved.type !== 'Text' || saved.hasData || !saved.text)
      return false;
    if (!(await serverMatches())) return false;
    const accepted = await native.offerNativeTextUpload?.(
      JSON.stringify({
        id: entry.id,
        scope: entry.serverKey,
        hash: entry.historyHash,
        baseline: entry.baseline,
        createdAt: entry.createdAt,
        text: saved.text,
        initial: initial !== undefined,
      })
    );
    if (!accepted) return false;
    if (version === revision && initial?.signal.aborted) {
      await native.cancelNativeTextUpload?.();
      return false;
    }
    // An interrupted JS acknowledgement must not trigger a duplicate send.
    // A newer revision has its own replacement/cancellation on this same serial queue.
    await outbox.ack(entry.id).catch(() => recordDiagnostic('sync', 'upload', 'failed'));
    return true;
  });
}

export async function finishClipboardUpload(
  version: number,
  uploaded: boolean,
  cancelled = false
): Promise<void> {
  if (version !== revision) return;
  try {
    if (uploaded || cancelled) await outbox.replace(null);
    else await handoffNativeUpload(version);
  } catch {
    recordDiagnostic('sync', 'upload', 'failed');
  } finally {
    if (version === revision) busy = false;
  }
}

function resumableType(content: ClipboardContent) {
  if (content.type === 'Text' && !content.hasData && content.text) return 'Text';
  const name = content.fileName;
  if (
    (content.type === 'Image' || content.type === 'File') &&
    content.hasData &&
    content.fileUri?.startsWith('file://') &&
    name &&
    name.length <= 255 &&
    !/[\\/\u0000-\u001f]/.test(name) &&
    name !== '.' &&
    name !== '..'
  )
    return content.type;
  return undefined;
}

async function allowedConfig() {
  const config = await configService.getConfig();
  if (backgroundRuntimeState.isTempDisabled()) return null;
  const enabled =
    AppState.currentState === 'active'
      ? config.autoSync === true
      : config.backgroundRuntimeMode !== 'scheduled' &&
        config.enableBackgroundTasks === true &&
        config.enableBackgroundUpload === true;
  return enabled ? config : null;
}

/** Retry existing history only; never read the system clipboard from this recovery path. */
export async function retryPendingUpload(networkChanged = false): Promise<void> {
  if (busy || retry || (!networkChanged && Date.now() < nextRetry)) return;
  const controller = new AbortController();
  const { signal } = controller;
  retry = controller;
  const version = revision;
  const active = () => revision === version && !signal.aborted;
  try {
    const config = await allowedConfig();
    if (!config || !active()) return;
    const entry = await outbox.read();
    if (!entry || !active()) return;
    if (await native.ownsNativeTextUpload?.(entry.id)) return;
    if (!active()) return;
    const server = await configService.getActiveServer();
    if (!active()) return;
    if (!server || entry.serverKey !== serverKey(server) || Date.now() - entry.createdAt > 900000) {
      await outbox.ack(entry.id);
      return;
    }
    const saved = await historyService.getItem(entry.historyHash);
    if (!active()) return;
    const content = saved && !saved.isDeleted ? historyItemToContent(saved) : null;
    const type = entry.type ?? 'Text';
    if (
      !content ||
      resumableType(content) !== type ||
      content.profileHash?.toUpperCase() !== entry.historyHash ||
      (type === 'File' && !isClipboardFileSyncEnabled(config))
    ) {
      await outbox.ack(entry.id);
      return;
    }
    const api = createClientFromConfig(server);
    const remote = await api.getClipboard(signal);
    if (!active()) return;
    const outcome = pendingUploadDecision(
      entry,
      serverKey(server),
      Date.now(),
      remote.hash?.toUpperCase() ?? ''
    );
    if (outcome === 'send') {
      const stillAllowed = async () => {
        const latest = await allowedConfig();
        const current = await configService.getActiveServer();
        return latest &&
          current &&
          JSON.stringify(current) === JSON.stringify(server) &&
          (type !== 'File' || isClipboardFileSyncEnabled(latest)) &&
          active()
          ? latest
          : null;
      };
      const profile = await contentToProfileDto(content, { signal });
      if (type !== 'Text') {
        const name = content.fileName!;
        const uri = content.fileUri!;
        const verified = await calculateFileProfileHash(uri, name, signal);
        if (!active()) return;
        if (verified.toUpperCase() !== entry.historyHash) {
          await outbox.ack(entry.id);
          return;
        }
        const latest = await stillAllowed();
        if (!latest) return;
        if (server.type === 'syncclipboard' && latest.enableHistorySync === true) {
          if (!api.stageHistoryContent) return;
          await api.stageHistoryContent(content, profile, { signal });
        } else {
          // WebDAV and legacy servers may address files by name. Never overwrite
          // the file advertised by the profile we are trying to preserve.
          if (remote.hasData && remote.dataName?.toLowerCase() === name.toLowerCase()) {
            await outbox.ack(entry.id);
            return;
          }
          await api.putFile(name, uri, signal);
        }
        if (!active()) return;
        const currentRemote = await api.getClipboard(signal);
        const currentOutcome = pendingUploadDecision(
          entry,
          serverKey(server),
          Date.now(),
          currentRemote.hash?.toUpperCase() ?? ''
        );
        if (!active()) return;
        if (currentOutcome !== 'send') {
          if (currentOutcome === 'settled') {
            await noteNativeRemoteDelivery(entry.historyHash, server.id);
          }
          if (active()) await outbox.ack(entry.id);
          return;
        }
      }
      if (!(await stillAllowed())) return;
      setJustUploadedHash(entry.historyHash);
      await api.putClipboard(profile, signal);
      if (!active()) return;
    }
    if (outcome !== 'discard') await noteNativeRemoteDelivery(entry.historyHash, server.id);
    if (active()) await outbox.ack(entry.id);
    backoff = 0;
    nextRetry = 0;
  } catch {
    if (active()) {
      backoff = backoff ? Math.min(backoff * 2, 120000) : 15000;
      nextRetry = Date.now() + backoff;
      recordDiagnostic('sync', 'upload', 'failed');
    }
  } finally {
    if (retry === controller) retry = null;
  }
}
