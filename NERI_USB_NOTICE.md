# NeriPlayer USB Exclusive Engine (vendored at build time)

MeloX's USB exclusive output is powered by the native USB audio engine from NeriPlayer:

- Project: https://github.com/cwuom/NeriPlayer
- Original author: cwuom / ouom
- Pinned revision: `64ac2eb1878bd2e760e02e860f03684e31832c23`
- License: GPL-3.0, plus the NeriPlayer Native Attribution License for the native
  sources under `modules/native/src/main/cpp/{usb,cmake}` (see that repository's
  `modules/native/src/main/cpp/README.md`).
- libusb in `third_party/libusb` keeps its own LGPL-2.1-or-later license.

`scripts/vendor_neriusb.sh` copies the native sources and the JNI bridge during CI.
NeriPlayer and its author do not endorse or guarantee this project.