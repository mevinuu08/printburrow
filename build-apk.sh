#!/bin/sh
# Builds the app. On ARM Linux, Google's x86-only aapt2 runs through an emulator.
# Usage: ./build-apk.sh [gradle task, default :app:assembleRelease]
set -e
cd "$(dirname "$0")"
[ $# -gt 0 ] || set -- :app:assembleRelease
[ -x "$HOME/android-toolchain/aapt2" ] && [ "$(uname -m)" = aarch64 ] && set -- "-Pandroid.aapt2FromMavenOverride=$HOME/android-toolchain/aapt2" "$@"
exec ./gradlew "$@"
