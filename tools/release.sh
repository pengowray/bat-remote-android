#!/bin/sh
# Runs the tests, then builds the release APK and the app bundle into dist/.
# The app has no native code, so the one APK runs on arm64 phones and on every other kind.
set -e
cd "$(dirname "$0")/.."
node --test tools/test_native.mjs
./gradlew --console=plain -q :app:testDebugUnitTest :app:assembleRelease :app:bundleRelease
version=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk "dist/bat-remote-$version.apk"
cp app/build/outputs/bundle/release/app-release.aab "dist/bat-remote-$version.aab"
ls -l dist
