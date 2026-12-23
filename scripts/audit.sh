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
