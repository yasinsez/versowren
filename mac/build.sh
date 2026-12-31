#!/bin/sh
# Builds Versowren.app into mac/build. Needs Rust and Apple's Command Line Tools; Xcode is not required.
set -e
cd "$(dirname "$0")"
# SwiftUI in the macOS 27 SDK needs compiler plugins that only ship with Xcode, so without it use an older SDK.
if [ -z "$SDKROOT" ] && ! xcode-select -p | grep -q Xcode; then
  SDKROOT=$(ls -d "$(xcode-select -p)"/SDKs/MacOSX26*.sdk "$(xcode-select -p)"/SDKs/MacOSX15*.sdk 2>/dev/null | sort -V | tail -1); export SDKROOT
fi
export MACOSX_DEPLOYMENT_TARGET=15.0
(cd ../engine && cargo build --release --lib)
set -- -c release --build-system native ${SDKROOT:+--sdk "$SDKROOT"} $SWIFT_FLAGS
# SwiftPM does not see changes in the Rust library, so remove the old program to have it linked again.
rm -f "$(swift build "$@" --show-bin-path)/Leafmark"
swift build "$@"
APP="${APP:-build/Versowren.app}"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$(swift build "$@" --show-bin-path)/Leafmark" "$APP/Contents/MacOS/Versowren"
cp ../app/src/main/assets/reader.js ../app/src/main/assets/dict.bin Leafmark.icns "$APP/Contents/Resources/"
cp Info.plist "$APP/Contents/"
[ -z "$BUNDLE_ID" ] || plutil -replace CFBundleIdentifier -string "$BUNDLE_ID" "$APP/Contents/Info.plist"
codesign --force --options runtime --sign "${SIGN_IDENTITY:--}" "$APP"
echo "Built $APP"
