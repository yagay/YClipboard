import {
  AndroidConfig,
  ConfigPlugin,
  withAndroidManifest,
  withAppBuildGradle,
  withMainActivity,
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

/** Adds the shared runtime to the existing launcher; clipboard data paths remain unchanged. */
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
  const app = androidManifest.manifest.application![0] as unknown as {
    provider?: ManifestAttribute[];
    activity?: Entry[];
  };
  const sdk = 'com.yagay.common.sdk.plugin.';
  const providers: ManifestAttribute[] = [
    ['YPluginRuntimeProvider', 'ycommon.runtime', 'false'],
    ['YPluginStatusProvider', 'ycommon.plugin.status', 'true'],
    ['YPluginEventProvider', 'ycommon.plugin.events', 'true'],
  ].map(([name, suffix, exported]) => ({
    $: {
      'android:name': sdk + name,
      'android:authorities': '${applicationId}.' + suffix,
      'android:exported': exported,
      'android:grantUriPermissions': 'false',
    },
  }));
  app.provider = [
    ...(app.provider ?? []).filter(
      (p) => !providers.some((n) => n.$['android:name'] === p.$['android:name'])
    ),
    ...providers,
  ];
  if (!app.activity?.some((a) => a.$['android:name'] === sdk + 'YPluginSettingsActivity')) {
    app.activity = [
      ...(app.activity ?? []),
      {
        $: {
          'android:name': sdk + 'YPluginSettingsActivity',
          'android:exported': 'true',
          'android:label': '@string/yc_settings',
          'android:theme': '@android:style/Theme.DeviceDefault',
        },
      },
    ];
  }
  const manifest = androidManifest.manifest as unknown as {
    queries?: { package?: ManifestAttribute[] }[];
  };
  if (!manifest.queries?.length) manifest.queries = [{}];
  const queries = manifest.queries[0];
  for (const pkg of ['com.yagay.YSuite', 'com.yagay.YSuite.plugins']) {
    if (!manifest.queries.some((q) => q.package?.some((p) => p.$['android:name'] === pkg))) {
      queries.package = [...(queries.package ?? []), attr(pkg)];
    }
  }
  entry['meta-data'] = [
    ...(entry['meta-data'] ?? []).filter(
      (m) =>
        ![ID, PROTOCOL, 'com.yagay.ycommon.SDK_VERSION', 'com.yagay.ycommon.CAPABILITIES'].includes(
          m.$['android:name']
        )
    ),
    { $: { 'android:name': ID, 'android:value': 'yclipboard' } },
    { $: { 'android:name': PROTOCOL, 'android:value': '1' } },
    { $: { 'android:name': 'com.yagay.ycommon.SDK_VERSION', 'android:value': '0.8.0' } },
    {
      $: {
        'android:name': 'com.yagay.ycommon.CAPABILITIES',
        'android:value': 'sdk-status,locale,events',
      },
    },
  ];
  entry['intent-filter'] = [
    ...(entry['intent-filter'] ?? []).filter(
      (filter) => !filter.action?.some((action) => action.$['android:name'] === ACTION)
    ),
    { action: [attr(ACTION)], category: [attr('android.intent.category.DEFAULT')] },
  ];
  return androidManifest;
}

const withYSuitePluginEntry: ConfigPlugin = (config) => {
  config = withAndroidManifest(config, (config) => {
    config.modResults = addYSuitePluginEntry(config.modResults);
    return config;
  });
  config = withAppBuildGradle(config, (config) => {
    const line = "apply from: rootProject.file('../gradle/ycommon-runtime.gradle')";
    if (config.modResults.language !== 'groovy')
      throw new Error('YCommon requires Expo Groovy app build');
    if (!config.modResults.contents.includes(line))
      config.modResults.contents += '\n' + line + '\n';
    return config;
  });
  return withMainActivity(config, (config) => {
    const contents = config.modResults.contents;
    if (config.modResults.language === 'kt' && !contents.includes('attachBaseContext(')) {
      const match = /class MainActivity\s*:[^{]+\{/;
      if (!match.test(contents)) throw new Error('YCommon could not find Expo MainActivity');
      config.modResults.contents = contents.replace(
        match,
        '$&\n  override fun attachBaseContext(base: android.content.Context) {\n    super.attachBaseContext(com.yagay.common.sdk.plugin.YPluginRuntime.wrap(base))\n  }\n'
      );
    }
    return config;
  });
};

export default createRunOncePlugin(withYSuitePluginEntry, 'withYSuitePluginEntry', '1.1.0');
