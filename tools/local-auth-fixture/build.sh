#!/usr/bin/env bash
# Independent test APK. Requires an existing debug key DIFFERENT from the server's key.
set -euo pipefail
fixture_dir="$(cd "$(dirname "$0")" && pwd)"
: "${ANDROID_HOME:?Set ANDROID_HOME}"
: "${LOCAL_AUTH_TEST_KEYSTORE:?Set LOCAL_AUTH_TEST_KEYSTORE to a debug keystore}"
fixture_output="${1:?Supply a build output directory outside the repository}"
[[ "$fixture_output" = /* ]] || { echo "Output directory must be absolute" >&2; exit 2; }
mkdir -p "$fixture_output/generated" "$fixture_output/classes" "$fixture_output/dex"
fixture_tools="$ANDROID_HOME/build-tools/36.0.0"
fixture_platform="$ANDROID_HOME/platforms/android-36/android.jar"
fixture_aidl="$fixture_dir/../../app/src/main/aidl"
for name in ITrampServiceCallback ITrampService; do
    "$fixture_tools/aidl" -I"$fixture_aidl" -o"$fixture_output/generated" "$fixture_aidl/dev/tramp/server/$name.aidl"
done
javac -source 17 -target 17 -cp "$fixture_platform" -d "$fixture_output/classes" \
    "$fixture_dir/ConsentActivity.java" "$fixture_output/generated/dev/tramp/server/"*.java
jar --create --file "$fixture_output/classes.jar" -C "$fixture_output/classes" .
"$fixture_tools/d8" --lib "$fixture_platform" --min-api 29 --output "$fixture_output/dex" "$fixture_output/classes.jar"
"$fixture_tools/aapt2" link -I "$fixture_platform" --manifest "$fixture_dir/AndroidManifest.xml" --rename-manifest-package "${LOCAL_AUTH_TEST_PACKAGE:-dev.tramp.localauthtest}" -o "$fixture_output/unsigned.apk"
(cd "$fixture_output/dex" && zip -q "$fixture_output/unsigned.apk" classes.dex)
"$fixture_tools/zipalign" -f 4 "$fixture_output/unsigned.apk" "$fixture_output/aligned.apk"
"$fixture_tools/apksigner" sign --ks "$LOCAL_AUTH_TEST_KEYSTORE" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --out "$fixture_output/local-auth-test.apk" "$fixture_output/aligned.apk"
echo "$fixture_output/local-auth-test.apk"
