#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
adb="$ANDROID_HOME/platform-tools/adb"
[ -x "$adb" ] || adb=adb
devices=$("$adb" devices)
set -- $(printf '%s\n' "$devices" | awk '$2 == "device" {print $1}')
if [ "$#" -eq 0 ]; then
    echo 'no device; skipped'
    exit 0
fi
[ "$#" -eq 1 ] || { echo 'Expected one device' >&2; exit 1; }
bin="$ANDROID_HOME/cmake/3.22.1/bin"
build=android/build/nativeTest
"$bin/cmake" -S android/src/nativeTest -B "$build" -G Ninja -DCMAKE_MAKE_PROGRAM="$bin/ninja" \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_HOME/ndk/27.1.12297006/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 -DDUCKPANEL_TESTING=ON
"$bin/cmake" --build "$build"
dir=$("$adb" -s "$1" shell mktemp -d /data/local/tmp/duckpanel.XXXXXX)
cleanup() {
    "$adb" -s "$serial" shell "rm -f '$dir/crash_test' && rmdir '$dir'"
}
serial=$1
trap cleanup EXIT
"$adb" -s "$1" push "$build/crash_test" "$dir/crash_test"
"$adb" -s "$1" shell "cd '$dir' && chmod 700 crash_test && ./crash_test"
