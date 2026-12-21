"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.addYSuitePluginEntry = addYSuitePluginEntry;
const config_plugins_1 = require("expo/config-plugins");
const ACTION = 'com.yagay.ycommon.PLUGIN_ENTRY';
const ID = 'com.yagay.ycommon.PLUGIN_ID';
const PROTOCOL = 'com.yagay.ycommon.PLUGIN_PROTOCOL';
const attr = (name) => ({ $: { 'android:name': name } });
/** Adds discovery metadata to the existing exported launcher, without changing native runtime. */
function addYSuitePluginEntry(androidManifest) {
    const activities = (androidManifest.manifest.application?.[0]?.activity ??
        []);
    const entries = activities.filter((activity) => activity['intent-filter']?.some((filter) => filter.action?.some((action) => action.$['android:name'] === 'android.intent.action.MAIN') &&
        filter.category?.some((category) => category.$['android:name'] === 'android.intent.category.LAUNCHER')));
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
        ...(entry['intent-filter'] ?? []).filter((filter) => !filter.action?.some((action) => action.$['android:name'] === ACTION)),
        { action: [attr(ACTION)], category: [attr('android.intent.category.DEFAULT')] },
    ];
    return androidManifest;
}
const withYSuitePluginEntry = (config) => (0, config_plugins_1.withAndroidManifest)(config, (config) => {
    config.modResults = addYSuitePluginEntry(config.modResults);
    return config;
});
exports.default = (0, config_plugins_1.createRunOncePlugin)(withYSuitePluginEntry, 'withYSuitePluginEntry', '1.0.0');
