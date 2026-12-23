#!/bin/sh
# Builds the Rust engine for Android, then the APK. Usage: ./build.sh [debug|release]
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$SDK/ndk/28.2.13676358}"
ABIS="${ABIS:--t arm64-v8a -t armeabi-v7a -t x86_64}"
(cd engine && CARGO_TARGET_DIR=target/ndk cargo ndk $ABIS -P 26 -o ../app/src/main/jniLibs build --release --lib)
find app/src/main/jniLibs -name 'lib*.so' ! -name libleafmark.so -delete
case "${1:-debug}" in release) ./gradlew :app:assembleRelease ;; *) ./gradlew :app:assembleDebug ;; esac
