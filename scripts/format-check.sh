#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. ./scripts/java.sh
exec ./gradlew ktlintCheck
