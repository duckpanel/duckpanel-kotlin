#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

./scripts/format-check.sh
./scripts/lint.sh
contract=$(./scripts/contract.sh)
./scripts/test.sh
./scripts/audit.sh
DUCKPANEL_CONTRACT=${DUCKPANEL_CONTRACT:-$contract} ./scripts/conformance.sh
