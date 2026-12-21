import {
  AndroidConfig,
  ConfigPlugin,
  withAndroidManifest,
  createRunOncePlugin,
} from 'expo/config-plugins';

type ManifestAttribute = { $: Record<string, string> };
type IntentFilter = { action?: ManifestAttribute[]; category?: ManifestAttribute[] };
type Entry = ManifestAttribute & {
  'intent-filter'?: IntentFilter[];
  'meta-data'?: ManifestAttribute[];
};

const ACTION = 'com.yagay.ycommon.PLUGIN_ENTRY';
const ID = 'com.yagay.ycommon.PLUGIN_ID';
const PROTOCOL = 'com.yagay.ycommon.PLUGIN_PROTOCOL';
const attr = (name: string): ManifestAttribute => ({ $: { 'android:name': name } });

/** Adds discovery metadata to the existing exported launcher, without changing native runtime. */
export function addYSuitePluginEntry(androidManifest: AndroidConfig.Manifest.AndroidManifest) {
  const activities = (androidManifest.manifest.application?.[0]?.activity ??
    []) as unknown as Entry[];
  const entries = activities.filter((activity) =>
    activity['intent-filter']?.some(
      (filter) =>
        filter.action?.some(
          (action) => action.$['android:name'] === 'android.intent.action.MAIN'
        ) &&
        filter.category?.some(
          (category) => category.$['android:name'] === 'android.intent.category.LAUNCHER'
        )
    )
  );
  if (entries.length !== 1 || entries[0].$['android:exported'] !== 'true') {
    throw new Error('YSuite entry requires exactly one existing exported launcher Activity');
  }
  const entry = entries[0];
  entry['meta-data'] = [
    ...(entry['meta-data'] ?? []).filter((m) => ![ID, PROTOCOL].includes(m.$['android:name'])),
    { $: { 'android:name': ID, 'android:value': 'yclipboard' } },
    { $: { 'android:name': PROTOCOL, 'android:value': '1' } },
  ];
  entry['intent-filter'] = [
    ...(entry['intent-filter'] ?? []).filter(
      (filter) => !filter.action?.some((action) => action.$['android:name'] === ACTION)
    ),
    { action: [attr(ACTION)], category: [attr('android.intent.category.DEFAULT')] },
  ];
  return androidManifest;
}

const withYSuitePluginEntry: ConfigPlugin = (config) =>
  withAndroidManifest(config, (config) => {
    config.modResults = addYSuitePluginEntry(config.modResults);
    return config;
  });

export default createRunOncePlugin(withYSuitePluginEntry, 'withYSuitePluginEntry', '1.0.0');
