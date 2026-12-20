#!/bin/bash

# Hermetic build: stage the module tree into a fixed neutral root and build
# there. Go bakes the RESOLVED go.mod replace paths into the binary's build
# info (`go version -m libgojni.so` prints them; -trimpath does not touch
# them), so building straight from a checkout embeds the machine's directory
# layout into every shipped .so. Staging makes the recorded paths identical
# and meaningless on any build machine.
STAGE="${SB_BUILD_ROOT:-/tmp/sbcore}"
if [ -z "$SB_STAGED" ]; then
  SRC_LIBCORE="$(cd "$(dirname "$0")" && pwd)"   # …/SimbaBox-android/libcore
  SRC_ANDROID="$(dirname "$SRC_LIBCORE")"        # …/SimbaBox-android
  SRC_FAMILY="$(dirname "$SRC_ANDROID")"         # …/ (holds 3rd-party)

  mkdir -p "$STAGE/SimbaBox-android" "$STAGE/3rd-party"
  rsync -a --delete --exclude .git --exclude .build --exclude libcore.aar \
    "$SRC_LIBCORE/" "$STAGE/SimbaBox-android/libcore/" || exit 1
  rsync -a --delete --exclude .git \
    "$SRC_ANDROID/buildScript/" "$STAGE/SimbaBox-android/buildScript/" || exit 1
  for d in libneko sing-box yggdrasil-go; do
    rsync -a --delete --exclude .git \
      "$SRC_FAMILY/3rd-party/$d/" "$STAGE/3rd-party/$d/" || exit 1
  done

  (cd "$STAGE/SimbaBox-android/libcore" && SB_STAGED=1 bash ./build.sh) || exit 1

  mkdir -p "$SRC_ANDROID/app/libs"
  cp -f "$STAGE/SimbaBox-android/libcore/libcore.aar" "$SRC_ANDROID/app/libs/libcore.aar"
  echo ">> install $SRC_ANDROID/app/libs/libcore.aar (hermetic)"
  exit 0
fi

source ./env_java.sh || true
source ../buildScript/init/env_ndk.sh

BUILD=".build"

rm -rf $BUILD/android \
  $BUILD/java \
  $BUILD/javac-output \
  $BUILD/src

if [ -z "$GOPATH" ]; then
  GOPATH=$(go env GOPATH)
fi

export GOBIND=gobind-matsuri
BUILD_TIMESTAMP=$(date +%Y%m%d-%H%M%S)
"$GOPATH"/bin/gomobile-matsuri bind -v -androidapi 21 -cache "$(realpath $BUILD)" -trimpath -ldflags="-s -w -checklinkname=0 -X 'libcore.buildTimestamp=${BUILD_TIMESTAMP}'" -tags='with_conntrack,with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api' . || exit 1
rm -r libcore-sources.jar

proj=../app/libs
mkdir -p $proj
cp -f libcore.aar $proj
echo ">> install $(realpath $proj)/libcore.aar"
