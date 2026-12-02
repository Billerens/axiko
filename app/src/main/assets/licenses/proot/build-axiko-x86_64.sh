#!/bin/bash
# Builds the x86_64 PRoot that Axiko ships: green-green-avk PRoot 0.15 with
# axiko-x86_64-seccomp.patch, which handles the calls Android's app seccomp policy refuses on
# x86_64 (dup2, pipe, stat, ...). The arm64 PRoot is the upstream build, unchanged.
#
# Usage on Linux: ./build-axiko-x86_64.sh <android-ndk-r23c directory> <empty work directory>
# The NDK's own GNU make is used; Bash, tar, patch and Python 3 (for talloc's Waf) must be present.
# The results land in <work>/proot-android-0.15/build/root-x86_64/root: bin/proot and
# libexec/proot/loader, loader32 — in the APK they are libproot.so, libproot-loader.so and
# libproot-loader32.so under jniLibs/x86_64.
set -e
NDK_DIR=$(realpath "$1")
WORK=$(realpath -m "$2")
HERE=$(cd "$(dirname "$0")" && pwd)

mkdir -p "$WORK"
cd "$WORK"
tar -xzf "$HERE/proot-android-0.15-corresponding-source.tar.gz"
cd proot-android-0.15
(cd build/proot-0.15_release && patch -p1 < "$HERE/axiko-x86_64-seccomp.patch")
sed -i "s|^NDK=.*|NDK=\"$NDK_DIR\"|; s|^ARCHS=.*|ARCHS='x86_64'|" config
export PATH="$NDK_DIR/prebuilt/linux-x86_64/bin:$PATH"
./make-talloc-static.sh
./make-proot.sh
ls -l build/root-x86_64/root/bin/proot build/root-x86_64/root/libexec/proot/
sha256sum build/root-x86_64/root/bin/proot build/root-x86_64/root/libexec/proot/loader build/root-x86_64/root/libexec/proot/loader32
