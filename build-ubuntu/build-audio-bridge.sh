#!/bin/sh
set -eu

source=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
output=${1:?Usage: build-audio-bridge.sh OUTPUT_BINARY [PIPEWIRE_INCLUDE] [SPA_INCLUDE]}
pw_include=${2:-/usr/include/pipewire-0.3}
spa_include=${3:-/usr/include/spa-0.2}
mkdir -p "$(dirname -- "$output")"
"${CC:-cc}" -std=gnu17 -O2 -Wall -Wextra -Werror \
    -I"$pw_include" -I"$spa_include" \
    "$source/audio-bridge.c" -lpipewire-0.3 -o "$output"
