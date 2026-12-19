import { recordDiagnostic } from '@/utils/DiagnosticEvents';
import type { AppConfig } from '@/types/storage';

export type ClipboardAccessMode = NonNullable<AppConfig['clipboardAccessMode']>;
export type ClipboardFallbackMethod = NonNullable<AppConfig['clipboardFallbackMethod']>;
export type ClipboardProvider = 'root' | 'lsposed' | 'shizuku' | 'overlay' | 'native';
type Settings = Pick<
  AppConfig,
  | 'clipboardAccessMode'
  | 'clipboardAutoPriority'
  | 'clipboardFallback'
  | 'clipboardFallbackMethod'
  | 'enableShizukuClipboard'
  | 'enableClipboardOverlay'
>;

export function legacyFallbackMethod(config: Partial<Settings> | null): ClipboardFallbackMethod {
  if (config?.enableShizukuClipboard)
    return config.enableClipboardOverlay ? 'shizuku-overlay' : 'shizuku';
  return config?.enableClipboardOverlay ? 'overlay' : 'native';
}

function alternatives(method: ClipboardFallbackMethod): ClipboardProvider[] {
  return [
    ...(method === 'shizuku' || method === 'shizuku-overlay' ? ['shizuku' as const] : []),
    ...(method === 'overlay' || method === 'shizuku-overlay' ? ['overlay' as const] : []),
    'native',
  ];
}

/** Privileged providers are opt-in. Automatic mode uses the selected alternatives. */
export function providerOrder(config: Partial<Settings> | null): ClipboardProvider[] {
  const mode = config?.clipboardAccessMode ?? 'legacy';
  const legacy = legacyFallbackMethod(config);
  if (mode === 'legacy') return alternatives(legacy);
  const backup = alternatives(config?.clipboardFallbackMethod ?? legacy);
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
    return [...privileged, ...backup];
  }
  if (!['root', 'lsposed', 'shizuku', 'overlay', 'native'].includes(mode)) return ['native'];
  return mode !== 'native' && config?.clipboardFallback
    ? [mode, ...backup.filter((provider) => provider !== mode)]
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
  const method = config?.clipboardFallbackMethod ?? legacyFallbackMethod(config);
  const backupOrder = alternatives(method).filter((provider) => provider !== mode);
  const backupShizuku = backupOrder.includes('shizuku');
  const backupOverlay = backupOrder.includes('overlay');
  const backupMethod: ClipboardFallbackMethod = backupShizuku
    ? backupOverlay
      ? 'shizuku-overlay'
      : 'shizuku'
    : backupOverlay
      ? 'overlay'
      : 'native';
  const backupOptions: ClipboardFallbackMethod[] = [
    'native',
    'shizuku',
    'overlay',
    'shizuku-overlay',
  ];
  return {
    mode,
    order,
    canFallback,
    showBackupSelector: mode === 'auto' || (canFallback && config?.clipboardFallback === true),
    backupMethod,
    backupOptions: backupOptions
      .filter((option) => mode !== 'shizuku' || !option.includes('shizuku'))
      .filter((option) => mode !== 'overlay' || !option.includes('overlay')),
    showLegacySwitches: mode === 'legacy',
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
    if (result.status === 'unavailable' && order.indexOf(provider) < order.length - 1)
      recordDiagnostic('provider', 'read', 'fallback', { provider });
    if (result.status === 'ok') return result.value;
    if (result.status === 'blocked') return empty;
  }
  return empty;
}
