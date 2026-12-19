"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
const config_plugins_1 = require("expo/config-plugins");
// libxposed API 102's runtime service and interface AARs both require SDK 37.
// Expo SDK 55 consumes this property through its version catalog, including its
// native modules. Do not change the minSdk, targetSdk, or other RN defaults.
const COMPILE_SDK_PROPERTY = 'android.compileSdkVersion';
const COMPILE_SDK = '37';
const withAndroidCompileSdk = (config) => (0, config_plugins_1.withGradleProperties)(config, (mod) => {
    mod.modResults = mod.modResults.filter((item) => item.type !== 'property' || item.key !== COMPILE_SDK_PROPERTY);
    mod.modResults.push({ type: 'property', key: COMPILE_SDK_PROPERTY, value: COMPILE_SDK });
    return mod;
});
exports.default = (0, config_plugins_1.createRunOncePlugin)(withAndroidCompileSdk, 'withAndroidCompileSdk', '1.0.0');
