"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
exports.configureStandaloneDebugGradle = configureStandaloneDebugGradle;
exports.configureStandaloneDebugApplication = configureStandaloneDebugApplication;
const config_plugins_1 = require("expo/config-plugins");
const PROPERTY = 'yclipboardStandaloneDebug';
const FLAG = 'YCLIPBOARD_STANDALONE_DEBUG';
function insertAfter(contents, anchor, addition) {
    if (!contents.includes(anchor)) {
        throw new Error(`Cannot configure standalone Debug: missing template anchor ${anchor}`);
    }
    return contents.replace(anchor, anchor + addition);
}
/** Keep local Metro debugging unchanged; CI opts into a self-contained, debug-signed APK. */
function configureStandaloneDebugGradle(contents) {
    if (!contents.includes(`def ${PROPERTY} =`)) {
        contents = insertAfter(contents, 'react {', `\n    // Standalone Debug APKs include the JS bundle and assets (Metro not required).\n    def ${PROPERTY} = (project.findProperty('${PROPERTY}') ?: 'false').toBoolean()\n    debuggableVariants = ${PROPERTY} ? ["debugOptimized"] : ["debug", "debugOptimized"]\n`);
    }
    if (!contents.includes(`"${FLAG}"`)) {
        contents = insertAfter(contents, 'defaultConfig {', `\n        buildConfigField "boolean", "${FLAG}", (project.findProperty('${PROPERTY}') ?: 'false').toBoolean().toString()\n`);
    }
    return contents;
}
/** The RN host must use the same policy as Gradle, including Headless startup. */
function configureStandaloneDebugApplication(contents) {
    if (!contents.includes(`useDevSupport = BuildConfig.DEBUG && !BuildConfig.${FLAG}`)) {
        contents = insertAfter(contents, 'context = applicationContext,', `\n      useDevSupport = BuildConfig.DEBUG && !BuildConfig.${FLAG},`);
    }
    return contents;
}
const withStandaloneDebug = (config) => {
    config = (0, config_plugins_1.withAppBuildGradle)(config, (mod) => {
        if (mod.modResults.language !== 'groovy') {
            throw new Error('Standalone Debug requires the Expo Groovy Gradle template');
        }
        mod.modResults.contents = configureStandaloneDebugGradle(mod.modResults.contents);
        return mod;
    });
    return (0, config_plugins_1.withMainApplication)(config, (mod) => {
        mod.modResults.contents = configureStandaloneDebugApplication(mod.modResults.contents);
        return mod;
    });
};
exports.default = (0, config_plugins_1.createRunOncePlugin)(withStandaloneDebug, 'withStandaloneDebug', '1.0.0');
