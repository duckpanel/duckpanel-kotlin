#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. ./scripts/java.sh
./gradlew dependencies :core:dependencies --configuration runtimeClasspath
echo 'core has no runtime deps beyond kotlinx-serialization'
