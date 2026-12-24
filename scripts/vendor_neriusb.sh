#!/usr/bin/env bash
# 把 NeriPlayer 的 USB 独占原生引擎 + JNI 桥接层按固定提交取到本仓库参与构建。
# 参考：https://github.com/cwuom/NeriPlayer （GPL-3.0 + NeriPlayer Native Attribution License）
set -euo pipefail

NERI_REPO="https://github.com/cwuom/NeriPlayer.git"
NERI_REV="64ac2eb1878bd2e760e02e860f03684e31832c23"

CPP_DEST="android/app/src/main/cpp/neri_usb"
KT_DEST="android/app/src/main/kotlin/moe/ouom/neriplayer"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

(
  cd "$TMP"
  git init -q
  git remote add origin "$NERI_REPO"
  git fetch -q --depth 1 --filter=blob:none origin "$NERI_REV"
  git checkout -q FETCH_HEAD -- \
    modules/native/src/main/cpp/usb \
    modules/native/src/main/cpp/third_party/libusb \
    modules/native/src/main/cpp/cmake \
    modules/playback/runtime/src/main/java/moe/ouom/neriplayer/core/player/usb/transport/UsbExclusiveNativeBridge.kt \
    modules/playback/runtime/src/main/java/moe/ouom/neriplayer/core/player/usb/transport/UsbExclusiveRuntimeReport.kt \
    modules/model/src/main/java/moe/ouom/neriplayer/data/model/playback/usb
)

rm -rf "$CPP_DEST/usb" "$CPP_DEST/third_party" "$CPP_DEST/cmake"
mkdir -p "$CPP_DEST/third_party" "$CPP_DEST/cmake"
cp -R "$TMP/modules/native/src/main/cpp/usb" "$CPP_DEST/usb"
cp -R "$TMP/modules/native/src/main/cpp/third_party/libusb" "$CPP_DEST/third_party/libusb"
cp "$TMP/modules/native/src/main/cpp/cmake/NeriNativeCompileOptions.cmake" \
   "$TMP/modules/native/src/main/cpp/cmake/NeriNativeExports.map" \
   "$CPP_DEST/cmake/"
# 新 NDK 的告警不必阻断构建，去掉 -Werror。
sed -i 's/ -Werror//g; s/-Werror//g' "$CPP_DEST/cmake/NeriNativeCompileOptions.cmake"

KTSRC="$TMP/modules/playback/runtime/src/main/java/moe/ouom/neriplayer"
mkdir -p "$KT_DEST/core/player/usb/transport" "$KT_DEST/data/model/playback/usb"
cp "$KTSRC/core/player/usb/transport/UsbExclusiveNativeBridge.kt" "$KT_DEST/core/player/usb/transport/"
cp "$KTSRC/core/player/usb/transport/UsbExclusiveRuntimeReport.kt" "$KT_DEST/core/player/usb/transport/"
cp "$TMP/modules/model/src/main/java/moe/ouom/neriplayer/data/model/playback/usb/"*.kt \
   "$KT_DEST/data/model/playback/usb/"

echo "NeriPlayer USB engine vendored at $NERI_REV"