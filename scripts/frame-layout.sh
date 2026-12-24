#!/bin/sh
set -eu
bin=$1
obj=$(mktemp)
trap 'rm -f "$obj"' EXIT

check() {
    target=$1
    save=$2
    frame=$3
    shift 3
    "$bin/clang" --target="$target" -O2 "$@" -x c -c -o "$obj" - <<'C'
__attribute__((noinline)) int leaf(int x) { return x + 1; }
int caller(int x) { return leaf(x) + 1; }
C
    dump=$("$bin/llvm-objdump" -d --no-show-raw-insn "$obj")
    echo "$dump" | awk '/<caller>:/ {getline; print; getline; print}' |
        xargs | grep -E "$save [[:xdigit:]]+: $frame$" || {
            echo "$dump" >&2
            exit 1
        }
}

check armv7a-linux-androideabi24 'push \{r11, lr\}' 'mov r11, sp' -marm -fno-omit-frame-pointer
check aarch64-linux-android24 'stp x29, x30, \[sp, #-.*\]!' 'mov x29, sp'
