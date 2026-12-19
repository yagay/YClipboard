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
  return mode !== 'native' && config?.clipboardFallback
    ? [mode, ...legacy.filter((provider) => provider !== mode)]
    : [mode];
}

/**
 * UI and clipboard transport share providerOrder. Legacy toggles are only candidate
 * switches, never a second enable switch for an explicitly selected provider.
 */
export function clipboardModeOptions(config: Partial<Settings> | null) {
  const mode = config?.clipboardAccessMode ?? 'legacy';
  const order = providerOrder(config);
  const canFallback = mode !== 'legacy' && mode !== 'auto' && mode !== 'native';
  const showCandidates =
    mode === 'legacy' || mode === 'auto' || (canFallback && config?.clipboardFallback === true);
  return {
    mode,
    order,
    canFallback,
    showShizukuCandidate: showCandidates && mode !== 'shizuku',
    showOverlayCandidate: showCandidates && mode !== 'overlay',
    supportsFiles: order.some((provider) => provider === 'root' || provider === 'lsposed'),
  };
}

/** File synchronization is effective only when an eligible provider is configured. */
export function isClipboardFileSyncEnabled(config: Partial<AppConfig> | null): boolean {
  return config?.enableClipboardFileSync === true && clipboardModeOptions(config).supportsFiles;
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
