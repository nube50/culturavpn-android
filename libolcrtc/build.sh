#!/bin/bash
# Build the olcrtc helper as static per-ABI binaries placed in the app's jniLibs
# as lib*.so so Android extracts them executable into nativeLibraryDir.
set -e
OUT=../app/src/main/jniLibs
export CGO_ENABLED=0 GOTOOLCHAIN=auto
# -mod=mod is illegal in workspace mode; a local go.work (if present) must stay
# active — it wires the patched server-sdk-go fork the Android build requires.
[ -z "$(go env GOWORK)" ] && export GOFLAGS=-mod=mod
# CRITICAL: -tags olcrtc_lkfork selects protectednet_fork.go, which calls
# lksdk.SetProtectedNet → SettingEngine.SetNet so pion's ICE/media sockets bypass
# net.Interfaces() (netlink, SELinux-banned on Android → "failed to create
# network", media PC dies). Without the tag the no-op stub compiles and olcrtc is
# dead under VPN-on, even though the build succeeds. The tag REQUIRES go.work
# active (the fork supplies SetProtectedNet). Both are mandatory for Android.
TAGS="${OLCRTC_TAGS:-olcrtc_lkfork}"
build() { # abi goarch [goarm]
  local abi=$1 arch=$2 arm=$3
  mkdir -p "$OUT/$abi"
  GOOS=linux GOARCH=$arch GOARM=$arm go build -trimpath -tags "$TAGS" -ldflags="-s -w" \
    -o "$OUT/$abi/libolcrtc.so" .
  echo ">> $abi/libolcrtc.so $(du -h "$OUT/$abi/libolcrtc.so" | cut -f1)"
}
build arm64-v8a   arm64
build armeabi-v7a arm   7
build x86_64      amd64
build x86         386
