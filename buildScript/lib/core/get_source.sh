#!/bin/bash
set -e

source "buildScript/init/env.sh"
ENV_NB4A=1
source "buildScript/lib/core/get_source_env.sh"
pushd ..
mkdir -p 3rd-party

####

if [ ! -d "3rd-party/sing-box" ]; then
  git clone --no-checkout https://github.com/MatsuriDayo/sing-box.git 3rd-party/sing-box
fi
pushd 3rd-party/sing-box
git checkout "$COMMIT_SING_BOX"
popd

####

if [ ! -d "3rd-party/libneko" ]; then
  git clone --no-checkout https://github.com/MatsuriDayo/libneko.git 3rd-party/libneko
fi
pushd 3rd-party/libneko
git checkout "$COMMIT_LIBNEKO"
popd

####

if [ ! -d "3rd-party/yggdrasil-go" ]; then
  git clone --no-checkout https://github.com/yggdrasil-network/yggdrasil-go.git 3rd-party/yggdrasil-go
fi

popd
