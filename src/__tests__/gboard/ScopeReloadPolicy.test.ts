import { classifyScope, selectChangedScopes } from '@/services/gboard/ScopeReloadPolicy';
const a = 'a'.repeat(64),
  b = 'b'.repeat(64);
const scope = (installed: string, loaded: string, targets: string[]) => ({
  installed,
  loaded,
  targets,
});
it('does not reload SystemUI when only Gboard code changed', () => {
  expect(
    selectChangedScopes({ systemUi: scope(a, a, ['stale']), gboard: scope(b, a, ['stale']) })
  ).toEqual(['gboard']);
});
it('skips both when app-only updates leave scope fingerprints unchanged', () => {
  expect(
    selectChangedScopes({ systemUi: scope(a, a, ['stale']), gboard: scope(b, b, ['stale']) })
  ).toEqual([]);
});
it('does not automatically touch an old unverified, running, or failed host', () => {
  expect(classifyScope(scope(a, '', ['stale']))).toBe('unknown');
  expect(classifyScope(scope(a, b, ['reloading']))).toBe('reloading');
  expect(classifyScope(scope(a, b, ['failed']))).toBe('failed');
  expect(classifyScope(scope(a, b, []))).toBe('notRunning');
});
it('only verifies current generation when the actual bridge reports the matching revision', () => {
  expect(classifyScope(scope(a, a, ['up_to_date']))).toBe('current');
  expect(classifyScope(scope(a, '', ['up_to_date']))).toBe('unknown');
  expect(classifyScope(scope(a, b, ['up_to_date']))).toBe('unknown');
  expect(classifyScope(scope(a, a, ['stale', 'stale']))).toBe('unknown');
});
