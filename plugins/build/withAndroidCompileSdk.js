"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
const config_plugins_1 = require("expo/config-plugins");
// API 102's runtime service/interface AARs require compileSdk 37 and the
// service requires minSdk 26. Expo SDK 55 propagates these Gradle properties
// to the app and native modules via its version catalog. Keep targetSdk unchanged.
const SDK_PROPERTIES = {
    'android.compileSdkVersion': '37',
    'android.minSdkVersion': '26',
};
const withAndroidCompileSdk = (config) => (0, config_plugins_1.withGradleProperties)(config, (mod) => {
    mod.modResults = mod.modResults.filter((item) => item.type !== 'property' || !Object.hasOwn(SDK_PROPERTIES, item.key));
    for (const [key, value] of Object.entries(SDK_PROPERTIES)) {
        mod.modResults.push({ type: 'property', key, value });
    }
    return mod;
});
exports.default = (0, config_plugins_1.createRunOncePlugin)(withAndroidCompileSdk, 'withAndroidCompileSdk', '1.1.0');
