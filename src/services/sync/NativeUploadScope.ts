import { sha256 } from 'js-sha256';
import type { ServerConfig } from '@/types/api';
import type { AppConfig } from '@/types/storage';

/** Same server identity used by both persistent upload paths; no secret in the key. */
export function serverKey(server: ServerConfig): string {
  return sha256(
    JSON.stringify([
      server.id,
      server.type,
      server.url,
      server.username,
      server.region,
      server.bucketName,
      server.objectPrefix,
      server.forcePathStyle,
    ])
  );
}

export function nativeUploadScope(config: AppConfig | null, server?: ServerConfig | null) {
  const selected = server ?? config?.servers?.[config.activeServerIndex];
  if (
    !config ||
    !selected?.id ||
    selected.type !== 'syncclipboard' ||
    config.backgroundRuntimeMode === 'scheduled' ||
    config.enableBackgroundTasks !== true ||
    config.enableBackgroundUpload !== true
  )
    return null;
  try {
    const endpoint = new URL(selected.url ?? '');
    return endpoint.protocol === 'https:' &&
      !endpoint.username &&
      !endpoint.password &&
      !endpoint.search &&
      !endpoint.hash
      ? serverKey(selected)
      : null;
  } catch {
    return null;
  }
}
