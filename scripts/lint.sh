#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. ./scripts/java.sh
exec ./gradlew compileKotlin :core:animalsnifferMain :android:lintDebug -Pkotlin.warningsAsErrors=true
