#!/bin/sh
set -eu

source=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
output=${1:?Usage: build-window-stream.sh OUTPUT_BINARY [DRM_INCLUDE_DIRECTORY]}
drm_include=${2:-/usr/include/libdrm}
mkdir -p "$(dirname -- "$output")"
"${CC:-cc}" -std=gnu17 -O2 -Wall -Wextra -Werror -I"$drm_include" "$source/window-stream.c" \
    -lXcomposite -lXdamage -lXext -lXrender -lXtst -lX11 -lxcb-dri3 -lxcb -o "$output"
"${CC:-cc}" -std=gnu17 -O2 -Wall -Wextra -Werror -fPIC -shared "$source/input-only.c" \
    -o "$(dirname -- "$output")/input-only.so"
"${CC:-cc}" -std=gnu17 -O2 -Wall -Wextra -Werror -fPIC -shared "$source/dri3-ring.c" \
    -ldl -pthread -o "$(dirname -- "$output")/dri3-ring.so"
