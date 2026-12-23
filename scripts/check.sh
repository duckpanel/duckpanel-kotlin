#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

./scripts/format-check.sh
./scripts/lint.sh
contract=${DUCKPANEL_CONTRACT:-$(./scripts/contract.sh)}
./scripts/test.sh
./scripts/audit.sh
DUCKPANEL_CONTRACT=$contract ./scripts/conformance.sh
