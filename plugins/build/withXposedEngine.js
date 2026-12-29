"use strict";
Object.defineProperty(exports, "__esModule", { value: true });
const config_plugins_1 = require("expo/config-plugins");
/**
 * The SystemUI background engine is ported from the xposed project and uses
 * kotlinx.serialization and Room (KSP). Expo's generated root build.gradle only
 * puts the Kotlin plugin on the buildscript classpath, so inject the serialization
 * compiler plugin and KSP plugin here. Versions must match Expo's Kotlin version.
 */
const KOTLIN_VERSION = '2.2.10';
const KSP_VERSION = '2.2.10-2.0.2';
const withXposedEngine = (config) => {
    return (0, config_plugins_1.withProjectBuildGradle)(config, (mod) => {
        if (mod.modResults.language !== 'groovy') {
            throw new Error('withXposedEngine only supports Groovy build.gradle');
        }
        const contents = mod.modResults.contents;
        if (contents.includes('symbol-processing-gradle-plugin')) {
            return mod;
        }
        const classpath = [
            `    classpath("com.google.devtools.ksp:symbol-processing-gradle-plugin:${KSP_VERSION}")`,
            `    classpath("org.jetbrains.kotlin:kotlin-serialization:${KOTLIN_VERSION}")`,
            '',
        ].join('\n');
        const updated = contents.replace(/dependencies\s*\{/, (match) => `${match}\n${classpath}`);
        if (updated === contents) {
            throw new Error('Cannot locate buildscript dependencies block in android/build.gradle');
        }
        mod.modResults.contents = updated;
        console.log('✓ Added KSP and kotlinx.serialization Gradle plugins for the SystemUI engine');
        return mod;
    });
};
exports.default = (0, config_plugins_1.createRunOncePlugin)(withXposedEngine, 'withXposedEngine', '1.0.0');
