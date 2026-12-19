import { ConfigPlugin } from 'expo/config-plugins';
/** Keep local Metro debugging unchanged; CI opts into a self-contained, debug-signed APK. */
export declare function configureStandaloneDebugGradle(contents: string): string;
/** The RN host must use the same policy as Gradle, including Headless startup. */
export declare function configureStandaloneDebugApplication(contents: string): string;
declare const _default: ConfigPlugin<void>;
export default _default;
