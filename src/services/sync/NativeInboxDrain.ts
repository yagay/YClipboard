interface InboxDrain<T extends { id: string }> {
  read: () => Promise<T[]>;
  persist: (row: T) => Promise<void>;
  ack: (id: string) => Promise<boolean>;
}

// At most 64 rows are already queued on disk. Bound the pass in case producers
// continue appending while React Native transfers records into history.
export async function drainInboxBatches<T extends { id: string }>(
  source: InboxDrain<T>
): Promise<void> {
  const processed = new Set<string>();
  for (let page = 0; page < 8; page++) {
    const rows = await source.read();
    if (!rows.length) return;
    for (const row of rows) {
      if (!row.id || processed.has(row.id)) return;
      await source.persist(row);
      if (!(await source.ack(row.id))) return;
      processed.add(row.id);
    }
  }
}
