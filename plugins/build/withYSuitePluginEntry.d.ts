import { AndroidConfig, ConfigPlugin } from 'expo/config-plugins';
/** Adds the shared runtime to the existing launcher; clipboard data paths remain unchanged. */
export declare function addYSuitePluginEntry(androidManifest: AndroidConfig.Manifest.AndroidManifest): AndroidConfig.Manifest.AndroidManifest;
declare const _default: ConfigPlugin<void>;
export default _default;
