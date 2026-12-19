#!/usr/bin/env bash
# GitHub-hosted images can have an Android SDK without sdkmanager on PATH.
# Gradle itself can also install missing, licensed SDK packages.
set -euo pipefail

sdk_version="${1:?Android SDK version required}"
sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
platform="$sdk_root/platforms/android-$sdk_version/android.jar"

if [[ -s "$platform" ]]; then
  echo "Android SDK $sdk_version already installed at $sdk_root"
  exit 0
fi

manager="$(command -v sdkmanager || true)"
if [[ -z "$manager" && -x "$sdk_root/cmdline-tools/latest/bin/sdkmanager" ]]; then
  manager="$sdk_root/cmdline-tools/latest/bin/sdkmanager"
fi
if [[ -z "$manager" && -d "$sdk_root/cmdline-tools" ]]; then
  manager="$(find -L "$sdk_root/cmdline-tools" -path '*/bin/sdkmanager' -type f -print | sort -V | tail -n 1)"
fi
if [[ -z "$manager" ]]; then
  echo "sdkmanager not available; Gradle will install Android SDK $sdk_version if required."
  exit 0
fi

if "$manager" --sdk_root="$sdk_root" --install "platforms;android-$sdk_version" && [[ -s "$platform" ]]; then
  echo "Installed Android SDK $sdk_version at $sdk_root"
else
  # Do not fail on an optional SDK preinstallation attempt. Gradle performs
  # the authoritative SDK/compileSdk/AAR checks and reports any missing SDK.
  echo "::warning::SDK preinstallation did not finish; Gradle will retry the required package."
fi
