import { Directory, File, Paths } from 'expo-file-system';

const components = [
  'provider',
  'clipboard',
  'listener',
  'runtime',
  'task',
  'recovery',
  'sync',
  'remote',
  'history',
  'transfer',
  'network',
  'sms',
  'gboard',
  'overlay',
  'update',
  'settings',
] as const;
const actions = [
  'read',
  'write',
  'image',
  'file',
  'detect',
  'subscribe',
  'poll',
  'start',
  'stop',
  'reconfigure',
  'connect',
  'signal',
  'upload',
  'download',
  'copy',
  'fullSync',
  'incrementalSync',
  'route',
  'settings',
  'probe',
  'preview',
  'import',
  'recover',
  'permission',
  'refresh',
  'restart',
  'initialize',
  'delete',
  'clear',
  'update',
  'export',
  'install',
  'add',
] as const;
const outcomes = [
  'started',
  'ok',
  'failed',
  'unavailable',
  'blocked',
  'skipped',
  'cancelled',
  'fallback',
  'disconnected',
  'connected',
  'changed',
  'stopped',
] as const;
const providers = ['root', 'lsposed', 'shizuku', 'overlay', 'native'] as const;
const types = ['Text', 'Image', 'File', 'Group', 'Unknown'] as const;
const taskNames = [
  'clipboardSync',
  'shizukuRecovery',
  'remoteClipboardMonitor',
  'clipboardMonitor',
  'foregroundService',
  'smsForwarding',
  'historySync',
  'historyTracker',
  'gboardHistory',
  'networkAutoSwitch',
] as const;
const modes = [
  'legacy',
  'auto',
  'root',
  'lsposed',
  'shizuku',
  'overlay',
  'native',
  'foreground',
] as const;
const backendTypes = ['syncclipboard', 'webdav', 's3'] as const;

export type DiagnosticComponent = (typeof components)[number];
export type DiagnosticAction = (typeof actions)[number];
export type DiagnosticOutcome = (typeof outcomes)[number];
export type DiagnosticDetails = {
  provider?: (typeof providers)[number];
  type?: string;
  task?: string;
  mode?: string;
  backend?: string;
  elapsedMs?: number;
  count?: number;
  duplicate?: number;
  skipped?: number;
  httpStatus?: number;
  enabled?: boolean;
  ready?: boolean;
  connected?: boolean;
  scoped?: boolean;
  installed?: boolean;
  queryMatched?: boolean;
  cleanupMatched?: boolean;
  sensitiveMatched?: boolean;
  mergeMatched?: boolean;
  observed?: number;
  schemaRejected?: number;
  merged?: number;
  nativeDiscovered?: boolean;
  hideCommaEmoji?: boolean;
  commaEmojiDiscovered?: boolean;
  commaEmojiRegistered?: number;
  commaEmojiBoundCalls?: number;
  commaEmojiLongPressCalls?: number;
  commaEmojiCandidates?: number;
  commaEmojiCommaSeen?: number;
  commaEmojiEmojiSeen?: number;
  commaEmojiBoundFiltered?: number;
  commaEmojiFiltered?: number;
  commaEmojiRejected?: number;
  commaEmojiDynamic?: boolean;
  spaceSwipe?: boolean;
  spaceSwipeRegistered?: number;
  spaceSwipeDynamic?: boolean;
  spaceSwipeCandidates?: number;
  spaceSwipeSwitched?: number;
  spaceSwipeConfirmed?: number;
  spaceSwipeNative?: number;
  spaceSwipeRejected?: number;
  spaceSwipeSameLanguage?: number;
  mixedInput?: boolean;
  mixedInputRegistered?: number;
  mixedInputDynamic?: boolean;
  mixedInputHandled?: number;
  mixedInputRejected?: number;
  mixedInputSwipe?: number;
  mixedInputSeen?: number;
  mixedInputPassthrough?: number;
  mixedInputUnsupported?: number;
  mixedInputNoEditor?: number;
  mixedInputRuntimeUpdates?: number;
  mixedInputBoundary?: number;
  mixedInputAutoSpace?: number;
  symbolSwipe?: boolean;
  symbolSwipeRegistered?: number;
  symbolSwipeDynamic?: boolean;
  symbolSwipeCandidates?: number;
  symbolSwipeBound?: number;
  symbolSwipeDispatched?: number;
  symbolSwipeRejected?: number;
  symbolSwipeGated?: number;
  symbolSwipeTouchRegistered?: number;
  symbolSwipeTouchDown?: number;
  symbolSwipeTouchCandidates?: number;
  symbolSwipeTouchUp?: number;
  symbolSwipeDirect?: number;
  symbolSwipeTouchRejected?: number;
  nativeRegistered?: boolean;
  nativeLoads?: number;
  nativeConverted?: number;
  nativeInjected?: number;
  nativePanelCalls?: number;
  nativeTrimCalls?: number;
  nativeRetentionCalls?: number;
  nativeGuardedWrites?: number;
  providerQueries?: number;
  accepted?: number;
};

function oneOf(values: readonly string[], value: unknown): value is string {
  return typeof value === 'string' && values.includes(value);
}

/** Only allow enumerated values, booleans and bounded numeric metrics. No free text or Error objects. */
export function createDiagnosticRecord(
  component: DiagnosticComponent,
  action: DiagnosticAction,
  outcome: DiagnosticOutcome,
  details: DiagnosticDetails = {},
  now = Date.now()
): (Record<string, string | number | boolean> & { timestamp: string }) | null {
  if (!oneOf(components, component) || !oneOf(actions, action) || !oneOf(outcomes, outcome))
    return null;
  const safe: Record<string, string | number | boolean> = {};
  const enums: Record<string, readonly string[]> = {
    provider: providers,
    type: types,
    task: taskNames,
    mode: modes,
    backend: backendTypes,
  };
  for (const [key, values] of Object.entries(enums)) {
    const value = details[key as keyof DiagnosticDetails];
    if (oneOf(values, value)) safe[key] = value;
  }
  for (const key of [
    'elapsedMs',
    'count',
    'duplicate',
    'skipped',
    'httpStatus',
    'observed',
    'schemaRejected',
    'merged',
    'commaEmojiRegistered',
    'spaceSwipeRegistered',
    'spaceSwipeCandidates',
    'spaceSwipeSwitched',
    'spaceSwipeConfirmed',
    'spaceSwipeNative',
    'spaceSwipeRejected',
    'spaceSwipeSameLanguage',
    'mixedInputRegistered',
    'mixedInputHandled',
    'mixedInputRejected',
    'mixedInputSwipe',
    'mixedInputSeen',
    'mixedInputPassthrough',
    'mixedInputUnsupported',
    'mixedInputNoEditor',
    'mixedInputRuntimeUpdates',
    'mixedInputBoundary',
    'mixedInputAutoSpace',
    'symbolSwipeRegistered',
    'symbolSwipeCandidates',
    'symbolSwipeBound',
    'symbolSwipeDispatched',
    'symbolSwipeRejected',
    'symbolSwipeGated',
    'symbolSwipeTouchRegistered',
    'symbolSwipeTouchDown',
    'symbolSwipeTouchCandidates',
    'symbolSwipeTouchUp',
    'symbolSwipeDirect',
    'symbolSwipeTouchRejected',
    'commaEmojiBoundCalls',
    'commaEmojiLongPressCalls',
    'commaEmojiCandidates',
    'commaEmojiCommaSeen',
    'commaEmojiEmojiSeen',
    'commaEmojiBoundFiltered',
    'commaEmojiFiltered',
    'commaEmojiRejected',
    'nativeLoads',
    'nativeConverted',
    'nativeInjected',
    'nativePanelCalls',
    'nativeTrimCalls',
    'nativeRetentionCalls',
    'nativeGuardedWrites',
    'providerQueries',
    'accepted',
  ] as const) {
    const value = details[key];
    if (typeof value === 'number' && Number.isFinite(value) && value >= 0)
      safe[key] = Math.min(Math.round(value), 2_147_483_647);
  }
  for (const key of [
    'enabled',
    'ready',
    'connected',
    'scoped',
    'installed',
    'queryMatched',
    'cleanupMatched',
    'sensitiveMatched',
    'mergeMatched',
    'hideCommaEmoji',
    'commaEmojiDiscovered',
    'commaEmojiDynamic',
    'spaceSwipe',
    'spaceSwipeDynamic',
    'mixedInput',
    'mixedInputDynamic',
    'symbolSwipe',
    'symbolSwipeDynamic',
    'nativeDiscovered',
    'nativeRegistered',
  ] as const) {
    const value = details[key];
    if (typeof value === 'boolean') safe[key] = value;
  }
  return {
    timestamp: new Date(now).toISOString(),
    source: 'js',
    component,
    action,
    outcome,
    ...safe,
  };
}

const MAX_BYTES = 1024 * 1024;
const MAX_PENDING = 128;
const RETENTION_MS = 7 * 24 * 60 * 60 * 1000;
const last = new Map<string, { outcome: DiagnosticOutcome; at: number }>();
let queue = Promise.resolve();
let pending = 0;
let lastCleanup = '';
let generation = 0;

function logDirectory() {
  return new Directory(Paths.document, 'logs');
}

export function isDiagnosticLogName(name: string): boolean {
  return /^diagnostic_(js|native)_\d{4}-\d{2}-\d{2}\.txt$/.test(name);
}

/** Serialized bounded writes; identical outcomes are sampled to avoid polling log storms. */
export function recordDiagnostic(
  component: DiagnosticComponent,
  action: DiagnosticAction,
  outcome: DiagnosticOutcome,
  details: DiagnosticDetails = {}
): void {
  try {
    const now = Date.now();
    const record = createDiagnosticRecord(component, action, outcome, details, now);
    if (!record || pending >= MAX_PENDING) return;
    const { timestamp } = record;
    const key = JSON.stringify([
      component,
      action,
      record.provider,
      record.type,
      record.task,
      outcome === 'started',
    ]);
    const previous = last.get(key);
    if (previous?.outcome === outcome && now - previous.at < 10_000) return;
    if (last.size >= 512) last.clear();
    last.set(key, { outcome, at: now });
    const currentGeneration = generation;
    const day = timestamp.slice(0, 10);
    pending++;
    queue = queue
      .then(() => {
        if (currentGeneration !== generation) return;
        const dir = logDirectory();
        if (!dir.exists) dir.create({ intermediates: true, idempotent: true });
        if (lastCleanup !== day) {
          lastCleanup = day;
          try {
            for (const file of dir.list()) {
              if (!(file instanceof File) || !isDiagnosticLogName(file.name)) continue;
              const date = Date.parse(file.name.slice(-14, -4));
              if (Number.isFinite(date) && now - date > RETENTION_MS) file.delete();
            }
          } catch {
            /* A cleanup failure must not prevent new events. */
          }
        }
        const file = new File(dir, `diagnostic_js_${day}.txt`);
        if (file.exists && (file.size ?? 0) >= MAX_BYTES) file.delete();
        file.write(JSON.stringify(record) + '\n', { append: true });
      })
      .catch(() => {
        /* Logging must not affect clipboard, sync, or retries. */
      })
      .finally(() => {
        pending--;
      });
  } catch {
    /* Native/storage unavailable during early startup or on test platforms. */
  }
}

export function resetDiagnosticWrites(): void {
  generation++;
  last.clear();
}

export async function flushDiagnosticEvents(): Promise<void> {
  await queue;
}

export function diagnosticErrorOutcome(error: unknown): DiagnosticOutcome {
  return error instanceof Error && error.name === 'AbortError' ? 'cancelled' : 'failed';
}

/** Wrap an actual operation, never record its arguments, result or exception message. */
export async function traceDiagnostic<T>(
  component: DiagnosticComponent,
  action: DiagnosticAction,
  operation: () => Promise<T>,
  details: DiagnosticDetails = {}
): Promise<T> {
  const start = Date.now();
  recordDiagnostic(component, action, 'started', details);
  try {
    const result = await operation();
    recordDiagnostic(component, action, 'ok', { ...details, elapsedMs: Date.now() - start });
    return result;
  } catch (error) {
    const response = (error as { response?: { status?: unknown } } | null)?.response;
    recordDiagnostic(component, action, diagnosticErrorOutcome(error), {
      ...details,
      elapsedMs: Date.now() - start,
      httpStatus:
        typeof response?.status === 'number' && response.status >= 100 && response.status <= 599
          ? response.status
          : undefined,
    });
    throw error;
  }
}
