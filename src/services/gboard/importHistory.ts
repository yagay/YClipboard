import { recordDiagnostic } from '@/utils/DiagnosticEvents';
/** Gboard text history import, explicit user actions only. Uses existing SyncClipboard hash identity. */
interface ImportDependencies {
  hash: (text: string) => Promise<string>;
  exists: (hash: string) => Promise<boolean>;
  add: (text: string, hash: string) => Promise<void>;
}

export async function importGboardTexts(
  texts: string[],
  deps: ImportDependencies
): Promise<{ added: number; duplicate: number; skipped: number }> {
  const seen = new Set<string>();
  const counts = { added: 0, duplicate: 0, skipped: 0 };
  for (const text of texts.slice(0, 30)) {
    if (typeof text !== 'string' || !text.trim() || text.length > 4000) {
      counts.skipped++;
      continue;
    }
    const hash = await deps.hash(text);
    if (!hash) {
      counts.skipped++;
      continue;
    }
    if (seen.has(hash) || (await deps.exists(hash))) {
      counts.duplicate++;
      continue;
    }
    seen.add(hash);
    await deps.add(text, hash);
    counts.added++;
  }
  recordDiagnostic('gboard', 'import', 'ok', {
    count: counts.added,
    duplicate: counts.duplicate,
    skipped: counts.skipped,
  });
  return counts;
}
