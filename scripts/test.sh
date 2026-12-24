#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. ./scripts/java.sh
exec ./gradlew :core:test :adapter:test :android:testDebugUnitTest :gradle-plugin:test
