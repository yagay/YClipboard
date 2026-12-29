import { providerOrder } from './clipboard/ProviderPolicy';
import type { AppConfig } from '@/types/storage';

type RuntimeConfig = Pick<
  AppConfig,
  | 'backgroundRuntimeMode'
  | 'clipboardAccessMode'
  | 'clipboardAutoPriority'
  | 'clipboardFallback'
  | 'clipboardFallbackMethod'
  | 'enableShizukuClipboard'
  | 'enableClipboardOverlay'
  | 'enableForegroundNotification'
  | 'enableForegroundServiceSticky'
  | 'enableOverlayKeepAlive'
  | 'enableShizukuRecovery'
>;

/** Explicit policies own their infrastructure; legacy preferences are preserved for switching back. */
export function runtimePolicy(config: Partial<RuntimeConfig> | null) {
  const mode = config?.backgroundRuntimeMode ?? 'auto';
  const primary = providerOrder(config)[0];
  // Follow only the first explicitly selected provider, not backup methods. LSPosed
  // never launches a Root guardian implicitly, and legacy users keep their switches.
  const effectiveMode =
    mode === 'auto'
      ? primary === 'root'
        ? 'root'
        : primary === 'lsposed'
          ? 'foreground'
          : 'legacy'
      : mode;
  const legacy = effectiveMode === 'legacy';
  const scheduledReception = effectiveMode === 'scheduled';
  return {
    mode,
    effectiveMode,
    legacy,
    scheduledReception,
    foregroundNotification:
      !scheduledReception && (!legacy || config?.enableForegroundNotification === true),
    sticky: !scheduledReception && (!legacy || config?.enableForegroundServiceSticky !== false),
    overlayKeepAlive: legacy && config?.enableOverlayKeepAlive === true,
    startupOverlay: legacy,
    recovery:
      effectiveMode === 'root'
        ? ('root' as const)
        : mode === 'auto' && primary === 'lsposed'
          ? ('lsposed' as const)
          : effectiveMode === 'shizuku' || (legacy && config?.enableShizukuRecovery === true)
            ? ('shizuku' as const)
            : null,
  };
}

/** Only an explicitly configured foreground sync session may start without an Activity. */
export function independentBackgroundAllowed(config: Partial<AppConfig> | null): boolean {
  return (
    config?.enableIndependentBackground === true &&
    config.enableBackgroundTasks === true &&
    (config.enableBackgroundUpload === true ||
      config.enableBackgroundDownload === true ||
      config.showRemoteClipboardNotification === true) &&
    runtimePolicy(config).foregroundNotification
  );
}

/** One list for permission and overlay debug screens; no permission is requested by this pure policy. */
export function modePermissionRequirements(config: Partial<AppConfig> | null) {
  const order = providerOrder(config);
  const runtime = runtimePolicy(config);
  const legacyAccess = !config?.clipboardAccessMode || config.clipboardAccessMode === 'legacy';
  return {
    overlay:
      legacyAccess ||
      order.includes('overlay') ||
      runtime.overlayKeepAlive ||
      runtime.startupOverlay,
    shizuku: legacyAccess || order.includes('shizuku') || runtime.recovery === 'shizuku',
    debugOverlay: order.includes('overlay') || runtime.overlayKeepAlive || runtime.startupOverlay,
  };
}
