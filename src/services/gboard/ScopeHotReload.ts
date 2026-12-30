import { requireOptionalNativeModule } from 'expo-modules-core';
import { Platform } from 'react-native';
import { probeGboardHooks } from './GboardSettings';
import {
  classifyScope,
  selectChangedScopes,
  type ReloadScope,
  type ScopeEvidenceMap,
  type ScopeState,
} from './ScopeReloadPolicy';
import { recordDiagnostic } from '@/utils/DiagnosticEvents';

interface NativeSnapshot {
  connected: boolean;
  systemUiInstalled?: string;
  gboardInstalled?: string;
  systemUiLoaded?: string;
  systemUiTargets?: string[];
  gboardTargets?: string[];
}
interface NativeReload {
  getScopeReloadSnapshot(): Promise<NativeSnapshot>;
  hotReloadScope(scope: ReloadScope): Promise<{ status: string }>;
}
export type ReloadSnapshot = { connected: boolean; evidence: ScopeEvidenceMap };
export const unavailableReloadSnapshot: ReloadSnapshot = {
  connected: false,
  evidence: {
    systemUi: { installed: '', loaded: '', targets: [] },
    gboard: { installed: '', loaded: '', targets: [] },
  },
};
function bridge() {
  return Platform.OS === 'android'
    ? requireOptionalNativeModule<NativeReload>('SyncClipboardGboard')
    : null;
}
export async function getReloadSnapshot(): Promise<ReloadSnapshot> {
  try {
    const current = await bridge()?.getScopeReloadSnapshot?.();
    if (!current?.connected) return unavailableReloadSnapshot;
    const targets = current.gboardTargets ?? [];
    const gboard =
      targets.length === 1
        ? await probeGboardHooks().catch(() => ({ status: 'unavailable', scopeRevision: '' }))
        : null;
    return {
      connected: true,
      evidence: {
        systemUi: {
          installed: current.systemUiInstalled ?? '',
          loaded: current.systemUiLoaded ?? '',
          targets: current.systemUiTargets ?? [],
        },
        gboard: {
          installed: current.gboardInstalled ?? '',
          loaded: gboard?.status === 'ok' ? (gboard.scopeRevision ?? '') : '',
          targets,
        },
      },
    };
  } catch {
    return unavailableReloadSnapshot;
  }
}
export function scopeState(snapshot: ReloadSnapshot, scope: ReloadScope): ScopeState {
  return snapshot.connected ? classifyScope(snapshot.evidence[scope]) : 'unknown';
}
const delay = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));
let running = false;
export async function reloadScope(scope: ReloadScope): Promise<{ status: string }> {
  if (running) return { status: 'in_progress' };
  running = true;
  try {
    const native = bridge();
    if (!native?.hotReloadScope) return { status: 'unavailable' };
    const result = await native.hotReloadScope(scope);
    if (result.status !== 'submitted' && result.status !== 'current') return result;
    // Framework acknowledgement is not enough: wait for the actual host bridge revision.
    for (let attempt = 0; attempt < 3; attempt++) {
      if (attempt) await delay(500);
      const snapshot = await getReloadSnapshot();
      if (scopeState(snapshot, scope) === 'current') {
        recordDiagnostic(scope === 'systemUi' ? 'engine' : 'gboard', 'refresh', 'ok');
        return { status: 'ok' };
      }
    }
    recordDiagnostic(scope === 'systemUi' ? 'engine' : 'gboard', 'refresh', 'unavailable');
    return { status: 'unverified' };
  } catch {
    return { status: 'unavailable' };
  } finally {
    running = false;
  }
}

/** Called from the foreground app after config hydration. Unknown legacy generations are manual only. */
let automaticStarted = false;
export async function automaticallyReloadChangedScopes(isActive: () => boolean): Promise<void> {
  if (automaticStarted || Platform.OS !== 'android' || !isActive()) return;
  automaticStarted = true;
  // Service binding may lag initial app creation; retry reads, never duplicate reload requests.
  let snapshot = unavailableReloadSnapshot;
  for (let attempt = 0; attempt < 3 && isActive(); attempt++) {
    snapshot = await getReloadSnapshot();
    if (snapshot.connected) break;
    await delay(1000);
  }
  if (!isActive() || !snapshot.connected) return;
  const changed = selectChangedScopes(snapshot.evidence);
  for (const scope of ['systemUi', 'gboard'] as const) {
    if (!changed.includes(scope)) {
      recordDiagnostic(scope === 'systemUi' ? 'engine' : 'gboard', 'refresh', 'skipped', {
        count: snapshot.evidence[scope].targets.length,
      });
    }
  }
  for (const scope of changed) {
    if (!isActive()) return;
    // Re-evaluate before each action; a process may have restarted independently.
    const latest = await getReloadSnapshot();
    if (isActive() && scopeState(latest, scope) === 'changed') await reloadScope(scope);
  }
}
