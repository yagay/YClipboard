import type { ClipboardProvider } from './ProviderPolicy';

export type ClipboardWriteResult = 'ok' | 'unavailable' | 'failed';

/**
 * A failed/dispatched write must never be repeated via another transport: it may complete
 * after the timeout and overwrite a newer clip. Only definite pre-dispatch unavailability
 * advances the provider chain. Ordinary Android writes are the final non-privileged path.
 */
export async function writeTextWithProviders(
  order: readonly ClipboardProvider[],
  text: string,
  privilegedWrite: (provider: 'root' | 'lsposed', text: string) => Promise<ClipboardWriteResult>,
  nativeWrite: (text: string) => Promise<unknown>
): Promise<void> {
  for (const provider of order) {
    if (provider !== 'root' && provider !== 'lsposed') break;
    const result = await privilegedWrite(provider, text);
    if (result === 'ok') return;
    if (result === 'failed') throw new Error('Privileged clipboard write not confirmed');
  }
  if ((await nativeWrite(text)) === false) throw new Error('Android clipboard write rejected');
}
