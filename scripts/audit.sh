#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. ./scripts/java.sh
./gradlew dependencies :core:dependencies --configuration runtimeClasspath
echo 'core has no runtime deps beyond kotlinx-serialization'
./gradlew :android:generatePomFileForMavenPublication :android:generateMetadataFileForMavenPublication
for file in android/build/publications/maven/pom-default.xml android/build/publications/maven/module.json; do
    test -s "$file"
    if grep -i okhttp "$file"; then
        echo "Unexpected OkHttp dependency in $file" >&2
        exit 1
    fi
done
echo 'Android publication has no OkHttp dependency'

./gradlew :android:assembleRelease
set -- android/build/outputs/aar/*-release.aar
test "$#" = 1
aar=$1
set -- "$ANDROID_HOME"/ndk/27.1.12297006/toolchains/llvm/prebuilt/*/bin/llvm-readelf
reader=$1
test -x "$reader"
sh scripts/frame-layout.sh "${reader%/*}"
abis="arm64-v8a armeabi-v7a x86 x86_64"
entries=$(unzip -Z1 "$aar" | grep '^jni/[^/]*/libduckpanel\.so$' | LC_ALL=C sort)
test "$entries" = "$(printf 'jni/%s/libduckpanel.so\n' $abis)"
for abi in $abis; do
    lib="android/build/audit-$abi.so"
    unzip -p "$aar" "jni/$abi/libduckpanel.so" > "$lib"
    headers=$("$reader" -lW "$lib")
    echo "$headers" | awk '$1 == "LOAD" {loads++; if ($NF != "0x4000") bad=1} END {exit (!loads || bad)}'
    sections=$("$reader" -SW "$lib")
    if echo "$sections" | grep -F .symtab; then
        echo "Unstripped library for $abi" >&2
        exit 1
    fi
    wc -c "$lib"
done
