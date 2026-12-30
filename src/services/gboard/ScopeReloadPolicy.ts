export type ReloadScope = 'systemUi' | 'gboard';
export type ScopeEvidence = { installed: string; loaded: string; targets: string[] };
export type ScopeEvidenceMap = Record<ReloadScope, ScopeEvidence>;
export type ScopeState =
  | 'notRunning'
  | 'current'
  | 'unchanged'
  | 'changed'
  | 'unknown'
  | 'reloading'
  | 'failed';
const isRevision = (value: string) => /^[a-f0-9]{64}$/.test(value);

/** Never infer a loaded code generation from the app version or framework success alone. */
export function classifyScope(evidence: ScopeEvidence): ScopeState {
  const { installed, loaded, targets } = evidence;
  if (!targets.length) return 'notRunning';
  if (targets.includes('reloading')) return 'reloading';
  if (targets.includes('failed')) return 'failed';
  // The signed probe verifies only one process; multiple targets require explicit management.
  if (targets.length !== 1 || !isRevision(installed) || !isRevision(loaded)) return 'unknown';
  if (targets[0] === 'up_to_date') return loaded === installed ? 'current' : 'unknown';
  if (targets[0] === 'stale') return loaded === installed ? 'unchanged' : 'changed';
  return 'unknown';
}
export function selectChangedScopes(evidence: ScopeEvidenceMap): ReloadScope[] {
  return (['gboard', 'systemUi'] as const).filter(
    (scope) => classifyScope(evidence[scope]) === 'changed'
  );
}
