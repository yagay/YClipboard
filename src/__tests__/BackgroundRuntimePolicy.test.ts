import { modePermissionRequirements, runtimePolicy } from '../services/BackgroundRuntimePolicy';
import { DEFAULT_APP_CONFIG } from '../types/storage';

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
