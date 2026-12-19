import { migrateAppConfig } from '../utils/configMigration';
import { DEFAULT_APP_CONFIG } from '../types/storage';
import { providerOrder, clipboardModeOptions } from '../services/clipboard/ProviderPolicy';
import { pickModuleUpdates } from '../types/configModules';

test('new installations default to system-only backups', () => {
  expect(migrateAppConfig(DEFAULT_APP_CONFIG, DEFAULT_APP_CONFIG).clipboardFallbackMethod).toBe(
    'native'
  );
});
test('older saved settings retain their existing fallback preference during migration', () => {
  const migrated = migrateAppConfig(
    {
      ...DEFAULT_APP_CONFIG,
      clipboardFallbackMethod: undefined, // persisted settings from before the field existed
      clipboardAccessMode: 'root',
      clipboardFallback: true,
      enableShizukuClipboard: true,
      enableClipboardOverlay: true,
    },
    DEFAULT_APP_CONFIG
  );
  expect(migrated.clipboardFallbackMethod).toBe('shizuku-overlay');
  expect(providerOrder(migrated)).toEqual(['root', 'shizuku', 'overlay', 'native']);
  const updated = {
    ...migrated,
    ...pickModuleUpdates('clipboard', { clipboardFallbackMethod: 'native' }),
  };
  expect(providerOrder(updated)).toEqual(['root', 'native']);
  expect(updated.enableShizukuClipboard).toBe(true);
  expect(updated.enableClipboardOverlay).toBe(true);
  expect(migrateAppConfig(updated, DEFAULT_APP_CONFIG).clipboardFallbackMethod).toBe('native');
});
test('manual modes exclude themselves from backup dropdown even with old combined preference', () => {
  const config = { clipboardFallbackMethod: 'shizuku-overlay' as const, clipboardFallback: true };
  const shizuku = clipboardModeOptions({ ...config, clipboardAccessMode: 'shizuku' });
  expect(shizuku.backupMethod).toBe('overlay');
  expect(shizuku.backupOptions).toEqual(['native', 'overlay']);
  const overlay = clipboardModeOptions({ ...config, clipboardAccessMode: 'overlay' });
  expect(overlay.backupMethod).toBe('shizuku');
  expect(overlay.backupOptions).toEqual(['native', 'shizuku']);
});
