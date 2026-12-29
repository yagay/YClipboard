export interface PendingUpload {
  id: string;
  serverKey: string;
  historyHash: string;
  baseline: string;
  type?: 'Text' | 'Image' | 'File';
  createdAt: number;
}

interface OutboxStorage {
  get: () => Promise<string | null>;
  set: (value: string) => Promise<void>;
  clear: () => Promise<void>;
}

const RETRY_WINDOW_MS = 15 * 60 * 1000;

export function pendingUploadDecision(
  entry: PendingUpload,
  serverKey: string,
  now: number,
  remoteHash: string
): 'discard' | 'settled' | 'send' {
  const age = now - entry.createdAt;
  if (serverKey !== entry.serverKey || age < 0 || age > RETRY_WINDOW_MS) return 'discard';
  if (entry.historyHash === remoteHash) return 'settled';
  return entry.baseline && entry.baseline === remoteHash ? 'send' : 'discard';
}

/** Only the latest auto-upload can still represent the user's clipboard intent. */
export class AutoUploadOutbox {
  private tail: Promise<unknown> = Promise.resolve();
  private readonly storage: OutboxStorage;

  constructor(storage: OutboxStorage) {
    this.storage = storage;
  }

  private async load(): Promise<PendingUpload | null> {
    const encoded = await this.storage.get();
    if (!encoded) return null;
    try {
      const v = JSON.parse(encoded) as PendingUpload | null;
      return v &&
        [v.id, v.historyHash, v.serverKey].every(
          (key) => typeof key === 'string' && key.length > 0
        ) &&
        typeof v.baseline === 'string' &&
        (v.type === undefined || ['Text', 'Image', 'File'].includes(v.type)) &&
        Number.isFinite(v.createdAt)
        ? v
        : null;
    } catch {
      return null;
    }
  }

  private serialize<T>(operation: () => Promise<T>): Promise<T> {
    const result = this.tail.then(operation);
    this.tail = result.catch(() => {});
    return result;
  }

  read(): Promise<PendingUpload | null> {
    return this.serialize(() => this.load());
  }

  replace(entry: PendingUpload | null): Promise<void> {
    return this.serialize(() =>
      entry ? this.storage.set(JSON.stringify(entry)) : this.storage.clear()
    );
  }

  ack(id: string): Promise<void> {
    return this.serialize(async () => {
      if ((await this.load())?.id === id) await this.storage.clear();
    });
  }
}
