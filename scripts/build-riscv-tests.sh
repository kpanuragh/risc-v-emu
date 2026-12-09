#!/usr/bin/env bash
# Build the official riscv-tests ISA suite with clang/lld (no GNU toolchain needed).
# Usage: scripts/build-riscv-tests.sh <path-to-riscv-tests checkout> <output dir>
#   git clone --recursive https://github.com/riscv-software-src/riscv-tests
set -euo pipefail
SRC=${1:?riscv-tests path}
OUT=${2:?output dir}
mkdir -p "$OUT"
CC=${CC:-clang}
COMMON="-Dtcontrol=0x7a5 --target=riscv64-unknown-elf -march=rv64gc -mabi=lp64d -static -mcmodel=medany -fvisibility=hidden -msmall-data-limit=0 \
  -nostdlib -fuse-ld=lld -Wno-unused-command-line-argument"

build_p() { # suite name
  local suite=$1
  for f in "$SRC"/isa/$suite/*.S; do
    local t; t=$(basename "$f" .S)
    $CC $COMMON -I"$SRC/env/p" -I"$SRC/isa/macros/scalar" -T"$SRC/env/p/link.ld" "$f" -o "$OUT/$suite-p-$t" 2>/dev/null \
      || echo "skip $suite-p-$t (does not build with clang)"
  done
}

build_v() { # virtual-memory variant
  local suite=$1
  for f in "$SRC"/isa/$suite/*.S; do
    local t; t=$(basename "$f" .S)
    $CC $COMMON -DENTROPY=0x$(echo -n "$t" | md5sum | cut -c1-7) -std=gnu99 -O2 \
      -I"$(dirname "$0")/shim" -I"$SRC/env/v" -I"$SRC/isa/macros/scalar" -T"$SRC/env/v/link.ld" \
      "$SRC/env/v/entry.S" "$SRC/env/v/vm.c" "$SRC/env/v/string.c" "$f" -o "$OUT/$suite-v-$t" 2>/dev/null \
      || echo "skip $suite-v-$t (does not build with clang)"
  done
}

for s in rv64ui rv64um rv64ua rv64uc rv64uf rv64ud rv64mi rv64si; do build_p $s; done
for s in rv64ui rv64um rv64ua rv64uc rv64uf rv64ud; do build_v $s; done
echo "Built $(ls "$OUT" | wc -l) tests into $OUT"
