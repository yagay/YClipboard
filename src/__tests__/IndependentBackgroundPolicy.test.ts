import { independentBackgroundAllowed } from '../services/BackgroundRuntimePolicy';
import { DEFAULT_APP_CONFIG } from '../types/storage';
import { migrateAppConfig } from '../utils/configMigration';

const enabled = {
  ...DEFAULT_APP_CONFIG,
  enableIndependentBackground: true,
  enableBackgroundTasks: true,
  enableBackgroundUpload: true,
  backgroundRuntimeMode: 'root' as const,
};
test('headless cold start is explicitly opt-in and requires real background work', () => {
  expect(independentBackgroundAllowed(DEFAULT_APP_CONFIG)).toBe(false);
  expect(independentBackgroundAllowed(enabled)).toBe(true);
  expect(independentBackgroundAllowed({ ...enabled, enableIndependentBackground: false })).toBe(
    false
  );
  expect(independentBackgroundAllowed({ ...enabled, enableBackgroundTasks: false })).toBe(false);
  expect(
    independentBackgroundAllowed({
      ...enabled,
      enableBackgroundUpload: false,
      enableBackgroundDownload: false,
    })
  ).toBe(false);
  expect(
    independentBackgroundAllowed({
      ...enabled,
      enableBackgroundUpload: false,
      enableBackgroundDownload: true,
    })
  ).toBe(true);
});
test('independent mode always needs a foreground-service policy, not an overlay or clipboard privilege', () => {
  expect(
    independentBackgroundAllowed({
      ...enabled,
      backgroundRuntimeMode: 'legacy',
      enableForegroundNotification: false,
    })
  ).toBe(false);
  expect(
    independentBackgroundAllowed({
      ...enabled,
      backgroundRuntimeMode: 'foreground',
      enableForegroundNotification: false,
    })
  ).toBe(true);
  expect(independentBackgroundAllowed({ ...enabled, clipboardAccessMode: 'lsposed' })).toBe(true);
});

test('old or malformed stored preferences do not allow independent boot', () => {
  expect(migrateAppConfig({}, DEFAULT_APP_CONFIG).enableIndependentBackground).toBe(false);
  expect(
    migrateAppConfig({ enableIndependentBackground: 'true' }, DEFAULT_APP_CONFIG)
      .enableIndependentBackground
  ).toBe(false);
  expect(
    migrateAppConfig({ enableIndependentBackground: true }, DEFAULT_APP_CONFIG)
      .enableIndependentBackground
  ).toBe(true);
});
