import { AndroidConfig, ConfigPlugin } from 'expo/config-plugins';
/** Adds discovery metadata to the existing exported launcher, without changing native runtime. */
export declare function addYSuitePluginEntry(androidManifest: AndroidConfig.Manifest.AndroidManifest): AndroidConfig.Manifest.AndroidManifest;
declare const _default: ConfigPlugin<void>;
export default _default;
