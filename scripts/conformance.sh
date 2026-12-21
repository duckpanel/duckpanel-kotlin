#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
. ./scripts/java.sh
contract=${DUCKPANEL_CONTRACT:-$(./scripts/contract.sh)}
./gradlew -q :adapter:installDist
exec node "$contract/dist/cli.js" --adapter 'adapter/build/install/adapter/bin/adapter'
