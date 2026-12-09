#!/bin/sh
# Builds Science Notes.app with the command-line Swift tools (no Xcode needed).
set -e
cd "$(dirname "$0")"
APP="build/Science Notes.app"
rm -rf "$APP"; mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
swiftc -O -swift-version 5 -target arm64-apple-macos15.0 -parse-as-library \
  -framework SwiftUI -framework PDFKit -framework Network -framework CryptoKit -framework AppKit -framework ScreenCaptureKit -framework Carbon \
  Sources/*.swift -o "$APP/Contents/MacOS/ScienceNotes"
cp Info.plist "$APP/Contents/Info.plist"
[ -f AppIcon.icns ] && cp AppIcon.icns "$APP/Contents/Resources/AppIcon.icns"
codesign --force --sign - "$APP" >/dev/null
echo "Built $APP"
