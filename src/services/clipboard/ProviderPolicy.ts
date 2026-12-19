import type { AppConfig } from '@/types/storage';

export type ClipboardAccessMode = NonNullable<AppConfig['clipboardAccessMode']>;
export type ClipboardProvider = 'root' | 'lsposed' | 'shizuku' | 'overlay' | 'native';
type Settings = Pick<
  AppConfig,
  | 'clipboardAccessMode'
  | 'clipboardAutoPriority'
  | 'clipboardFallback'
  | 'enableShizukuClipboard'
  | 'enableClipboardOverlay'
>;

/** Privileged providers are opt-in. Automatic mode uses only existing authorized settings. */
export function providerOrder(config: Partial<Settings> | null): ClipboardProvider[] {
  const mode = config?.clipboardAccessMode ?? 'legacy';
  const legacy: ClipboardProvider[] = [
    ...(config?.enableShizukuClipboard ? ['shizuku' as const] : []),
    ...(config?.enableClipboardOverlay ? ['overlay' as const] : []),
    'native',
  ];
  if (mode === 'legacy') return legacy;
  if (mode === 'auto') {
    const privileged: ClipboardProvider[] =
      config?.clipboardAutoPriority === 'root-first'
        ? ['root', 'lsposed']
        : config?.clipboardAutoPriority === 'lsposed-first'
          ? ['lsposed', 'root']
          : config?.clipboardAutoPriority === 'root'
            ? ['root']
            : config?.clipboardAutoPriority === 'lsposed'
              ? ['lsposed']
              : [];
    return [...privileged, ...legacy];
  }
  if (!['root', 'lsposed', 'shizuku', 'overlay', 'native'].includes(mode)) return ['native'];
  return config?.clipboardFallback
    ? [mode, ...legacy.filter((provider) => provider !== mode)]
    : [mode];
}

/** Valid empty/sensitive clipboard results must never trigger another provider. */
export type ProviderResult<T> =
  | { status: 'ok'; value: T }
  | { status: 'blocked' }
  | { status: 'unavailable' };

/** No clipboard contents or credentials are written to diagnostics. */
export async function runProviders<T>(
  order: readonly ClipboardProvider[],
  read: (provider: ClipboardProvider) => Promise<ProviderResult<T>>,
  report: (provider: ClipboardProvider, status: ProviderResult<T>['status']) => void,
  empty: T
): Promise<T> {
  for (const provider of order) {
    let result: ProviderResult<T>;
    try {
      result = await read(provider);
    } catch {
      result = { status: 'unavailable' };
    }
    report(provider, result.status);
    if (result.status === 'ok') return result.value;
    if (result.status === 'blocked') return empty;
  }
  return empty;
}
