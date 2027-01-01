#!/usr/bin/env bash
# Native code is generated in build/, never checked in as a prebuilt binary.
set -euo pipefail
MODE=${1:?host or android required}
OUT=${2:?absolute output directory required}
TARGET=${3:?absolute Cargo target directory required}
NDK=${4:-}
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT/native/log-parser"
mkdir -p "$OUT" "$TARGET"
export CARGO_TARGET_DIR="$TARGET"
# No crate dependencies or network resolution during a build.
case "$MODE" in
  host)
    : "${JAVA_HOME:?Set JAVA_HOME to a JDK including JNI headers}"
    cargo +1.101.0 test --locked --offline
    cargo +1.101.0 build --release --locked --offline
    "${CC:-cc}" -std=c11 -Wall -Wextra -Werror -Os -fPIC -fvisibility=hidden -shared \
      -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" bridge.c \
      "$TARGET/release/libn2k02_log_parser.a" -Wl,--exclude-libs,ALL -Wl,--gc-sections \
      -Wl,-z,defs -o "$OUT/libn2k02_log_parser.so"
    strip --strip-unneeded "$OUT/libn2k02_log_parser.so"
    ;;
  android)
    test -n "$NDK"
    grep -Eq '^Pkg\.Revision[[:space:]]*=[[:space:]]*28\.2\.13676358[[:space:]]*$' "$NDK/source.properties"
    case "$(uname -s)" in
      Linux) BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin" ;;
      Darwin) BIN="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin" ;;
      *) echo 'Use Linux/macOS with the pinned Android NDK for native Logger builds.' >&2; exit 1 ;;
    esac
    for abi in arm64-v8a x86_64 armeabi-v7a x86; do
      case "$abi" in
        arm64-v8a) triple=aarch64-linux-android; clang_triple=$triple ;;
        x86_64) triple=x86_64-linux-android; clang_triple=$triple ;;
        armeabi-v7a) triple=armv7-linux-androideabi; clang_triple=armv7a-linux-androideabi ;;
        x86) triple=i686-linux-android; clang_triple=$triple ;;
      esac
      cargo +1.101.0 build --release --locked --offline --target "$triple"
      mkdir -p "$OUT/$abi"
      "$BIN/${clang_triple}26-clang" -std=c11 -Wall -Wextra -Werror -Os -fPIC -fvisibility=hidden -shared \
        bridge.c "$TARGET/$triple/release/libn2k02_log_parser.a" \
        -Wl,--exclude-libs,ALL -Wl,--gc-sections -Wl,-z,defs \
        -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 \
        -o "$OUT/$abi/libn2k02_log_parser.so"
      "$BIN/llvm-strip" --strip-unneeded "$OUT/$abi/libn2k02_log_parser.so"
    done
    ;;
  *) echo "Unknown native build mode: $MODE" >&2; exit 1 ;;
esac
