import { modePermissionRequirements, runtimePolicy } from '../services/BackgroundRuntimePolicy';
import { DEFAULT_APP_CONFIG } from '../types/storage';
import { migrateAppConfig } from '../utils/configMigration';

const saved = {
  ...DEFAULT_APP_CONFIG,
  enableForegroundNotification: false,
  enableForegroundServiceSticky: false,
  enableOverlayKeepAlive: true,
  enableClipboardOverlay: true,
  enableShizukuClipboard: true,
  enableShizukuRecovery: true,
};

test.each(['root', 'foreground', 'shizuku'] as const)(
  'explicit %s policy ignores legacy infrastructure flags',
  (mode) => {
    expect(runtimePolicy({ ...saved, backgroundRuntimeMode: mode })).toMatchObject({
      foregroundNotification: true,
      sticky: true,
      overlayKeepAlive: false,
      startupOverlay: false,
      recovery: mode === 'foreground' ? null : mode,
    });
  }
);
test('legacy preferences are still effective after switching back', () => {
  expect(runtimePolicy(saved)).toMatchObject({
    foregroundNotification: false,
    sticky: false,
    overlayKeepAlive: true,
    startupOverlay: true,
    recovery: 'shizuku',
  });
});
test('permissions follow both independent choices, not stale hidden toggles', () => {
  expect(
    modePermissionRequirements({
      ...saved,
      clipboardAccessMode: 'lsposed',
      backgroundRuntimeMode: 'root',
    })
  ).toEqual({ overlay: false, shizuku: false, debugOverlay: false });
  expect(
    modePermissionRequirements({
      ...saved,
      clipboardAccessMode: 'root',
      backgroundRuntimeMode: 'shizuku',
    })
  ).toMatchObject({ overlay: false, shizuku: true });
  expect(
    modePermissionRequirements({
      ...saved,
      clipboardAccessMode: 'overlay',
      backgroundRuntimeMode: 'root',
    })
  ).toMatchObject({ overlay: true, shizuku: false });
  expect(
    modePermissionRequirements({
      ...saved,
      clipboardAccessMode: 'root',
      backgroundRuntimeMode: 'root',
      clipboardFallback: true,
      clipboardFallbackMethod: 'shizuku-overlay',
    })
  ).toMatchObject({ overlay: true, shizuku: true });
  expect(
    modePermissionRequirements({
      ...saved,
      clipboardAccessMode: 'root',
      backgroundRuntimeMode: 'root',
      clipboardFallback: true,
      clipboardFallbackMethod: 'native',
    })
  ).toMatchObject({ overlay: false, shizuku: false });
});

test.each([
  ['root', 'root'],
  ['lsposed', 'foreground'],
] as const)(
  'follow mode resolves %s and ignores stale infrastructure switches',
  (clipboardAccessMode, effectiveMode) => {
    const config = { ...saved, clipboardAccessMode, clipboardFallback: false };
    expect(runtimePolicy(config)).toMatchObject({
      mode: 'auto',
      effectiveMode,
      sticky: true,
      foregroundNotification: true,
      overlayKeepAlive: false,
      startupOverlay: false,
      recovery: effectiveMode === 'root' ? 'root' : 'lsposed',
    });
    expect(modePermissionRequirements(config)).toEqual({
      overlay: false,
      shizuku: false,
      debugOverlay: false,
    });
  }
);

test.each([
  ['root', 'root'],
  ['root-first', 'root'],
  ['lsposed', 'foreground'],
  ['lsposed-first', 'foreground'],
  ['legacy', 'legacy'],
] as const)(
  'follows only the authorized primary priority %s',
  (clipboardAutoPriority, effectiveMode) => {
    expect(
      runtimePolicy({
        ...saved,
        clipboardAccessMode: 'auto',
        clipboardAutoPriority,
      }).effectiveMode
    ).toBe(effectiveMode);
  }
);

test('migration follows privileged mode for the old default but retains explicit manual policies', () => {
  const old = { ...saved, backgroundRuntimeMode: 'legacy', clipboardAccessMode: 'lsposed' };
  const migrated = migrateAppConfig(old, DEFAULT_APP_CONFIG);
  expect(migrated.backgroundRuntimeMode).toBe('auto');
  expect(runtimePolicy(migrated).effectiveMode).toBe('foreground');
  expect(migrated.enableIndependentBackground).toBe(false);
  expect(migrated.enableOverlayKeepAlive).toBe(true);
  expect(
    runtimePolicy(
      migrateAppConfig({ ...old, backgroundRuntimeModeExplicit: true }, DEFAULT_APP_CONFIG)
    ).effectiveMode
  ).toBe('legacy');
  expect(
    runtimePolicy(migrateAppConfig({ ...old, backgroundRuntimeMode: 'root' }, DEFAULT_APP_CONFIG))
      .effectiveMode
  ).toBe('root');
  expect(
    runtimePolicy(
      migrateAppConfig({ ...old, backgroundRuntimeMode: 'foreground' }, DEFAULT_APP_CONFIG)
    ).effectiveMode
  ).toBe('foreground');
});

test('scheduled reception starts no foreground service, overlay, or privileged recovery', () => {
  expect(runtimePolicy({ ...saved, backgroundRuntimeMode: 'scheduled' })).toMatchObject({
    scheduledReception: true,
    foregroundNotification: false,
    sticky: false,
    overlayKeepAlive: false,
    startupOverlay: false,
    recovery: null,
  });
  expect(
    migrateAppConfig(
      { ...saved, backgroundRuntimeMode: 'scheduled', backgroundRuntimeModeExplicit: true },
      DEFAULT_APP_CONFIG
    ).backgroundRuntimeMode
  ).toBe('scheduled');
});
