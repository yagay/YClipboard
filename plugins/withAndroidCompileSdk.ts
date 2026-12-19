import { ConfigPlugin, createRunOncePlugin, withGradleProperties } from 'expo/config-plugins';

// libxposed API 102's runtime service and interface AARs both require SDK 37.
// Expo SDK 55 consumes this property through its version catalog, including its
// native modules. Do not change the minSdk, targetSdk, or other RN defaults.
const COMPILE_SDK_PROPERTY = 'android.compileSdkVersion';
const COMPILE_SDK = '37';

const withAndroidCompileSdk: ConfigPlugin = (config) =>
  withGradleProperties(config, (mod) => {
    mod.modResults = mod.modResults.filter(
      (item) => item.type !== 'property' || item.key !== COMPILE_SDK_PROPERTY
    );
    mod.modResults.push({ type: 'property', key: COMPILE_SDK_PROPERTY, value: COMPILE_SDK });
    return mod;
  });

export default createRunOncePlugin(withAndroidCompileSdk, 'withAndroidCompileSdk', '1.0.0');
